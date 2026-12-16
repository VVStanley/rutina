from collections import defaultdict
from collections.abc import Callable
from dataclasses import replace
from datetime import date, datetime, timedelta
from hashlib import sha256
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.homes import get_home
from rutina.db.queries.purchases import (
    available_purchases_page,
    changed_month_purchases,
    find_reference,
    get_purchase,
    list_purchases,
    lock_purchase_sync_state,
    lock_submission,
    mark_purchase_plan_change,
    mark_purchase_sync_change,
    planned_purchases,
    purchase_month_snapshots,
    purchases_for_task,
    purchases_for_tasks,
    purchases_linked_to_task,
    reference_options,
    remove_expired_submissions,
    removed_month_purchase_ids,
    removed_plan_ids,
)
from rutina.db.queries.refunds import mark_refund_change, refund_for_purchase, refund_links
from rutina.db.queries.tasks import find_task, task_names
from rutina.db.session import connect
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.finance.service import RefundAmountError, sync_finances
from rutina.features.homes.models import FamilyCard
from rutina.features.purchases.categories import sync_catalog
from rutina.features.purchases.errors import (
    CategoryUnavailableError,
    DateOutOfRangeError,
    HomeNotConfiguredError,
    PurchaseDeleteForbiddenError,
    PurchaseNotFoundError,
    PurchaseVersionConflictError,
    RecipientUnavailableError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import (
    Category,
    Purchase,
    PurchaseSubmission,
    PurchaseSyncState,
)
from rutina.features.purchases.types import (
    PurchaseChoices,
    PurchaseDetails,
    PurchaseDraft,
    PurchaseForm,
    PurchaseItem,
    PurchaseLinkCommand,
    PurchaseOption,
    PurchaseStatus,
    PurchaseSyncCursor,
    PurchaseSyncMonth,
    PurchaseSyncPlans,
    PurchaseSyncRequest,
    PurchaseSyncResult,
    PurchaseTransition,
    TaskLinkCursor,
    TaskLinkSnapshot,
    TaskPurchases,
)
from rutina.features.tasks.errors import TaskNotFoundError

SUBMISSION_LIFETIME = timedelta(hours=24)
SUBMISSION_CLEANUP_BATCH_SIZE = 100
PURCHASE_CHOICES_PAGE_SIZE = 40


def previous_month(month: date) -> date:
    return (month - timedelta(days=1)).replace(day=1)


async def sync_months(
    session: AsyncSession,
    state: PurchaseSyncState,
    months: set[date],
    request_cursors: list[PurchaseSyncCursor],
) -> list[PurchaseSyncMonth]:
    cursors: dict[date, PurchaseSyncCursor] = {}
    conflicting: set[date] = set()
    for candidate in request_cursors:
        if cursors.setdefault(candidate.month, candidate) != candidate:
            conflicting.add(candidate.month)

    snapshots: list[tuple[date, date]] = []
    after_revisions: dict[date, int] = {}
    results: dict[date, PurchaseSyncMonth] = {}
    for month in sorted(months, reverse=True):
        cursor = cursors.get(month)
        full = (
            month in conflicting
            or cursor is None
            or cursor.home_id != state.home_id
            or cursor.generation != state.generation
            or cursor.revision > state.revision
        )
        results[month] = PurchaseSyncMonth(month, full, [], [])
        if full:
            snapshots.append((month, (month + timedelta(days=31)).replace(day=1)))
        elif cursor is not None and cursor.revision < state.revision:
            after_revisions[month] = cursor.revision

    if snapshots:
        for purchase, category, recipient, month in await purchase_month_snapshots(
            session, state.home_id, snapshots
        ):
            results[month].purchases.append(purchase_item(purchase, category, recipient))
    if after_revisions:
        for purchase, category, recipient, month in await changed_month_purchases(
            session, state.home_id, after_revisions
        ):
            results[month].purchases.append(purchase_item(purchase, category, recipient))
        for month, purchase_id in await removed_month_purchase_ids(
            session, state.home_id, after_revisions
        ):
            results[month].removed_ids.append(purchase_id)
    return list(results.values())


async def record_purchase_change(
    session: AsyncSession,
    state: PurchaseSyncState,
    purchase_id: int,
    *,
    before: date | None = None,
    after: date | None = None,
    was_planned: bool = False,
    is_planned: bool = False,
) -> None:
    state.revision += 1
    if before is not None and before != after:
        await mark_purchase_sync_change(session, state, before, purchase_id, removed=True)
    if after is not None:
        await mark_purchase_sync_change(session, state, after, purchase_id, removed=False)
    if was_planned or is_planned:
        await mark_purchase_plan_change(session, state, purchase_id, removed=not is_planned)


def purchase_month(purchase: Purchase) -> date | None:
    return purchase.purchased_on.replace(day=1) if purchase.purchased_on else None


def purchase_item(
    purchase: Purchase, category_name: str, recipient_name: str | None
) -> PurchaseItem:
    recipient = (
        PurchaseOption(purchase.recipient_id, recipient_name)
        if purchase.recipient_id is not None and recipient_name is not None
        else None
    )
    return PurchaseItem(
        purchase.id,
        purchase.name,
        purchase.status,
        purchase.amount_kopecks,
        purchase.purchased_on,
        PurchaseOption(purchase.category_id, category_name),
        recipient,
        purchase.comment,
        purchase.due_on,
        task_id=purchase.task_id,
        schedule_id=purchase.schedule_id,
    )


async def with_refund_link(
    session: AsyncSession,
    home_id: int,
    item: PurchaseItem,
) -> PurchaseItem:
    if item.status != PurchaseStatus.PURCHASED:
        return item
    refund = await refund_for_purchase(session, home_id, item.id)
    return replace(item, refund_id=refund.id) if refund is not None else item


async def change_task_link(
    session: AsyncSession, state: PurchaseSyncState, purchase: Purchase, task_id: int | None
) -> None:
    purchase.task_id = task_id
    purchase.version += 1
    planned = purchase.status == PurchaseStatus.PLANNED
    month = purchase_month(purchase)
    await record_purchase_change(
        session,
        state,
        purchase.id,
        before=month,
        after=month,
        was_planned=planned,
        is_planned=planned,
    )


async def detach_task_purchases(
    session: AsyncSession, state: PurchaseSyncState, task_id: int
) -> None:
    for purchase in await purchases_linked_to_task(session, state.home_id, task_id):
        await change_task_link(session, state, purchase, None)
    await session.flush()


async def sync_task_links(
    session: AsyncSession, home_id: int, cursors: list[TaskLinkCursor]
) -> list[TaskLinkSnapshot]:
    known = {cursor.task_id: cursor.digest for cursor in cursors}
    if not known:
        return []
    ids = list(known)
    names = await task_names(session, home_id, ids)
    rows = await purchases_for_tasks(session, home_id, list(names)) if names else []
    links = await refund_links(session, home_id, [row[0].id for row in rows])
    groups: dict[int, list[PurchaseItem]] = defaultdict(list)
    for row in rows:
        item = purchase_item(*row)
        if item.task_id is not None:
            groups[item.task_id].append(replace(item, refund_id=links.get(item.id)))
    snapshots = []
    for task_id, digest in known.items():
        name = names.get(task_id)
        purchases = groups[task_id]
        current = task_link_digest(name, purchases) if name is not None else None
        if current is None or current != digest:
            snapshots.append(TaskLinkSnapshot(task_id, name, current, purchases))
    return snapshots


def task_link_digest(task_name: str, purchases: list[PurchaseItem]) -> str:
    return sha256(repr((task_name, purchases)).encode()).hexdigest()


class PurchaseService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def _access(
        self, session: AsyncSession, token: str | None, *, lock_home: bool = False
    ) -> tuple[SessionContext, date, ZoneInfo]:
        account = await require_session(session, token, self._clock(), lock_access=True)
        home = await get_home(session, account.home_id, lock="share" if lock_home else None)
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return account, home.accounting_starts_on, ZoneInfo(home.time_zone)

    async def list(self, token: str | None) -> list[PurchaseItem]:
        async with connect(self._sessions) as session:
            account, _, _ = await self._access(session, token)
            return [purchase_item(*row) for row in await list_purchases(session, account.home_id)]

    async def sync(self, token: str | None, request: PurchaseSyncRequest) -> PurchaseSyncResult:
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            state = await lock_purchase_sync_state(session, account.home_id)
            refreshed_at = self._clock()
            current = refreshed_at.astimezone(time_zone).date().replace(day=1)
            previous = previous_month(current)
            earliest = previous_month(previous)
            months = {current, previous, earliest}
            months.update(month for month in request.retained_months if month < earliest)
            if request.requested_month is not None and request.requested_month < earliest:
                months.add(request.requested_month)
            if request.requested_range is not None:
                first = max(request.requested_range.first, starts_on.replace(day=1))
                archive_month = min(request.requested_range.last, earliest)
                while archive_month > first:
                    months.add(archive_month)
                    archive_month = previous_month(archive_month)
                if archive_month == first:
                    months.add(first)
            cursors = request.cursors
            if request.refund_cursors is not None:
                refund_months = {cursor.month for cursor in request.refund_cursors}
                cursors = [cursor for cursor in cursors if cursor.month in refund_months]
            results = await sync_months(session, state, months, cursors)
            if request.refund_cursors is not None:
                links = await refund_links(
                    session,
                    account.home_id,
                    {item.id for month in results for item in month.purchases},
                )
                for month in results:
                    month.purchases[:] = [
                        replace(item, refund_id=links.get(item.id)) for item in month.purchases
                    ]

            plans = None
            if request.include_plans:
                cursor = request.plans_cursor
                after = (
                    cursor.revision
                    if cursor is not None
                    and cursor.home_id == state.home_id
                    and cursor.generation == state.generation
                    and cursor.revision <= state.revision
                    else None
                )
                if after == state.revision:
                    plans = PurchaseSyncPlans(False, [], [])
                else:
                    plans = PurchaseSyncPlans(
                        after is None,
                        [
                            purchase_item(*row)
                            for row in await planned_purchases(session, account.home_id, after)
                        ],
                        await removed_plan_ids(session, account.home_id, after)
                        if after is not None
                        else [],
                    )
            finances = None
            if request.income_cursors is not None:
                finances = await sync_finances(
                    session,
                    state,
                    account,
                    refreshed_at.astimezone(time_zone).date(),
                    months,
                    request.income_cursors,
                    request.refund_cursors,
                )
            return PurchaseSyncResult(
                account.home_id,
                state.generation,
                state.revision,
                refreshed_at,
                current,
                results,
                plans,
                finances,
                time_zone.key,
                task_links=await sync_task_links(session, account.home_id, request.task_links)
                if request.task_links is not None
                else None,
                categories=await sync_catalog(session, state, request.category_cursor)
                if request.include_categories
                else None,
            )

    async def details(
        self, token: str | None, purchase_id: int, *, include_plans: bool = False
    ) -> PurchaseDetails:
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            row = await get_purchase(session, account.home_id, purchase_id)
            if row is None or (row[0].status == PurchaseStatus.PLANNED and not include_plans):
                raise PurchaseNotFoundError
            item = await with_refund_link(session, account.home_id, purchase_item(*row))
            details = self._details(account, item, row[0].version, state.generation)
            if item.task_id is None:
                return details
            task = await find_task(session, account.home_id, item.task_id)
            return replace(details, task_name=task.name if task is not None else None)

    async def task_purchases(
        self, token: str | None, task_id: int, *, select_free: bool, known_digest: str | None = None
    ) -> TaskPurchases:
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            task = await find_task(session, account.home_id, task_id)
            if task is None:
                raise TaskNotFoundError
            rows = await purchases_for_task(session, account.home_id, task_id)
            choices = (
                await purchases_for_task(session, account.home_id, None) if select_free else []
            )
            links = await refund_links(session, account.home_id, [row[0].id for row in rows])
            purchases = [
                replace(purchase_item(*row), refund_id=links.get(row[0].id)) for row in rows
            ]
            digest = task_link_digest(task.name, purchases)
            unchanged = digest == known_digest
            return TaskPurchases(
                PurchaseOption(task.id, task.name),
                state.generation,
                [] if unchanged else purchases,
                [
                    self._details(account, purchase_item(*row), row[0].version, state.generation)
                    for row in choices
                ],
                digest,
                unchanged,
            )

    async def task_purchase_choices(
        self, token: str | None, task_id: int, after: int
    ) -> PurchaseChoices:
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            if await find_task(session, account.home_id, task_id) is None:
                raise TaskNotFoundError
            rows = await available_purchases_page(
                session, account.home_id, after, PURCHASE_CHOICES_PAGE_SIZE + 1
            )
            page = rows[:PURCHASE_CHOICES_PAGE_SIZE]
            return PurchaseChoices(
                state.generation,
                [
                    self._details(account, purchase_item(*row), row[0].version, state.generation)
                    for row in page
                ],
                page[-1][0].id if len(rows) > PURCHASE_CHOICES_PAGE_SIZE else None,
            )

    async def set_task_links(self, token: str | None, command: PurchaseLinkCommand) -> None:
        fingerprint = sha256(
            f"task_links:{command.generation}:{command.task_id}:{command.attach}:{command.purchases}".encode()
        ).digest()
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, command.submission_id)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if state.generation != command.generation:
                raise PurchaseVersionConflictError
            if self._was_applied(submission, command.task_id, fingerprint):
                return
            if await find_task(session, account.home_id, command.task_id) is None:
                raise TaskNotFoundError
            expected_task = None if command.attach else command.task_id
            target_task = command.task_id if command.attach else None
            for item in command.purchases:
                row = await get_purchase(session, account.home_id, item.id)
                if row is None:
                    raise PurchaseNotFoundError
                purchase = row[0]
                if (
                    purchase.version != item.version
                    or purchase.task_id != expected_task
                    or purchase.schedule_id is not None
                ):
                    raise PurchaseVersionConflictError
                await change_task_link(session, state, purchase, target_task)
            submission.mutation_target_id = command.task_id
            submission.fingerprint = fingerprint

    async def form(self, token: str | None) -> PurchaseForm:
        async with connect(self._sessions) as session:
            account, starts_on, time_zone = await self._access(session, token)
            return PurchaseForm(
                starts_on,
                self._clock().astimezone(time_zone).date(),
                await reference_options(session, account.home_id, Category),
                await reference_options(session, account.home_id, FamilyCard),
            )

    async def issue_submission(self, token: str | None) -> UUID:
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token, lock_home=True)
            now = self._clock()
            await remove_expired_submissions(session, now, SUBMISSION_CLEANUP_BATCH_SIZE)
            submission_id = uuid4()
            session.add(
                PurchaseSubmission(
                    id=submission_id,
                    account_id=account.account_id,
                    home_id=account.home_id,
                    expires_at=now + SUBMISSION_LIFETIME,
                )
            )
        return submission_id

    async def create(
        self,
        token: str | None,
        submission_id: UUID,
        draft: PurchaseDraft,
        *,
        category_generation: UUID | None = None,
        include_plans: bool = False,
        linked_task: tuple[int, UUID] | None = None,
    ) -> PurchaseItem:
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, submission_id)
            now = self._clock()
            if submission.mutation_target_id is not None:
                raise ResultUnavailableError

            fingerprint = draft.fingerprint()
            if category_generation is not None:
                fingerprint = sha256(category_generation.bytes + fingerprint).digest()
            if linked_task is not None:
                task_key = f"task:{linked_task[0]}:{linked_task[1]}".encode()
                fingerprint = sha256(task_key + fingerprint).digest()
            if submission.purchase_id is not None:
                if submission.fingerprint != fingerprint:
                    raise ResultUnavailableError
                state = await lock_purchase_sync_state(session, account.home_id)
                if linked_task is not None and linked_task[1] != state.generation:
                    raise PurchaseVersionConflictError
                row = await get_purchase(session, account.home_id, submission.purchase_id)
                if row is None or (
                    not include_plans
                    and draft.status == PurchaseStatus.PURCHASED
                    and row[0].status == PurchaseStatus.PLANNED
                ):
                    raise ResultUnavailableError
                return await with_refund_link(session, account.home_id, purchase_item(*row))

            if draft.purchased_on is not None and not (
                starts_on <= draft.purchased_on <= now.astimezone(time_zone).date()
            ):
                raise DateOutOfRangeError
            category, recipient = await self._references(session, account.home_id, draft)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if category_generation is not None and state.generation != category_generation:
                raise CategoryUnavailableError

            task_id = None
            if linked_task is not None:
                task_id, generation = linked_task
                if state.generation != generation:
                    raise PurchaseVersionConflictError
                if await find_task(session, account.home_id, task_id) is None:
                    raise TaskNotFoundError
            purchase = Purchase(
                home_id=account.home_id,
                task_id=task_id,
                name=draft.name,
                status=draft.status,
                amount_kopecks=draft.amount_kopecks,
                purchased_on=draft.purchased_on,
                due_on=draft.due_on,
                category_id=category.id,
                recipient_id=draft.recipient_id,
                comment=draft.comment,
            )
            session.add(purchase)
            await session.flush()
            submission.purchase_id = purchase.id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session,
                state,
                purchase.id,
                after=purchase_month(purchase),
                is_planned=draft.status == PurchaseStatus.PLANNED,
            )
            return purchase_item(purchase, category.name, recipient.name if recipient else None)

    async def edit(
        self,
        token: str | None,
        purchase_id: int,
        submission_id: UUID,
        expected_version: int,
        draft: PurchaseDraft,
        *,
        expected_generation: UUID | None = None,
        include_plans: bool = False,
    ) -> PurchaseDetails | None:
        command = f"edit:{purchase_id}:{expected_version}:"
        if expected_generation is not None:
            command += f"{expected_generation}:"
        fingerprint = sha256(command.encode() + draft.fingerprint()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, submission_id)
            applied = self._was_applied(submission, purchase_id, fingerprint)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            row = (
                None
                if applied
                else await get_purchase(session, account.home_id, purchase_id, lock=True)
            )
            if expected_generation is not None and expected_generation != state.generation:
                raise PurchaseVersionConflictError
            if applied:
                row = await get_purchase(session, account.home_id, purchase_id)
                if row is None or (
                    not include_plans
                    and draft.status == PurchaseStatus.PURCHASED
                    and row[0].status == PurchaseStatus.PLANNED
                ):
                    return None
                item = await with_refund_link(session, account.home_id, purchase_item(*row))
                return self._details(account, item, row[0].version, state.generation)

            if row is None:
                raise PurchaseNotFoundError
            purchase = row[0]
            if purchase.version != expected_version or purchase.status != draft.status:
                raise PurchaseVersionConflictError
            if purchase.schedule_id is not None and draft.status == PurchaseStatus.PLANNED:
                raise PurchaseVersionConflictError
            if draft.purchased_on is not None and not (
                starts_on <= draft.purchased_on <= self._clock().astimezone(time_zone).date()
            ):
                raise DateOutOfRangeError
            refund = await refund_for_purchase(session, account.home_id, purchase_id)
            if refund is not None:
                if draft.amount_kopecks is None or draft.amount_kopecks < refund.amount_kopecks:
                    raise RefundAmountError
                if draft.purchased_on is None or draft.purchased_on > refund.received_on:
                    raise DateOutOfRangeError
            category, recipient = await self._references(session, account.home_id, draft)

            original_month = purchase_month(purchase)
            purchase.name = draft.name
            purchase.amount_kopecks = draft.amount_kopecks
            purchase.purchased_on = draft.purchased_on
            if draft.status == PurchaseStatus.PLANNED:
                purchase.due_on = draft.due_on
            purchase.category_id = category.id
            purchase.recipient_id = draft.recipient_id
            purchase.comment = draft.comment
            purchase.version += 1
            submission.mutation_target_id = purchase_id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session,
                state,
                purchase_id,
                before=original_month,
                after=purchase_month(purchase),
                is_planned=draft.status == PurchaseStatus.PLANNED,
            )
            item = purchase_item(purchase, category.name, recipient.name if recipient else None)
            if refund is not None:
                await mark_refund_change(session, state, refund, refund.received_on.replace(day=1))
                item = replace(item, refund_id=refund.id)
            return self._details(account, item, purchase.version, state.generation)

    async def delete(
        self,
        token: str | None,
        purchase_id: int,
        submission_id: UUID,
        expected_version: int,
        *,
        expected_generation: UUID | None = None,
        include_plans: bool = False,
    ) -> None:
        command = f"delete:{purchase_id}:{expected_version}"
        if expected_generation is not None:
            command += f":{expected_generation}"
        fingerprint = sha256(command.encode()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token, lock_home=True)
            if account.role != AccountRole.ADMINISTRATOR:
                raise PurchaseDeleteForbiddenError
            submission = await self._submission(session, account, submission_id)
            applied = self._was_applied(submission, purchase_id, fingerprint)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            row = (
                None
                if applied
                else await get_purchase(session, account.home_id, purchase_id, lock=True)
            )
            if expected_generation is not None and expected_generation != state.generation:
                raise PurchaseVersionConflictError
            if applied:
                return
            if row is None:
                raise PurchaseNotFoundError
            purchase = row[0]
            if purchase.status == PurchaseStatus.PLANNED and not include_plans:
                raise PurchaseNotFoundError
            if purchase.version != expected_version:
                raise PurchaseVersionConflictError

            if (
                purchase.schedule_id is not None
                or await refund_for_purchase(session, account.home_id, purchase_id) is not None
            ):
                raise PurchaseDeleteForbiddenError
            await session.delete(purchase)
            submission.mutation_target_id = purchase_id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session,
                state,
                purchase_id,
                before=purchase_month(purchase),
                was_planned=purchase.status == PurchaseStatus.PLANNED,
            )

    async def transition(
        self,
        token: str | None,
        purchase_id: int,
        submission_id: UUID,
        expected_version: int,
        expected_generation: UUID,
        *,
        confirmation: tuple[int, date] | None,
    ) -> PurchaseTransition:
        fingerprint = sha256(
            f"transition:{purchase_id}:{expected_version}:{expected_generation}:{confirmation}".encode()
        ).digest()
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, submission_id)
            applied = self._was_applied(submission, purchase_id, fingerprint)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            row = (
                None
                if applied
                else await get_purchase(session, account.home_id, purchase_id, lock=True)
            )
            if expected_generation != state.generation:
                raise PurchaseVersionConflictError
            if applied:
                row = await get_purchase(session, account.home_id, purchase_id)
            if row is None:
                if applied:
                    return PurchaseTransition(None)
                raise PurchaseNotFoundError
            purchase = row[0]
            if purchase.schedule_id is not None:
                raise PurchaseVersionConflictError
            already_purchased = (
                not applied
                and confirmation is not None
                and purchase.status == PurchaseStatus.PURCHASED
                and (purchase.amount_kopecks, purchase.purchased_on) == confirmation
            )
            if applied or already_purchased:
                if already_purchased:
                    submission.mutation_target_id = purchase_id
                    submission.fingerprint = fingerprint
                item = await with_refund_link(session, account.home_id, purchase_item(*row))
                return PurchaseTransition(
                    self._details(account, item, purchase.version, state.generation),
                    already_purchased=already_purchased,
                )
            if purchase.version != expected_version:
                raise PurchaseVersionConflictError
            was_planned = purchase.status == PurchaseStatus.PLANNED
            if was_planned != (confirmation is not None):
                raise PurchaseVersionConflictError

            original_month = purchase_month(purchase)
            if confirmation is None:
                if await refund_for_purchase(session, account.home_id, purchase_id) is not None:
                    raise PurchaseVersionConflictError
                purchase.status = PurchaseStatus.PLANNED
                purchase.purchased_on = None
            else:
                amount, actual_on = confirmation
                if not starts_on <= actual_on <= self._clock().astimezone(time_zone).date():
                    raise DateOutOfRangeError
                purchase.status = PurchaseStatus.PURCHASED
                purchase.purchased_on = actual_on
                purchase.amount_kopecks = amount
            purchase.version += 1
            submission.mutation_target_id = purchase_id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session,
                state,
                purchase_id,
                before=original_month,
                after=purchase_month(purchase),
                was_planned=was_planned,
                is_planned=not was_planned,
            )
            return PurchaseTransition(
                self._details(account, purchase_item(*row), purchase.version, state.generation)
            )

    async def _submission(
        self, session: AsyncSession, account: SessionContext, submission_id: UUID
    ) -> PurchaseSubmission:
        submission = await lock_submission(
            session, submission_id, account.home_id, account.account_id
        )
        if submission is None or submission.expires_at <= self._clock():
            raise ResultUnavailableError
        return submission

    @staticmethod
    def _was_applied(submission: PurchaseSubmission, purchase_id: int, fingerprint: bytes) -> bool:
        if submission.fingerprint is None:
            return False
        if submission.mutation_target_id != purchase_id or submission.fingerprint != fingerprint:
            raise ResultUnavailableError
        return True

    @staticmethod
    async def _references(
        session: AsyncSession, home_id: int, draft: PurchaseDraft
    ) -> tuple[PurchaseOption, PurchaseOption | None]:
        category = await find_reference(session, home_id, draft.category_id, Category)
        if category is None:
            raise CategoryUnavailableError
        recipient = None
        if draft.recipient_id is not None:
            recipient = await find_reference(session, home_id, draft.recipient_id, FamilyCard)
            if recipient is None:
                raise RecipientUnavailableError
        return category, recipient

    @staticmethod
    def _details(
        account: SessionContext, purchase: PurchaseItem, version: int, generation: UUID
    ) -> PurchaseDetails:
        return PurchaseDetails(
            purchase,
            version,
            account.role == AccountRole.ADMINISTRATOR
            and purchase.refund_id is None
            and purchase.schedule_id is None,
            generation,
        )
