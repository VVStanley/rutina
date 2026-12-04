from sqlalchemy import and_, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession

from rutina.features.purchases.models import (
    Category,
    CategorySyncChange,
    Purchase,
    PurchaseSyncState,
)


async def find_category(session: AsyncSession, home_id: int, category_id: int) -> Category | None:
    query = select(Category).where(Category.home_id == home_id, Category.id == category_id)
    return (await session.scalars(query)).one_or_none()


async def list_categories(session: AsyncSession, home_id: int, after: int | None) -> list[Category]:
    query = select(Category).where(Category.home_id == home_id).order_by(Category.name, Category.id)
    if after is not None:
        query = query.join(
            CategorySyncChange,
            and_(
                CategorySyncChange.home_id == Category.home_id,
                CategorySyncChange.category_id == Category.id,
            ),
        ).where(CategorySyncChange.revision > after, CategorySyncChange.removed.is_(False))
    return list((await session.scalars(query)).all())


async def removed_categories(session: AsyncSession, home_id: int, after: int) -> list[int]:
    query = (
        select(CategorySyncChange.category_id)
        .where(
            CategorySyncChange.home_id == home_id,
            CategorySyncChange.revision > after,
            CategorySyncChange.removed.is_(True),
        )
        .order_by(CategorySyncChange.category_id)
    )
    return list((await session.scalars(query)).all())


async def mark_category_change(
    session: AsyncSession, state: PurchaseSyncState, category_id: int, *, removed: bool
) -> None:
    statement = insert(CategorySyncChange).values(
        home_id=state.home_id, category_id=category_id, revision=state.revision, removed=removed
    )
    await session.execute(
        statement.on_conflict_do_update(
            constraint="pk_category_sync_changes",
            set_={"revision": statement.excluded.revision, "removed": statement.excluded.removed},
        )
    )


async def category_has_children(session: AsyncSession, home_id: int, category_id: int) -> bool:
    query = select(Category.id).where(
        Category.home_id == home_id, Category.parent_id == category_id
    )
    return bool(await session.scalar(select(query.exists())))


async def category_has_purchases(session: AsyncSession, home_id: int, category_id: int) -> bool:
    query = select(Purchase.id).where(
        Purchase.home_id == home_id, Purchase.category_id == category_id
    )
    return bool(await session.scalar(select(query.exists())))
