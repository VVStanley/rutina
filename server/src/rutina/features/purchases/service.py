from collections.abc import Callable
from datetime import date, datetime, timedelta
from uuid import UUID, uuid4
from zoneinfo import ZoneInfo

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.purchases import (
    find_reference,
    get_home,
    get_purchase,
    list_purchases,
    lock_submission,
    reference_options,
    remove_expired_submissions,
)
from rutina.db.session import connect
from rutina.features.auth.service import require_session
from rutina.features.auth.types import SessionContext
from rutina.features.purchases.errors import (
    CategoryUnavailableError,
    DateOutOfRangeError,
    HomeNotConfiguredError,
    RecipientUnavailableError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import Category, FamilyCard, Purchase, PurchaseSubmission
from rutina.features.purchases.types import (
    PurchasedItem,
    PurchaseDraft,
    PurchaseForm,
    PurchaseOption,
    PurchaseStatus,
)

SUBMISSION_LIFETIME = timedelta(hours=24)
SUBMISSION_CLEANUP_BATCH_SIZE = 100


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
        self, session: AsyncSession, token: str | None, *, write: bool = False
    ) -> tuple[SessionContext, date, ZoneInfo]:
        account = await require_session(session, token, self._clock(), lock_access=True)
        home = await get_home(session, account.home_id, lock=write)
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return account, home.accounting_starts_on, ZoneInfo(home.time_zone)

    async def list(self, token: str | None) -> list[PurchasedItem]:
        async with connect(self._sessions) as session:
            account, _, _ = await self._access(session, token)
            return [purchased_item(*row) for row in await list_purchases(session, account.home_id)]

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
            account, _, _ = await self._access(session, token, write=True)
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
        self, token: str | None, submission_id: UUID, draft: PurchaseDraft
    ) -> PurchasedItem:
        async with connect(self._sessions) as session, session.begin():
            account, starts_on, time_zone = await self._access(session, token, write=True)
            submission = await lock_submission(
                session, submission_id, account.home_id, account.account_id
            )
            now = self._clock()
            if submission is None or submission.expires_at <= now:
                raise ResultUnavailableError

            fingerprint = draft.fingerprint()
            if submission.purchase_id is not None:
                if submission.fingerprint != fingerprint:
                    raise ResultUnavailableError
                return purchased_item(
                    *(await get_purchase(session, account.home_id, submission.purchase_id))
                )

            if not starts_on <= draft.purchased_on <= now.astimezone(time_zone).date():
                raise DateOutOfRangeError
            category = await find_reference(session, account.home_id, draft.category_id, Category)
            if category is None:
                raise CategoryUnavailableError
            recipient = None
            if draft.recipient_id is not None:
                recipient = await find_reference(
                    session, account.home_id, draft.recipient_id, FamilyCard
                )
                if recipient is None:
                    raise RecipientUnavailableError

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
            return purchased_item(purchase, category.name, recipient.name if recipient else None)
