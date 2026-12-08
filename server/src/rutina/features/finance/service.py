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
from rutina.db.queries.purchases import find_reference, lock_purchase_sync_state, lock_submission
from rutina.db.session import connect
from rutina.errors import AppError, ErrorCode
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.models import Home
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.finance.models import Income
from rutina.features.finance.types import (
    FinanceBalance,
    FinanceMutation,
    FinanceSync,
    IncomeDraft,
    IncomeItem,
    IncomeMonth,
)
from rutina.features.purchases.errors import (
    CategoryUnavailableError,
    DateOutOfRangeError,
    HomeNotConfiguredError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import Category, PurchaseSubmission, PurchaseSyncState
from rutina.features.purchases.types import PurchaseSyncCursor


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


async def sync_finances(
    session: AsyncSession,
    state: PurchaseSyncState,
    account: SessionContext,
    today: date,
    months: set[date],
    request_cursors: list[PurchaseSyncCursor],
) -> FinanceSync:
    home = await get_home(session, account.home_id)
    if home.accounting_starts_on is None or home.opening_balance_kopecks is None:
        raise HomeNotConfiguredError

    cursors: dict[date, PurchaseSyncCursor] = {}
    conflicting: set[date] = set()
    for candidate in request_cursors:
        if cursors.setdefault(candidate.month, candidate) != candidate:
            conflicting.add(candidate.month)
    snapshots: list[date] = []
    after: dict[date, int] = {}
    periods: dict[date, IncomeMonth] = {}
    for month in sorted(months, reverse=True):
        cursor = cursors.get(month)
        valid = (
            cursor is not None
            and cursor.home_id == state.home_id
            and cursor.generation == state.generation
            and cursor.revision <= state.revision
            and month not in conflicting
        )
        periods[month] = IncomeMonth(month, not valid, [], [])
        if not valid:
            snapshots.append(month)
        elif cursor is not None and cursor.revision < state.revision:
            after[month] = cursor.revision
    if snapshots:
        for income in await income_snapshots(session, state.home_id, snapshots):
            periods[income.received_on.replace(day=1)].incomes.append(income_item(income))
    if after:
        for change, changed_income in await income_changes(session, state.home_id, after):
            if change.removed:
                periods[change.month].removed_ids.append(change.income_id)
            elif changed_income is not None:
                periods[change.month].incomes.append(income_item(changed_income))

    received, spent = await finance_totals(
        session, account.home_id, home.accounting_starts_on, today
    )
    return FinanceSync(
        FinanceBalance(
            home.opening_balance_kopecks,
            home.opening_balance_version,
            home.opening_balance_kopecks + received - spent,
            home.accounting_starts_on,
            today,
            account.role == AccountRole.ADMINISTRATOR,
        ),
        list(periods.values()),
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
