from collections.abc import Callable
from dataclasses import astuple
from datetime import date, datetime, timedelta
from hashlib import sha256
from json import dumps
from uuid import UUID
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.homes import find_card, get_home
from rutina.db.queries.purchases import lock_purchase_sync_state, lock_submission
from rutina.db.queries.tasks import (
    find_task,
    mark_task_change,
    task_changes,
    task_snapshot,
)
from rutina.db.session import connect
from rutina.errors import AppError, ErrorCode
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.purchases.errors import HomeNotConfiguredError, ResultUnavailableError
from rutina.features.tasks.models import Task
from rutina.features.tasks.types import (
    PENDING_SCOPE,
    TaskCommand,
    TaskDraft,
    TaskItem,
    TaskMark,
    TaskPortion,
    TaskSync,
    TaskSyncRequest,
)


class TaskNotFoundError(AppError):
    code = ErrorCode.TASK_NOT_FOUND


class TaskConflictError(AppError):
    code = ErrorCode.TASK_VERSION_CONFLICT


class TaskRecipientUnavailableError(AppError):
    code = ErrorCode.TASK_RECIPIENT_UNAVAILABLE


class TaskDateError(AppError):
    code = ErrorCode.TASK_DATE_OUT_OF_RANGE


def scope_for(completed_on: date | None) -> str:
    return completed_on.replace(day=1).isoformat() if completed_on is not None else PENDING_SCOPE


def task_item(task: Task, recipient_name: str | None) -> TaskItem:
    return TaskItem(
        task.id,
        task.version,
        task.author_id,
        task.name,
        task.comment,
        task.planned_on,
        task.planned_at,
        task.recipient_id,
        recipient_name,
        task.priority,
        task.completed_on,
        task.marked_by,
        task.marked_at,
    )


def requested_scopes(today: date, request: TaskSyncRequest) -> set[str]:
    month = today.replace(day=1)
    scopes = {PENDING_SCOPE, month.isoformat()}
    for _ in range(2):
        if month == date.min:
            break
        month = (month - timedelta(days=1)).replace(day=1)
        scopes.add(month.isoformat())
    if request.archive_month is not None and request.archive_month <= today:
        scopes.add(request.archive_month.isoformat())
    scopes.update(cursor.scope for cursor in request.cursors if cursor.scope <= today.isoformat())
    return scopes


class TaskService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def _access(
        self, session: AsyncSession, token: str | None, now: datetime
    ) -> tuple[SessionContext, ZoneInfo]:
        account = await require_session(session, token, now, lock_access=True)
        home = await get_home(session, account.home_id, lock="share")
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return account, ZoneInfo(home.time_zone)

    async def sync(self, token: str | None, request: TaskSyncRequest) -> TaskSync:
        async with connect(self._sessions) as session, session.begin():
            now = self._clock()
            account, zone = await self._access(session, token, now)
            today = now.astimezone(zone).date()
            state = await lock_purchase_sync_state(session, account.home_id)
            cursors = {cursor.scope: cursor.revision for cursor in request.cursors}
            portions: list[TaskPortion] = []
            for scope in sorted(requested_scopes(today, request)):
                after = cursors.get(scope)
                if (
                    request.generation != state.generation
                    or after is None
                    or after > state.revision
                ):
                    rows = await task_snapshot(session, account.home_id, scope)
                    portions.append(
                        TaskPortion(scope, True, [task_item(row, name) for row, name in rows], [])
                    )
                elif after == state.revision:
                    portions.append(TaskPortion(scope, False, [], []))
                else:
                    portion = TaskPortion(scope, False, [], [])
                    for change, row, name in await task_changes(
                        session, account.home_id, scope, after
                    ):
                        if change.removed:
                            portion.removed_ids.append(change.task_id)
                        elif row is not None:
                            portion.tasks.append(task_item(row, name))
                    portions.append(portion)
            return TaskSync(
                account.home_id, state.generation, state.revision, today, zone.key, portions
            )

    async def details(self, token: str | None, task_id: int, generation: UUID) -> TaskItem:
        async with connect(self._sessions) as session, session.begin():
            account, _ = await self._access(session, token, self._clock())
            state = await lock_purchase_sync_state(session, account.home_id)
            if generation != state.generation:
                raise TaskConflictError
            task = await find_task(session, account.home_id, task_id)
            if task is None:
                raise TaskNotFoundError
            recipient = (
                await find_card(session, account.home_id, task.recipient_id)
                if task.recipient_id is not None
                else None
            )
            return task_item(task, recipient.name if recipient is not None else None)

    async def mutate(
        self,
        token: str | None,
        command: TaskCommand,
        change: TaskDraft | TaskMark | None,
    ) -> int:
        operation = (
            "save" if isinstance(change, TaskDraft) else "mark" if change is not None else "delete"
        )
        fields = astuple(change) if change is not None else ()
        fingerprint = sha256(
            dumps(
                ("task", operation, command.id, command.version, command.generation, fields),
                default=str,
            ).encode()
        ).digest()
        now = self._clock()
        async with connect(self._sessions) as session, session.begin():
            account, zone = await self._access(session, token, now)
            today = now.astimezone(zone).date()
            if change is None and account.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError
            submission = await lock_submission(
                session, command.submission_id, account.home_id, account.account_id
            )
            if (
                submission is None
                or submission.expires_at <= now
                or submission.purchase_id is not None
            ):
                raise ResultUnavailableError
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if command.generation != state.generation:
                raise TaskConflictError
            if submission.fingerprint is not None:
                if submission.fingerprint != fingerprint or submission.mutation_target_id is None:
                    raise ResultUnavailableError
                return submission.mutation_target_id

            task = (
                await find_task(session, account.home_id, command.id)
                if command.id is not None
                else None
            )
            if command.id is not None and task is None:
                raise TaskNotFoundError
            if task is not None and task.version != command.version:
                raise TaskConflictError
            before = scope_for(task.completed_on) if task is not None else None
            after = None
            if isinstance(change, TaskDraft):
                if (
                    change.recipient_id is not None
                    and await find_card(session, account.home_id, change.recipient_id) is None
                ):
                    raise TaskRecipientUnavailableError
                if task is None:
                    task = Task(home_id=account.home_id, author_id=account.account_id, version=0)
                    session.add(task)
                task.name = change.name
                task.comment = change.comment
                task.planned_on = change.planned_on
                task.planned_at = change.planned_at
                task.recipient_id = change.recipient_id
                task.priority = change.priority
            elif task is None:
                raise TaskNotFoundError
            elif isinstance(change, TaskMark):
                completed_on = (change.date or today) if change.completed else None
                if completed_on is not None and completed_on > today:
                    raise TaskDateError
                if (completed_on is None) != (task.completed_on is None):
                    task.marked_by = account.account_id
                    task.marked_at = now
                task.completed_on = completed_on
            else:
                await session.delete(task)
            if change is not None:
                task.version += 1
                after = scope_for(task.completed_on)
            await session.flush()

            state.revision += 1
            if before is not None and before != after:
                await mark_task_change(
                    session, account.home_id, before, task.id, state.revision, removed=True
                )
            if after is not None:
                await mark_task_change(
                    session, account.home_id, after, task.id, state.revision, removed=False
                )
            submission.mutation_target_id = task.id
            submission.fingerprint = fingerprint
            return task.id
