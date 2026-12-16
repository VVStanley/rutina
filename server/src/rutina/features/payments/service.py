from calendar import monthrange
from collections.abc import Callable, Iterator
from datetime import date, datetime
from hashlib import sha256
from uuid import UUID
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.homes import get_home
from rutina.db.queries.payments import (
    PaymentRow,
    ScheduleRow,
    payment,
    period_payments,
    schedule,
    schedules,
)
from rutina.db.queries.purchases import find_reference, lock_purchase_sync_state, lock_submission
from rutina.db.session import connect
from rutina.features.auth.service import require_session
from rutina.features.auth.types import SessionContext
from rutina.features.homes.models import FamilyCard
from rutina.features.payments.models import PaymentSchedule
from rutina.features.payments.types import (
    PaymentCadence,
    PaymentCommand,
    PaymentItem,
    PaymentPlan,
    PaymentResult,
    ScheduleDraft,
    ScheduleItem,
)
from rutina.features.purchases.errors import (
    CategoryUnavailableError,
    DateOutOfRangeError,
    HomeNotConfiguredError,
    PurchaseNotFoundError,
    PurchaseVersionConflictError,
    RecipientUnavailableError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import Category, Purchase, PurchaseSubmission
from rutina.features.purchases.service import purchase_month, record_purchase_change
from rutina.features.purchases.types import PurchaseStatus


def due_date(item: PaymentSchedule, month: date) -> date | None:
    first = item.first_on
    if item.cadence == PaymentCadence.YEARLY and month.month != first.month:
        return None
    due = month.replace(day=min(first.day, monthrange(month.year, month.month)[1]))
    if due < first or (item.ends_on is not None and due > item.ends_on):
        return None
    return due


def months_between(first: date, last: date) -> Iterator[date]:
    for index in range(first.year * 12 + first.month - 1, last.year * 12 + last.month):
        year, month_index = divmod(index, 12)
        yield date(year, month_index + 1, 1)


def describe_schedule(row: ScheduleRow) -> ScheduleItem:
    item, category, recipient = row
    return ScheduleItem(
        item.id,
        item.name,
        item.cadence,
        item.first_on,
        item.ends_on,
        item.amount_kopecks,
        category,
        recipient,
    )


def planned_payment(row: ScheduleRow, month: date, due: date) -> PaymentItem:
    item, category, recipient = row
    return PaymentItem(item.id, month, due, item.name, item.amount_kopecks, category, recipient)


def describe_payment(row: PaymentRow) -> PaymentItem:
    item, category, recipient, refund_id = row
    assert (
        item.schedule_id is not None and item.schedule_month is not None and item.due_on is not None
    )
    return PaymentItem(
        item.schedule_id,
        item.schedule_month,
        item.due_on,
        item.name,
        item.amount_kopecks,
        category,
        recipient,
        item.purchased_on,
        item.id,
        item.version,
        refund_id,
    )


class PaymentService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine, expire_on_commit=False)
        self._clock = clock

    async def _access(
        self, session: AsyncSession, token: str | None
    ) -> tuple[SessionContext, date, date]:
        account = await require_session(session, token, self._clock(), lock_access=True)
        home = await get_home(session, account.home_id, lock="share")
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return (
            account,
            home.accounting_starts_on,
            self._clock().astimezone(ZoneInfo(home.time_zone)).date(),
        )

    async def _receipt(
        self,
        session: AsyncSession,
        account: SessionContext,
        submission_id: UUID,
        fingerprint: bytes,
    ) -> PurchaseSubmission:
        receipt = await lock_submission(session, submission_id, account.home_id, account.account_id)
        if (
            receipt is None
            or receipt.expires_at <= self._clock()
            or receipt.purchase_id is not None
            or (receipt.fingerprint is not None and receipt.fingerprint != fingerprint)
        ):
            raise ResultUnavailableError
        return receipt

    async def read(
        self,
        token: str | None,
        first: date,
        last: date,
        known_generation: UUID | None,
        known_digest: str | None,
    ) -> PaymentPlan:
        async with connect(self._sessions) as session, session.begin():
            account, _, today = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            rows = await schedules(session, account.home_id)
            materialized = map(
                describe_payment, await period_payments(session, account.home_id, first, last)
            )
            saved = {(item.schedule_id, item.month): item for item in materialized}
            for row in rows:
                for month in months_between(first, last):
                    due = due_date(row[0], month)
                    if due is not None and first <= due <= last:
                        saved.setdefault((row[0].id, month), planned_payment(row, month, due))
            items = sorted(
                saved.values(), key=lambda item: (item.due_on, item.schedule_id, item.month)
            )
            catalog = [describe_schedule(row) for row in rows]
            digest = sha256(repr((catalog, items)).encode()).hexdigest()
            if known_generation == state.generation and known_digest == digest:
                return PaymentPlan(
                    state.generation, account.home_id, state.revision, digest, today, None, None
                )
            return PaymentPlan(
                state.generation, account.home_id, state.revision, digest, today, catalog, items
            )

    async def create(
        self, token: str | None, submission_id: UUID, generation: UUID, draft: ScheduleDraft
    ) -> ScheduleItem:
        fingerprint = sha256(f"payment-schedule:{generation}:{draft!r}".encode()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, _, _ = await self._access(session, token)
            home_id = account.home_id
            receipt = await self._receipt(session, account, submission_id, fingerprint)
            state = await lock_purchase_sync_state(session, home_id, write=True)
            if generation != state.generation:
                raise PurchaseVersionConflictError
            if receipt.mutation_target_id is not None:
                row = await schedule(session, home_id, receipt.mutation_target_id)
                if row is None:
                    raise ResultUnavailableError
                return describe_schedule(row)
            if draft.ends_on is not None and draft.ends_on < draft.first_on:
                raise DateOutOfRangeError
            category = await find_reference(session, home_id, draft.category_id, Category)
            if category is None:
                raise CategoryUnavailableError
            recipient = None
            if draft.recipient_id is not None:
                recipient = await find_reference(session, home_id, draft.recipient_id, FamilyCard)
                if recipient is None:
                    raise RecipientUnavailableError
            item = PaymentSchedule(
                home_id=home_id,
                name=draft.name,
                cadence=draft.cadence,
                first_on=draft.first_on,
                ends_on=draft.ends_on,
                amount_kopecks=draft.amount_kopecks,
                category_id=category.id,
                recipient_id=recipient.id if recipient else None,
            )
            session.add(item)
            await session.flush()
            state.revision += 1
            receipt.mutation_target_id = item.id
            receipt.fingerprint = fingerprint
            return describe_schedule((item, category.name, recipient.name if recipient else None))

    async def transition(self, token: str | None, command: PaymentCommand) -> PaymentResult:
        fingerprint = sha256(f"scheduled-payment:{command!r}".encode()).digest()
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, today = await self._access(session, token)
            home_id = account.home_id
            receipt = await self._receipt(session, account, command.submission_id, fingerprint)
            state = await lock_purchase_sync_state(session, home_id, write=True)
            if command.generation != state.generation:
                raise PurchaseVersionConflictError
            row = await schedule(session, home_id, command.schedule_id)
            if row is None:
                raise PurchaseNotFoundError
            materialized = await payment(session, home_id, command.schedule_id, command.month)
            if materialized is None:
                due = due_date(row[0], command.month)
                if due is None:
                    raise PurchaseNotFoundError
                current = planned_payment(row, command.month, due)
            else:
                current = describe_payment(materialized)
            if receipt.mutation_target_id is not None:
                if current.purchase_id != receipt.mutation_target_id:
                    raise ResultUnavailableError
                return PaymentResult(current, state.generation)

            paid = current.purchased_on is not None
            confirmation = command.confirmation
            if paid and confirmation == (current.amount_kopecks, current.purchased_on):
                receipt.mutation_target_id = current.purchase_id
                receipt.fingerprint = fingerprint
                return PaymentResult(current, state.generation, already_paid=True)
            if command.version != current.version or paid == (confirmation is not None):
                raise PurchaseVersionConflictError
            if confirmation is not None:
                if not starts_on <= confirmation[1] <= today:
                    raise DateOutOfRangeError
                if current.due_on > today and command.advance_due_on != current.due_on:
                    return PaymentResult(current, state.generation, confirm_advance=True)
            elif current.refund_id is not None:
                raise PurchaseVersionConflictError

            if materialized is None:
                source = row[0]
                item = Purchase(
                    home_id=home_id,
                    name=source.name,
                    category_id=source.category_id,
                    recipient_id=source.recipient_id,
                    due_on=current.due_on,
                    schedule_id=source.id,
                    schedule_month=command.month,
                    version=0,
                )
                session.add(item)
            else:
                item = materialized[0]
            before = purchase_month(item)
            if confirmation is None:
                item.status = PurchaseStatus.PLANNED
                item.purchased_on = None
            else:
                item.status = PurchaseStatus.PURCHASED
                item.amount_kopecks, item.purchased_on = confirmation
            item.version += 1
            await session.flush()
            receipt.mutation_target_id = item.id
            receipt.fingerprint = fingerprint
            await record_purchase_change(
                session, state, item.id, before=before, after=purchase_month(item)
            )
            updated = describe_payment(
                (item, current.category, current.recipient, current.refund_id)
            )
            return PaymentResult(updated, state.generation)
