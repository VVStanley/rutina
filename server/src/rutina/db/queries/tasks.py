from calendar import monthrange
from collections.abc import Sequence
from datetime import date

from sqlalchemy import and_, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.sql.elements import ColumnElement

from rutina.features.homes.models import FamilyCard
from rutina.features.tasks.models import Task, TaskSyncChange
from rutina.features.tasks.types import PENDING_SCOPE


async def find_task(session: AsyncSession, home_id: int, task_id: int) -> Task | None:
    query = select(Task).where(Task.home_id == home_id, Task.id == task_id)
    return (await session.scalars(query)).one_or_none()


async def task_names(session: AsyncSession, home_id: int, task_ids: list[int]) -> dict[int, str]:
    query = select(Task.id, Task.name).where(Task.home_id == home_id, Task.id.in_(task_ids))
    return dict((await session.execute(query)).tuples().all())


async def find_next_task(session: AsyncSession, home_id: int, task_id: int) -> Task | None:
    query = select(Task).where(Task.home_id == home_id, Task.previous_task_id == task_id)
    return (await session.scalars(query)).one_or_none()


async def card_has_tasks(session: AsyncSession, home_id: int, card_id: int) -> bool:
    query = select(Task.id).where(Task.home_id == home_id, Task.recipient_id == card_id)
    return bool(await session.scalar(select(query.exists())))


async def task_snapshot(
    session: AsyncSession, home_id: int, scope: str
) -> Sequence[tuple[Task, str | None]]:
    if scope == PENDING_SCOPE:
        condition = Task.completed_on.is_(None)
    else:
        start = date.fromisoformat(scope)
        end = start.replace(day=monthrange(start.year, start.month)[1])
        condition = Task.completed_on.between(start, end)

    return await task_rows(session, home_id, condition)


async def scheduled_tasks(
    session: AsyncSession, home_id: int, month: date
) -> Sequence[tuple[Task, str | None]]:
    end = month.replace(day=monthrange(month.year, month.month)[1])
    return await task_rows(session, home_id, Task.planned_on.between(month, end))


async def task_rows(
    session: AsyncSession, home_id: int, condition: ColumnElement[bool]
) -> Sequence[tuple[Task, str | None]]:
    query = (
        select(Task, FamilyCard.name)
        .outerjoin(
            FamilyCard, and_(FamilyCard.home_id == Task.home_id, FamilyCard.id == Task.recipient_id)
        )
        .where(Task.home_id == home_id, condition)
        .order_by(Task.id)
    )
    return (await session.execute(query)).tuples().all()


async def task_changes(
    session: AsyncSession, home_id: int, scope: str, after: int
) -> Sequence[tuple[TaskSyncChange, Task | None, str | None]]:
    query = (
        select(TaskSyncChange, Task, FamilyCard.name)
        .outerjoin(
            Task, and_(Task.home_id == TaskSyncChange.home_id, Task.id == TaskSyncChange.task_id)
        )
        .outerjoin(
            FamilyCard, and_(FamilyCard.home_id == Task.home_id, FamilyCard.id == Task.recipient_id)
        )
        .where(
            TaskSyncChange.home_id == home_id,
            TaskSyncChange.scope == scope,
            TaskSyncChange.revision > after,
        )
        .order_by(TaskSyncChange.task_id)
    )
    return (await session.execute(query)).tuples().all()


async def mark_task_change(
    session: AsyncSession, home_id: int, scope: str, task_id: int, revision: int, *, removed: bool
) -> None:
    query = insert(TaskSyncChange).values(
        home_id=home_id, scope=scope, task_id=task_id, revision=revision, removed=removed
    )
    await session.execute(
        query.on_conflict_do_update(
            index_elements=[TaskSyncChange.home_id, TaskSyncChange.scope, TaskSyncChange.task_id],
            set_={"revision": query.excluded.revision, "removed": query.excluded.removed},
        )
    )
