from collections.abc import Callable
from datetime import date, datetime, timedelta
from hashlib import sha256
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.homes import get_home
from rutina.db.queries.purchases import (
    changed_month_purchases,
    find_reference,
    get_purchase,
    list_purchases,
    lock_purchase_sync_state,
    lock_submission,
    mark_purchase_sync_change,
    purchase_month_snapshots,
    reference_options,
    remove_expired_submissions,
    removed_month_purchase_ids,
)
from rutina.db.session import connect
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.homes.models import FamilyCard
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
    PurchaseDetails,
    PurchasedItem,
    PurchaseDraft,
    PurchaseForm,
    PurchaseOption,
    PurchaseStatus,
    PurchaseSyncCursor,
    PurchaseSyncMonth,
    PurchaseSyncRequest,
    PurchaseSyncResult,
)

SUBMISSION_LIFETIME = timedelta(hours=24)
SUBMISSION_CLEANUP_BATCH_SIZE = 100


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
            results[month].purchases.append(purchased_item(purchase, category, recipient))
    if after_revisions:
        for purchase, category, recipient, month in await changed_month_purchases(
            session, state.home_id, after_revisions
        ):
            results[month].purchases.append(purchased_item(purchase, category, recipient))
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
) -> None:
    state.revision += 1
    if before is not None and before != after:
        await mark_purchase_sync_change(session, state, before, purchase_id, removed=True)
    if after is not None:
        await mark_purchase_sync_change(session, state, after, purchase_id, removed=False)


def purchased_item(
    purchase: Purchase, category_name: str, recipient_name: str | None
) -> PurchasedItem:
    recipient = (
        PurchaseOption(purchase.recipient_id, recipient_name)
        if purchase.recipient_id is not None and recipient_name is not None
        else None
    )
    return PurchasedItem(
        purchase.id,
        purchase.name,
        purchase.status,
        purchase.amount_kopecks,
        purchase.purchased_on,
        PurchaseOption(purchase.category_id, category_name),
        recipient,
        purchase.comment,
    )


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

    async def list(self, token: str | None) -> list[PurchasedItem]:
        async with connect(self._sessions) as session:
            account, _, _ = await self._access(session, token)
            return [purchased_item(*row) for row in await list_purchases(session, account.home_id)]

    async def sync(self, token: str | None, request: PurchaseSyncRequest) -> PurchaseSyncResult:
        async with connect(self._sessions) as session, session.begin():
            account, _, time_zone = await self._access(session, token, lock_home=True)
            state = await lock_purchase_sync_state(session, account.home_id)
            refreshed_at = self._clock()
            current = refreshed_at.astimezone(time_zone).date().replace(day=1)
            previous = previous_month(current)
            earliest = previous_month(previous)
            months = {current, previous, earliest}
            months.update(month for month in request.retained_months if month < earliest)
            if request.requested_month is not None and request.requested_month < earliest:
                months.add(request.requested_month)
            results = await sync_months(session, state, months, request.cursors)
            return PurchaseSyncResult(
                account.home_id, state.generation, state.revision, refreshed_at, current, results
            )

    async def details(self, token: str | None, purchase_id: int) -> PurchaseDetails:
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            row = await get_purchase(session, account.home_id, purchase_id)
            if row is None:
                raise PurchaseNotFoundError
            return self._details(account, purchased_item(*row), row[0].version, state.generation)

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
    ) -> PurchasedItem:
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, submission_id)
            now = self._clock()
            if submission.mutation_target_id is not None:
                raise ResultUnavailableError

            fingerprint = draft.fingerprint()
            if category_generation is not None:
                fingerprint = sha256(category_generation.bytes + fingerprint).digest()
            if submission.purchase_id is not None:
                if submission.fingerprint != fingerprint:
                    raise ResultUnavailableError
                row = await get_purchase(session, account.home_id, submission.purchase_id)
                if row is None:
                    raise ResultUnavailableError
                return purchased_item(*row)

            if not starts_on <= draft.purchased_on <= now.astimezone(time_zone).date():
                raise DateOutOfRangeError
            category, recipient = await self._references(session, account.home_id, draft)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if category_generation is not None and state.generation != category_generation:
                raise CategoryUnavailableError

            purchase = Purchase(
                home_id=account.home_id,
                name=draft.name,
                status=PurchaseStatus.PURCHASED,
                amount_kopecks=draft.amount_kopecks,
                purchased_on=draft.purchased_on,
                category_id=category.id,
                recipient_id=draft.recipient_id,
                comment=draft.comment,
            )
            session.add(purchase)
            await session.flush()
            submission.purchase_id = purchase.id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session, state, purchase.id, after=purchase.purchased_on.replace(day=1)
            )
            return purchased_item(purchase, category.name, recipient.name if recipient else None)

    async def edit(
        self,
        token: str | None,
        purchase_id: int,
        submission_id: UUID,
        expected_version: int,
        draft: PurchaseDraft,
        *,
        expected_generation: UUID | None = None,
    ) -> PurchaseDetails | None:
        command = f"edit:{purchase_id}:{expected_version}:"
        if expected_generation is not None:
            command += f"{expected_generation}:"
        fingerprint = sha256(command.encode() + draft.fingerprint()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, lock_home=True)
            submission = await self._submission(session, account, submission_id)
            applied = self._was_applied(submission, purchase_id, fingerprint)
            row = await get_purchase(session, account.home_id, purchase_id, lock=not applied)
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if expected_generation is not None and expected_generation != state.generation:
                raise PurchaseVersionConflictError
            if applied:
                return (
                    self._details(account, purchased_item(*row), row[0].version, state.generation)
                    if row
                    else None
                )

            if row is None:
                raise PurchaseNotFoundError
            purchase = row[0]
            if purchase.version != expected_version:
                raise PurchaseVersionConflictError
            if not starts_on <= draft.purchased_on <= self._clock().astimezone(time_zone).date():
                raise DateOutOfRangeError
            category, recipient = await self._references(session, account.home_id, draft)

            original_month = purchase.purchased_on.replace(day=1)
            purchase.name = draft.name
            purchase.amount_kopecks = draft.amount_kopecks
            purchase.purchased_on = draft.purchased_on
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
                after=purchase.purchased_on.replace(day=1),
            )
            item = purchased_item(purchase, category.name, recipient.name if recipient else None)
            return self._details(account, item, purchase.version, state.generation)

    async def delete(
        self,
        token: str | None,
        purchase_id: int,
        submission_id: UUID,
        expected_version: int,
        *,
        expected_generation: UUID | None = None,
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
            row = (
                None
                if applied
                else await get_purchase(session, account.home_id, purchase_id, lock=True)
            )
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if expected_generation is not None and expected_generation != state.generation:
                raise PurchaseVersionConflictError
            if applied:
                return
            if row is None:
                raise PurchaseNotFoundError
            purchase = row[0]
            if purchase.version != expected_version:
                raise PurchaseVersionConflictError

            await session.delete(purchase)
            submission.mutation_target_id = purchase_id
            submission.fingerprint = fingerprint
            await record_purchase_change(
                session, state, purchase_id, before=purchase.purchased_on.replace(day=1)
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
        account: SessionContext, purchase: PurchasedItem, version: int, generation: UUID
    ) -> PurchaseDetails:
        return PurchaseDetails(
            purchase, version, account.role == AccountRole.ADMINISTRATOR, generation
        )
