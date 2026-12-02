from collections.abc import Sequence
from datetime import date, datetime
from uuid import UUID

from sqlalchemy import Select, and_, delete, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.auth.models import Home
from rutina.features.purchases.models import (
    Category,
    FamilyCard,
    Purchase,
    PurchaseSubmission,
    PurchaseSyncChange,
    PurchaseSyncState,
)
from rutina.features.purchases.types import PurchaseOption


async def get_home(session: AsyncSession, home_id: int, *, lock: bool = False) -> Home:
    query = select(Home).where(Home.id == home_id)
    if lock:
        query = query.with_for_update(read=True)
    return (await session.scalars(query)).one()


async def reference_options(
    session: AsyncSession, home_id: int, model: type[Category] | type[FamilyCard]
) -> list[PurchaseOption]:
    rows = await session.execute(
        select(model.id, model.name).where(model.home_id == home_id).order_by(model.name, model.id)
    )
    return [PurchaseOption(*row) for row in rows.tuples()]


async def find_reference(
    session: AsyncSession, home_id: int, item_id: int, model: type[Category] | type[FamilyCard]
) -> PurchaseOption | None:
    row = (
        (
            await session.execute(
                select(model.id, model.name)
                .where(model.home_id == home_id, model.id == item_id)
                .with_for_update(read=True, key_share=True)
            )
        )
        .tuples()
        .one_or_none()
    )
    return PurchaseOption(*row) if row is not None else None


def _select_purchases(home_id: int) -> Select[tuple[Purchase, str, str]]:
    return (
        select(Purchase, Category.name, FamilyCard.name)
        .join(
            Category,
            and_(Category.home_id == Purchase.home_id, Category.id == Purchase.category_id),
        )
        .outerjoin(
            FamilyCard,
            and_(FamilyCard.home_id == Purchase.home_id, FamilyCard.id == Purchase.recipient_id),
        )
        .where(Purchase.home_id == home_id)
    )


async def list_purchases(
    session: AsyncSession, home_id: int
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = _select_purchases(home_id).order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    return (await session.execute(query)).tuples().all()


async def lock_purchase_sync_state(
    session: AsyncSession, home_id: int, *, write: bool = False
) -> PurchaseSyncState:
    query = (
        select(PurchaseSyncState)
        .where(PurchaseSyncState.home_id == home_id)
        .with_for_update(read=not write)
    )
    state = await session.scalar(query)
    if state is not None:
        return state
    await session.execute(
        insert(PurchaseSyncState).values(home_id=home_id).on_conflict_do_nothing()
    )
    return (await session.scalars(query)).one()


async def purchase_month_snapshot(
    session: AsyncSession, home_id: int, month: date, next_month: date
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = (
        _select_purchases(home_id)
        .where(Purchase.purchased_on >= month, Purchase.purchased_on < next_month)
        .order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    )
    return (await session.execute(query)).tuples().all()


async def changed_month_purchases(
    session: AsyncSession, home_id: int, month: date, after_revision: int
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = (
        _select_purchases(home_id)
        .join(
            PurchaseSyncChange,
            and_(
                PurchaseSyncChange.home_id == Purchase.home_id,
                PurchaseSyncChange.purchase_id == Purchase.id,
            ),
        )
        .where(
            PurchaseSyncChange.month == month,
            PurchaseSyncChange.revision > after_revision,
            PurchaseSyncChange.removed.is_(False),
        )
        .order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    )
    return (await session.execute(query)).tuples().all()


async def removed_month_purchase_ids(
    session: AsyncSession, home_id: int, month: date, after_revision: int
) -> list[int]:
    query = (
        select(PurchaseSyncChange.purchase_id)
        .where(
            PurchaseSyncChange.home_id == home_id,
            PurchaseSyncChange.month == month,
            PurchaseSyncChange.revision > after_revision,
            PurchaseSyncChange.removed.is_(True),
        )
        .order_by(PurchaseSyncChange.purchase_id)
    )
    return list(await session.scalars(query))


async def mark_purchase_sync_change(
    session: AsyncSession,
    state: PurchaseSyncState,
    month: date,
    purchase_id: int,
    *,
    removed: bool,
) -> None:
    statement = insert(PurchaseSyncChange).values(
        home_id=state.home_id,
        month=month,
        purchase_id=purchase_id,
        revision=state.revision,
        removed=removed,
    )
    await session.execute(
        statement.on_conflict_do_update(
            constraint="pk_purchase_sync_changes",
            set_={"revision": statement.excluded.revision, "removed": statement.excluded.removed},
        )
    )


async def get_purchase(
    session: AsyncSession, home_id: int, purchase_id: int, *, lock: bool = False
) -> tuple[Purchase, str, str | None] | None:
    query = _select_purchases(home_id).where(Purchase.id == purchase_id)
    if lock:
        query = query.with_for_update(of=Purchase)
    return (await session.execute(query)).tuples().one_or_none()


async def lock_submission(
    session: AsyncSession, submission_id: UUID, home_id: int, account_id: int
) -> PurchaseSubmission | None:
    return (
        await session.scalars(
            select(PurchaseSubmission)
            .where(
                PurchaseSubmission.id == submission_id,
                PurchaseSubmission.home_id == home_id,
                PurchaseSubmission.account_id == account_id,
            )
            .with_for_update()
        )
    ).one_or_none()


async def remove_expired_submissions(session: AsyncSession, now: datetime, batch_size: int) -> None:
    expired = (
        select(PurchaseSubmission.id)
        .where(PurchaseSubmission.expires_at <= now)
        .order_by(PurchaseSubmission.expires_at, PurchaseSubmission.id)
        .limit(batch_size)
        .with_for_update(skip_locked=True)
        .cte()
    )
    await session.execute(
        delete(PurchaseSubmission).where(PurchaseSubmission.id.in_(select(expired.c.id)))
    )


async def demo_reference_exists(
    session: AsyncSession, home_id: int, name: str, model: type[Category] | type[FamilyCard]
) -> bool:
    return bool(
        await session.scalar(
            select(select(model.id).where(model.home_id == home_id, model.name == name).exists())
        )
    )
