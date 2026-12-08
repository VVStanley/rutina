from datetime import date, timedelta

from sqlalchemy import func, or_, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.finance.models import Income, IncomeSyncChange, Refund
from rutina.features.purchases.models import Purchase, PurchaseSyncState
from rutina.features.purchases.types import PurchaseStatus


async def income_by_id(session: AsyncSession, home_id: int, income_id: int) -> Income | None:
    return (
        await session.scalars(
            select(Income).where(Income.home_id == home_id, Income.id == income_id)
        )
    ).one_or_none()


async def category_has_income(session: AsyncSession, home_id: int, category_id: int) -> bool:
    query = select(Income.id).where(Income.home_id == home_id, Income.category_id == category_id)
    return bool(await session.scalar(select(query.exists())))


async def finance_totals(
    session: AsyncSession, home_id: int, starts_on: date, today: date
) -> tuple[int, int, int]:
    received = select(func.coalesce(func.sum(Income.amount_kopecks), 0)).where(
        Income.home_id == home_id, Income.received_on.between(starts_on, today)
    )
    spent = select(func.coalesce(func.sum(Purchase.amount_kopecks), 0)).where(
        Purchase.home_id == home_id,
        Purchase.status == PurchaseStatus.PURCHASED,
        Purchase.purchased_on.between(starts_on, today),
    )
    refunded = select(func.coalesce(func.sum(Refund.amount_kopecks), 0)).where(
        Refund.home_id == home_id, Refund.received_on.between(starts_on, today)
    )
    totals = (
        await session.execute(
            select(received.scalar_subquery(), spent.scalar_subquery(), refunded.scalar_subquery())
        )
    ).one()
    return int(totals[0]), int(totals[1]), int(totals[2])


async def income_snapshots(session: AsyncSession, home_id: int, months: list[date]) -> list[Income]:
    query = select(Income).where(
        Income.home_id == home_id,
        or_(
            *(
                (Income.received_on >= month)
                & (Income.received_on < (month + timedelta(days=31)).replace(day=1))
                for month in months
            )
        ),
    )
    return list((await session.scalars(query)).all())


async def income_changes(
    session: AsyncSession, home_id: int, revisions: dict[date, int]
) -> list[tuple[IncomeSyncChange, Income | None]]:
    changes = (
        select(IncomeSyncChange, Income)
        .outerjoin(
            Income,
            (Income.home_id == IncomeSyncChange.home_id)
            & (Income.id == IncomeSyncChange.income_id)
            & ~IncomeSyncChange.removed,
        )
        .where(
            IncomeSyncChange.home_id == home_id,
            or_(
                *(
                    (IncomeSyncChange.month == month) & (IncomeSyncChange.revision > revision)
                    for month, revision in revisions.items()
                )
            ),
        )
    )
    return list((await session.execute(changes)).tuples().all())


async def mark_income_change(
    session: AsyncSession, state: PurchaseSyncState, income_id: int, month: date, *, removed: bool
) -> None:
    statement = insert(IncomeSyncChange).values(
        home_id=state.home_id,
        month=month,
        income_id=income_id,
        revision=state.revision,
        removed=removed,
    )
    await session.execute(
        statement.on_conflict_do_update(
            index_elements=[
                IncomeSyncChange.home_id,
                IncomeSyncChange.month,
                IncomeSyncChange.income_id,
            ],
            set_={"revision": statement.excluded.revision, "removed": statement.excluded.removed},
        )
    )
