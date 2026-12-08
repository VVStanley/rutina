from collections.abc import Callable
from datetime import date, datetime
from hashlib import sha256
from json import dumps
from uuid import UUID
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.finance import (
    finance_totals,
    income_by_id,
    income_changes,
    income_snapshots,
    mark_income_change,
)
from rutina.db.queries.homes import get_home
from rutina.db.queries.purchases import (
    find_reference,
    get_purchase,
    lock_purchase_sync_state,
    lock_submission,
    mark_purchase_sync_change,
)
from rutina.db.queries.refunds import (
    mark_refund_change,
    refund_changes,
    refund_for_purchase,
    refund_snapshots,
)
from rutina.db.session import connect
from rutina.errors import AppError, ErrorCode
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.models import Home
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.finance.models import Income, Refund
from rutina.features.finance.types import (
    FinanceBalance,
    FinanceMutation,
    FinanceSync,
    IncomeDraft,
    IncomeItem,
    IncomeMonth,
    RefundDraft,
    RefundItem,
    RefundMonth,
)
from rutina.features.purchases.errors import (
    CategoryUnavailableError,
    DateOutOfRangeError,
    HomeNotConfiguredError,
    PurchaseNotFoundError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import (
    Category,
    Purchase,
    PurchaseSubmission,
    PurchaseSyncState,
)
from rutina.features.purchases.types import PurchaseStatus, PurchaseSyncCursor


class IncomeNotFoundError(AppError):
    code = ErrorCode.INCOME_NOT_FOUND


class FinanceVersionConflictError(AppError):
    code = ErrorCode.FINANCE_VERSION_CONFLICT


def income_item(income: Income) -> IncomeItem:
    return IncomeItem(
        income.id,
        income.amount_kopecks,
        income.received_on,
        income.category_id,
        income.comment,
        income.version,
    )


class RefundAmountError(AppError):
    code = ErrorCode.INVALID_REQUEST


def refund_item(refund: Refund, purchase: Purchase, recipient_name: str | None) -> RefundItem:
    assert purchase.amount_kopecks is not None and purchase.purchased_on is not None
    return RefundItem(
        refund.id,
        purchase.id,
        purchase.name,
        purchase.amount_kopecks,
        purchase.purchased_on,
        purchase.category_id,
        purchase.recipient_id,
        recipient_name,
        refund.amount_kopecks,
        refund.received_on,
        refund.version,
    )


def month_positions(
    state: PurchaseSyncState,
    months: set[date],
    request_cursors: list[PurchaseSyncCursor],
) -> tuple[list[date], dict[date, int]]:
    cursors: dict[date, PurchaseSyncCursor] = {}
    conflicting: set[date] = set()
    for candidate in request_cursors:
        if cursors.setdefault(candidate.month, candidate) != candidate:
            conflicting.add(candidate.month)
    snapshots: list[date] = []
    after: dict[date, int] = {}
    for month in months:
        cursor = cursors.get(month)
        if (
            cursor is None
            or month in conflicting
            or cursor.home_id != state.home_id
            or cursor.generation != state.generation
            or cursor.revision > state.revision
        ):
            snapshots.append(month)
        elif cursor.revision < state.revision:
            after[month] = cursor.revision
    return snapshots, after


async def sync_refunds(
    session: AsyncSession,
    state: PurchaseSyncState,
    months: set[date],
    request_cursors: list[PurchaseSyncCursor],
) -> list[RefundMonth]:
    snapshots, after = month_positions(state, months, request_cursors)
    periods = {
        month: RefundMonth(month, month in snapshots, [], [])
        for month in sorted(months, reverse=True)
    }
    if snapshots:
        for refund, purchase, recipient_name in await refund_snapshots(
            session, state.home_id, snapshots
        ):
            periods[refund.received_on.replace(day=1)].refunds.append(
                refund_item(refund, purchase, recipient_name)
            )
    if after:
        for change, changed_refund, linked_purchase, changed_recipient_name in await refund_changes(
            session, state.home_id, after
        ):
            if change.removed:
                periods[change.month].removed_ids.append(change.refund_id)
            elif changed_refund is not None and linked_purchase is not None:
                periods[change.month].refunds.append(
                    refund_item(changed_refund, linked_purchase, changed_recipient_name)
                )
    return list(periods.values())


async def sync_finances(
    session: AsyncSession,
    state: PurchaseSyncState,
    account: SessionContext,
    today: date,
    months: set[date],
    request_cursors: list[PurchaseSyncCursor],
    refund_cursors: list[PurchaseSyncCursor] | None,
) -> FinanceSync:
    home = await get_home(session, account.home_id)
    if home.accounting_starts_on is None or home.opening_balance_kopecks is None:
        raise HomeNotConfiguredError

    snapshots, after = month_positions(state, months, request_cursors)
    periods = {
        month: IncomeMonth(month, month in snapshots, [], [])
        for month in sorted(months, reverse=True)
    }
    if snapshots:
        for income in await income_snapshots(session, state.home_id, snapshots):
            periods[income.received_on.replace(day=1)].incomes.append(income_item(income))
    if after:
        for change, changed_income in await income_changes(session, state.home_id, after):
            if change.removed:
                periods[change.month].removed_ids.append(change.income_id)
            elif changed_income is not None:
                periods[change.month].incomes.append(income_item(changed_income))

    received, spent, refunded = await finance_totals(
        session, account.home_id, home.accounting_starts_on, today
    )
    return FinanceSync(
        FinanceBalance(
            home.opening_balance_kopecks,
            home.opening_balance_version,
            home.opening_balance_kopecks + received - spent + refunded,
            home.accounting_starts_on,
            today,
            account.role == AccountRole.ADMINISTRATOR,
        ),
        list(periods.values()),
        await sync_refunds(session, state, months, refund_cursors)
        if refund_cursors is not None
        else None,
    )


class FinanceService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def _access(
        self,
        session: AsyncSession,
        token: str | None,
        *,
        manage: bool = False,
        opening: bool = False,
    ) -> tuple[SessionContext, Home, date, date]:
        now = self._clock()
        account = await require_session(session, token, now, lock_access=True)
        if manage and account.role != AccountRole.ADMINISTRATOR:
            raise HomeForbiddenError
        home = await get_home(session, account.home_id, lock="update" if opening else "share")
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return (
            account,
            home,
            home.accounting_starts_on,
            now.astimezone(ZoneInfo(home.time_zone)).date(),
        )

    async def _submission(
        self, session: AsyncSession, account: SessionContext, command: FinanceMutation
    ) -> PurchaseSubmission:
        submission = await lock_submission(
            session, command.submission_id, account.home_id, account.account_id
        )
        if (
            submission is None
            or submission.purchase_id is not None
            or submission.expires_at <= self._clock()
        ):
            raise ResultUnavailableError
        return submission

    @staticmethod
    def _applied(submission: PurchaseSubmission, fingerprint: bytes) -> int | None:
        if submission.fingerprint is None:
            return None
        if submission.fingerprint != fingerprint or submission.mutation_target_id is None:
            raise ResultUnavailableError
        return submission.mutation_target_id

    async def details(
        self, token: str | None, income_id: int, generation: UUID | None
    ) -> IncomeItem:
        async with connect(self._sessions) as session, session.begin():
            account, _, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            if generation is not None and generation != state.generation:
                raise FinanceVersionConflictError
            income = await income_by_id(session, account.home_id, income_id)
            if income is None:
                raise IncomeNotFoundError
            return income_item(income)

    async def save_income(
        self,
        token: str | None,
        command: FinanceMutation,
        draft: IncomeDraft | None,
        *,
        income_id: int | None = None,
        version: int | None = None,
    ) -> int:
        fields = (
            (draft.amount_kopecks, draft.received_on.isoformat(), draft.category_id, draft.comment)
            if draft is not None
            else None
        )
        fingerprint = sha256(
            dumps(("income", income_id, version, str(command.generation), fields)).encode()
        ).digest()
        async with connect(self._sessions) as session, session.begin():
            account, home, starts_on, today = await self._access(
                session, token, manage=draft is None
            )
            submission = await self._submission(session, account, command)
            state = await lock_purchase_sync_state(session, home.id, write=True)
            applied = self._applied(submission, fingerprint)
            if applied is not None:
                return applied
            if command.generation != state.generation:
                raise FinanceVersionConflictError

            income = (
                await income_by_id(session, home.id, income_id) if income_id is not None else None
            )
            if income_id is not None and income is None:
                raise IncomeNotFoundError
            if income is not None and income.version != version:
                raise FinanceVersionConflictError
            before = income.received_on.replace(day=1) if income is not None else None
            after = None
            if draft is not None:
                if not starts_on <= draft.received_on <= today:
                    raise DateOutOfRangeError
                if await find_reference(session, home.id, draft.category_id, Category) is None:
                    raise CategoryUnavailableError
                if income is None:
                    income = Income(home_id=home.id, version=1)
                    session.add(income)
                else:
                    income.version += 1
                income.amount_kopecks = draft.amount_kopecks
                income.received_on = draft.received_on
                income.category_id = draft.category_id
                income.comment = draft.comment
                after = draft.received_on.replace(day=1)
            elif income is not None:
                await session.delete(income)
            else:
                raise IncomeNotFoundError
            await session.flush()

            state.revision += 1
            if before is not None and before != after:
                await mark_income_change(session, state, income.id, before, removed=True)
            if after is not None:
                await mark_income_change(session, state, income.id, after, removed=False)
            submission.mutation_target_id = income.id
            submission.fingerprint = fingerprint
            return income.id

    async def refund_details(
        self,
        token: str | None,
        purchase_id: int,
        refund_id: int,
        generation: UUID,
    ) -> RefundItem:
        async with connect(self._sessions) as session, session.begin():
            account, _, _, _ = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            if generation != state.generation:
                raise FinanceVersionConflictError
            row = await get_purchase(session, account.home_id, purchase_id)
            refund = await refund_for_purchase(session, account.home_id, purchase_id)
            if row is None or refund is None or refund.id != refund_id:
                raise PurchaseNotFoundError
            return refund_item(refund, row[0], row[2])

    async def save_refund(
        self,
        token: str | None,
        command: FinanceMutation,
        purchase_id: int,
        version: int,
        draft: RefundDraft | None,
        *,
        refund_id: int | None = None,
    ) -> int:
        fields = (
            (draft.amount_kopecks, draft.received_on.isoformat()) if draft is not None else None
        )
        fingerprint = sha256(
            dumps(
                ("refund", purchase_id, refund_id, version, str(command.generation), fields)
            ).encode()
        ).digest()
        async with connect(self._sessions) as session, session.begin():
            account, home, _, today = await self._access(session, token, manage=draft is None)
            submission = await self._submission(session, account, command)
            applied = self._applied(submission, fingerprint)
            if applied is not None:
                return applied
            # Match purchase mutations: lock the purchase before taking the house revision lock.
            row = await get_purchase(session, home.id, purchase_id, lock=True)
            state = await lock_purchase_sync_state(session, home.id, write=True)
            if command.generation != state.generation:
                raise FinanceVersionConflictError
            if row is None:
                raise PurchaseNotFoundError
            purchase = row[0]
            refund = await refund_for_purchase(session, home.id, purchase_id)
            if refund_id is None:
                if refund is not None or purchase.version != version:
                    raise FinanceVersionConflictError
            elif refund is None or refund.id != refund_id:
                raise PurchaseNotFoundError
            elif refund.version != version:
                raise FinanceVersionConflictError
            bought_on = purchase.purchased_on
            if purchase.status != PurchaseStatus.PURCHASED or bought_on is None:
                raise FinanceVersionConflictError
            before = refund.received_on.replace(day=1) if refund is not None else None
            after = None
            if draft is not None:
                if (
                    purchase.amount_kopecks is None
                    or not 0 < draft.amount_kopecks <= purchase.amount_kopecks
                ):
                    raise RefundAmountError
                if not bought_on <= draft.received_on <= today:
                    raise DateOutOfRangeError
                if refund is None:
                    refund = Refund(home_id=home.id, purchase_id=purchase_id, version=1)
                    session.add(refund)
                else:
                    refund.version += 1
                refund.amount_kopecks = draft.amount_kopecks
                refund.received_on = draft.received_on
                after = draft.received_on.replace(day=1)
            elif refund is not None:
                await session.delete(refund)
            else:
                raise PurchaseNotFoundError

            state.revision += 1
            if refund_id is None or draft is None:
                purchase.version += 1
                await mark_purchase_sync_change(
                    session, state, bought_on.replace(day=1), purchase_id, removed=False
                )
            await session.flush()
            if before is not None and before != after:
                await mark_refund_change(session, state, refund, before, removed=True)
            if after is not None:
                await mark_refund_change(session, state, refund, after)
            submission.mutation_target_id = refund.id
            submission.fingerprint = fingerprint
            return refund.id

    async def correct_opening(
        self, token: str | None, command: FinanceMutation, version: int, amount: int
    ) -> int:
        fingerprint = sha256(f"opening:{command.generation}:{version}:{amount}".encode()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, home, _, _ = await self._access(session, token, manage=True, opening=True)
            submission = await self._submission(session, account, command)
            state = await lock_purchase_sync_state(session, home.id, write=True)
            applied = self._applied(submission, fingerprint)
            if applied is not None:
                return applied
            if command.generation != state.generation:
                raise FinanceVersionConflictError
            if version != home.opening_balance_version:
                raise FinanceVersionConflictError
            home.opening_balance_kopecks = amount
            home.opening_balance_version += 1
            state.revision += 1
            submission.mutation_target_id = home.opening_balance_version
            submission.fingerprint = fingerprint
            return home.opening_balance_version
