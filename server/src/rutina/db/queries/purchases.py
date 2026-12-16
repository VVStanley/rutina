from collections.abc import Sequence
from datetime import date, datetime
from uuid import UUID

from sqlalchemy import BigInteger, Date, DateTime, Select, and_, cast, delete, func, literal, select
from sqlalchemy.dialects.postgresql import ARRAY, insert
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.sql.selectable import TableValuedAlias

from rutina.features.homes.models import FamilyCard
from rutina.features.purchases.models import (
    Category,
    Purchase,
    PurchasePlanSyncChange,
    PurchaseSubmission,
    PurchaseSyncChange,
    PurchaseSyncState,
)
from rutina.features.purchases.types import PurchaseOption, PurchaseStatus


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
    query = (
        _select_purchases(home_id)
        .where(Purchase.status == PurchaseStatus.PURCHASED)
        .order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    )
    return (await session.execute(query)).tuples().all()


async def purchases_for_task(
    session: AsyncSession, home_id: int, task_id: int | None
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = _select_purchases(home_id).where(Purchase.task_id == task_id).order_by(Purchase.id)
    return (await session.execute(query)).tuples().all()


async def purchases_for_tasks(
    session: AsyncSession, home_id: int, task_ids: list[int]
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = _select_purchases(home_id).where(Purchase.task_id.in_(task_ids)).order_by(Purchase.id)
    return (await session.execute(query)).tuples().all()


async def available_purchases_page(
    session: AsyncSession, home_id: int, after: int, limit: int
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = (
        _select_purchases(home_id)
        .where(Purchase.task_id.is_(None), Purchase.schedule_id.is_(None), Purchase.id > after)
        .order_by(Purchase.id)
        .limit(limit)
    )
    return (await session.execute(query)).tuples().all()


async def purchases_linked_to_task(
    session: AsyncSession, home_id: int, task_id: int
) -> Sequence[Purchase]:
    query = select(Purchase).where(Purchase.home_id == home_id, Purchase.task_id == task_id)
    return (await session.scalars(query)).all()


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


async def purchase_month_snapshots(
    session: AsyncSession, home_id: int, windows: Sequence[tuple[date, date]]
) -> Sequence[tuple[Purchase, str, str | None, date]]:
    periods = (
        func.unnest(
            cast([start for start, _ in windows], ARRAY(Date)),
            cast([end for _, end in windows], ARRAY(Date)),
        )
        .table_valued("month", "end")
        .render_derived()
    )
    query = (
        _select_purchases(home_id)
        .add_columns(periods.c.month)
        .join(
            periods,
            and_(Purchase.purchased_on >= periods.c.month, Purchase.purchased_on < periods.c.end),
        )
        .order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    )
    return (await session.execute(query)).tuples().all()


def _sync_revisions(after_revisions: dict[date, int]) -> TableValuedAlias:
    return (
        func.unnest(
            cast(list(after_revisions), ARRAY(Date)),
            cast(list(after_revisions.values()), ARRAY(BigInteger)),
        )
        .table_valued("month", "revision")
        .render_derived()
    )


async def changed_month_purchases(
    session: AsyncSession, home_id: int, after_revisions: dict[date, int]
) -> Sequence[tuple[Purchase, str, str | None, date]]:
    periods = _sync_revisions(after_revisions)
    query = (
        _select_purchases(home_id)
        .add_columns(PurchaseSyncChange.month)
        .join(
            PurchaseSyncChange,
            and_(
                PurchaseSyncChange.home_id == Purchase.home_id,
                PurchaseSyncChange.purchase_id == Purchase.id,
            ),
        )
        .join(periods, PurchaseSyncChange.month == periods.c.month)
        .where(
            PurchaseSyncChange.revision > periods.c.revision,
            PurchaseSyncChange.removed.is_(False),
        )
        .order_by(Purchase.purchased_on.desc(), Purchase.id.desc())
    )
    return (await session.execute(query)).tuples().all()


async def removed_month_purchase_ids(
    session: AsyncSession, home_id: int, after_revisions: dict[date, int]
) -> Sequence[tuple[date, int]]:
    periods = _sync_revisions(after_revisions)
    query = (
        select(PurchaseSyncChange.month, PurchaseSyncChange.purchase_id)
        .join(periods, PurchaseSyncChange.month == periods.c.month)
        .where(
            PurchaseSyncChange.home_id == home_id,
            PurchaseSyncChange.revision > periods.c.revision,
            PurchaseSyncChange.removed.is_(True),
        )
        .order_by(PurchaseSyncChange.purchase_id)
    )
    return (await session.execute(query)).tuples().all()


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


async def mark_purchase_category_renamed(
    session: AsyncSession, state: PurchaseSyncState, category_id: int
) -> None:
    monthly = select(
        Purchase.home_id,
        cast(func.date_trunc("month", cast(Purchase.purchased_on, DateTime)), Date),
        Purchase.id,
        literal(state.revision),
        literal(False),
    ).where(
        Purchase.home_id == state.home_id,
        Purchase.category_id == category_id,
        Purchase.status == PurchaseStatus.PURCHASED,
    )
    month_insert = insert(PurchaseSyncChange).from_select(
        ["home_id", "month", "purchase_id", "revision", "removed"], monthly
    )
    await session.execute(
        month_insert.on_conflict_do_update(
            constraint="pk_purchase_sync_changes",
            set_={
                "revision": month_insert.excluded.revision,
                "removed": month_insert.excluded.removed,
            },
        )
    )
    planned = select(Purchase.home_id, Purchase.id, literal(state.revision), literal(False)).where(
        Purchase.home_id == state.home_id,
        Purchase.category_id == category_id,
        Purchase.status == PurchaseStatus.PLANNED,
    )
    plan_insert = insert(PurchasePlanSyncChange).from_select(
        ["home_id", "purchase_id", "revision", "removed"], planned
    )
    await session.execute(
        plan_insert.on_conflict_do_update(
            constraint="pk_purchase_plan_sync_changes",
            set_={
                "revision": plan_insert.excluded.revision,
                "removed": plan_insert.excluded.removed,
            },
        )
    )


async def mark_purchase_plan_change(
    session: AsyncSession,
    state: PurchaseSyncState,
    purchase_id: int,
    *,
    removed: bool,
) -> None:
    statement = insert(PurchasePlanSyncChange).values(
        home_id=state.home_id, purchase_id=purchase_id, revision=state.revision, removed=removed
    )
    await session.execute(
        statement.on_conflict_do_update(
            constraint="pk_purchase_plan_sync_changes",
            set_={"revision": statement.excluded.revision, "removed": statement.excluded.removed},
        )
    )


async def planned_purchases(
    session: AsyncSession, home_id: int, after_revision: int | None
) -> Sequence[tuple[Purchase, str, str | None]]:
    query = _select_purchases(home_id).where(
        Purchase.status == PurchaseStatus.PLANNED, Purchase.schedule_id.is_(None)
    )
    if after_revision is not None:
        query = query.join(
            PurchasePlanSyncChange,
            and_(
                PurchasePlanSyncChange.home_id == Purchase.home_id,
                PurchasePlanSyncChange.purchase_id == Purchase.id,
            ),
        ).where(
            PurchasePlanSyncChange.revision > after_revision,
            PurchasePlanSyncChange.removed.is_(False),
        )
    return (await session.execute(query.order_by(Purchase.id))).tuples().all()


async def removed_plan_ids(session: AsyncSession, home_id: int, after_revision: int) -> list[int]:
    query = (
        select(PurchasePlanSyncChange.purchase_id)
        .where(
            PurchasePlanSyncChange.home_id == home_id,
            PurchasePlanSyncChange.revision > after_revision,
            PurchasePlanSyncChange.removed.is_(True),
        )
        .order_by(PurchasePlanSyncChange.purchase_id)
    )
    return list(await session.scalars(query))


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
