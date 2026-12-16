from collections.abc import Sequence
from datetime import date

from sqlalchemy import Select, and_, or_, select
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.finance.models import Refund
from rutina.features.homes.models import FamilyCard
from rutina.features.payments.models import PaymentSchedule
from rutina.features.purchases.models import Category, Purchase

type ScheduleRow = tuple[PaymentSchedule, str, str | None]
type PaymentRow = tuple[Purchase, str, str | None, int | None]


def schedule_query(home_id: int) -> Select[tuple[PaymentSchedule, str, str]]:
    return (
        select(PaymentSchedule, Category.name, FamilyCard.name)
        .join(
            Category,
            and_(
                Category.home_id == PaymentSchedule.home_id,
                Category.id == PaymentSchedule.category_id,
            ),
        )
        .outerjoin(
            FamilyCard,
            and_(
                FamilyCard.home_id == PaymentSchedule.home_id,
                FamilyCard.id == PaymentSchedule.recipient_id,
            ),
        )
        .where(PaymentSchedule.home_id == home_id)
    )


def payment_query(home_id: int) -> Select[tuple[Purchase, str, str, int]]:
    return (
        select(Purchase, Category.name, FamilyCard.name, Refund.id)
        .join(
            Category,
            and_(Category.home_id == Purchase.home_id, Category.id == Purchase.category_id),
        )
        .outerjoin(
            FamilyCard,
            and_(FamilyCard.home_id == Purchase.home_id, FamilyCard.id == Purchase.recipient_id),
        )
        .outerjoin(
            Refund, and_(Refund.home_id == Purchase.home_id, Refund.purchase_id == Purchase.id)
        )
        .where(Purchase.home_id == home_id, Purchase.schedule_id.is_not(None))
    )


async def schedules(session: AsyncSession, home_id: int) -> Sequence[ScheduleRow]:
    rows = await session.execute(schedule_query(home_id).order_by(PaymentSchedule.id))
    return rows.tuples().all()


async def schedule(session: AsyncSession, home_id: int, schedule_id: int) -> ScheduleRow | None:
    rows = await session.execute(schedule_query(home_id).where(PaymentSchedule.id == schedule_id))
    return rows.tuples().one_or_none()


async def period_payments(
    session: AsyncSession, home_id: int, first: date, last: date
) -> Sequence[PaymentRow]:
    query = payment_query(home_id).where(
        or_(
            Purchase.schedule_month.between(first, last),
            Purchase.due_on.between(first, last),
            Purchase.purchased_on.between(first, last),
        )
    )
    return (await session.execute(query)).tuples().all()


async def payment(
    session: AsyncSession, home_id: int, schedule_id: int, month: date
) -> PaymentRow | None:
    query = payment_query(home_id).where(
        Purchase.schedule_id == schedule_id, Purchase.schedule_month == month
    )
    return (await session.execute(query)).tuples().one_or_none()


async def category_has_schedules(session: AsyncSession, home_id: int, category_id: int) -> bool:
    return (
        await session.scalar(
            select(PaymentSchedule.id)
            .where(PaymentSchedule.home_id == home_id, PaymentSchedule.category_id == category_id)
            .limit(1)
        )
        is not None
    )


async def recipient_has_schedules(session: AsyncSession, home_id: int, recipient_id: int) -> bool:
    return (
        await session.scalar(
            select(PaymentSchedule.id)
            .where(PaymentSchedule.home_id == home_id, PaymentSchedule.recipient_id == recipient_id)
            .limit(1)
        )
        is not None
    )
