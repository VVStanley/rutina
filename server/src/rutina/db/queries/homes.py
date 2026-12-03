from typing import Literal
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.auth.models import Home
from rutina.features.homes.models import FamilyCard, FamilyCardSubmission
from rutina.features.purchases.models import Purchase


async def get_home(
    session: AsyncSession, home_id: int, *, lock: Literal["share", "update"] | None = None
) -> Home:
    query = select(Home).where(Home.id == home_id)
    if lock is not None:
        query = query.with_for_update(read=lock == "share")
    return (await session.scalars(query)).one()


async def list_cards(session: AsyncSession, home_id: int) -> list[FamilyCard]:
    query = (
        select(FamilyCard)
        .where(FamilyCard.home_id == home_id)
        .order_by(FamilyCard.name, FamilyCard.id)
    )
    return list((await session.scalars(query)).all())


async def find_card(session: AsyncSession, home_id: int, card_id: int) -> FamilyCard | None:
    query = select(FamilyCard).where(FamilyCard.home_id == home_id, FamilyCard.id == card_id)
    return (await session.scalars(query)).one_or_none()


async def find_card_submission(
    session: AsyncSession, home_id: int, request_id: UUID
) -> FamilyCardSubmission | None:
    return await session.get(FamilyCardSubmission, (home_id, request_id))


async def card_has_purchases(session: AsyncSession, home_id: int, card_id: int) -> bool:
    query = select(Purchase.id).where(Purchase.home_id == home_id, Purchase.recipient_id == card_id)
    return bool(await session.scalar(select(query.exists())))
