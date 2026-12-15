from collections.abc import Sequence

from sqlalchemy import and_, select
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.homes.models import FamilyCard
from rutina.features.notes.models import Note, NoteDeletion


async def find_note(session: AsyncSession, home_id: int, note_id: int) -> Note | None:
    return (
        await session.scalars(select(Note).where(Note.home_id == home_id, Note.id == note_id))
    ).one_or_none()


async def note_rows(
    session: AsyncSession, home_id: int, *, after: int | None = None, note_id: int | None = None
) -> Sequence[tuple[Note, str | None]]:
    query = (
        select(Note, FamilyCard.name)
        .outerjoin(
            FamilyCard,
            and_(FamilyCard.home_id == Note.home_id, FamilyCard.account_id == Note.author_id),
        )
        .where(Note.home_id == home_id)
        .order_by(Note.id)
    )
    if after is not None:
        query = query.where(Note.revision > after)
    if note_id is not None:
        query = query.where(Note.id == note_id)
    return (await session.execute(query)).tuples().all()


async def note_deletions(session: AsyncSession, home_id: int, after: int) -> list[int]:
    query = select(NoteDeletion.note_id).where(
        NoteDeletion.home_id == home_id, NoteDeletion.revision > after
    )
    return list(await session.scalars(query))
