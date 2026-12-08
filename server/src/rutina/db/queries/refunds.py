from collections.abc import Collection
from datetime import date, timedelta

from sqlalchemy import and_, or_, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.finance.models import Refund, RefundSyncChange
from rutina.features.homes.models import FamilyCard
from rutina.features.purchases.models import Purchase, PurchaseSyncState

_PURCHASE_MATCH = and_(Purchase.home_id == Refund.home_id, Purchase.id == Refund.purchase_id)
_RECIPIENT_MATCH = and_(
    FamilyCard.home_id == Purchase.home_id, FamilyCard.id == Purchase.recipient_id
)


async def refund_for_purchase(
    session: AsyncSession, home_id: int, purchase_id: int
) -> Refund | None:
    query = select(Refund).where(Refund.home_id == home_id, Refund.purchase_id == purchase_id)
    return (await session.scalars(query)).one_or_none()


async def refund_links(
    session: AsyncSession, home_id: int, purchase_ids: Collection[int]
) -> dict[int, int]:
    if not purchase_ids:
        return {}
    query = select(Refund.purchase_id, Refund.id).where(
        Refund.home_id == home_id, Refund.purchase_id.in_(purchase_ids)
    )
    return dict((await session.execute(query)).tuples().all())


async def refund_snapshots(
    session: AsyncSession, home_id: int, months: list[date]
) -> list[tuple[Refund, Purchase, str | None]]:
    query = (
        select(Refund, Purchase, FamilyCard.name)
        .join(Purchase, _PURCHASE_MATCH)
        .outerjoin(FamilyCard, _RECIPIENT_MATCH)
        .where(
            Refund.home_id == home_id,
            or_(
                *(
                    Refund.received_on.between(
                        month, (month + timedelta(days=31)).replace(day=1) - timedelta(days=1)
                    )
                    for month in months
                )
            ),
        )
    )
    return list((await session.execute(query)).tuples().all())


async def refund_changes(
    session: AsyncSession, home_id: int, revisions: dict[date, int]
) -> list[tuple[RefundSyncChange, Refund | None, Purchase | None, str | None]]:
    query = (
        select(RefundSyncChange, Refund, Purchase, FamilyCard.name)
        .outerjoin(
            Refund,
            (Refund.home_id == RefundSyncChange.home_id)
            & (Refund.id == RefundSyncChange.refund_id)
            & ~RefundSyncChange.removed,
        )
        .outerjoin(Purchase, _PURCHASE_MATCH)
        .outerjoin(FamilyCard, _RECIPIENT_MATCH)
        .where(
            RefundSyncChange.home_id == home_id,
            or_(
                *(
                    (RefundSyncChange.month == month) & (RefundSyncChange.revision > revision)
                    for month, revision in revisions.items()
                )
            ),
        )
    )
    return list((await session.execute(query)).tuples().all())


async def mark_refund_change(
    session: AsyncSession,
    state: PurchaseSyncState,
    refund: Refund,
    month: date,
    *,
    removed: bool = False,
) -> None:
    statement = insert(RefundSyncChange).values(
        home_id=state.home_id,
        month=month,
        refund_id=refund.id,
        revision=state.revision,
        removed=removed,
    )
    await session.execute(
        statement.on_conflict_do_update(
            constraint="pk_refund_sync_changes",
            set_={"revision": statement.excluded.revision, "removed": statement.excluded.removed},
        )
    )
