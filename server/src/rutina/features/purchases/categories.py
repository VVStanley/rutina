from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from hashlib import sha256
from uuid import UUID

from psycopg.errors import ForeignKeyViolation
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.categories import (
    category_has_children,
    category_has_purchases,
    find_category,
    list_categories,
    mark_category_change,
    removed_categories,
)
from rutina.db.queries.finance import category_has_income
from rutina.db.queries.homes import get_home
from rutina.db.queries.purchases import (
    lock_purchase_sync_state,
    lock_submission,
    mark_purchase_category_renamed,
)
from rutina.db.session import connect
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.purchases.errors import (
    CategoryHasChildrenError,
    CategoryInUseError,
    CategoryNotFoundError,
    CategoryParentInvalidError,
    CategoryVersionConflictError,
    HomeNotConfiguredError,
    ResultUnavailableError,
)
from rutina.features.purchases.models import Category


@dataclass(frozen=True, slots=True)
class CategoryCursor:
    home_id: int
    generation: UUID
    revision: int


@dataclass(frozen=True, slots=True)
class CategoryEntry:
    id: int
    parent_id: int | None
    name: str
    version: int


@dataclass(frozen=True, slots=True)
class CategorySync:
    cursor: CategoryCursor
    full: bool
    categories: list[CategoryEntry]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class CreateCategory:
    name: str
    parent_id: int | None
    generation: UUID | None = None


@dataclass(frozen=True, slots=True)
class ChangeCategory:
    id: int
    version: int
    generation: UUID
    name: str | None  # None means deletion.


def fingerprint(command: CreateCategory | ChangeCategory) -> bytes:
    if isinstance(command, CreateCategory):
        data = f"category:create:{command.parent_id}:{command.name}"
        if command.generation is not None:
            data = f"category:create:at:{command.generation}:{command.parent_id}:{command.name}"
    elif command.name is None:
        data = f"category:delete:{command.id}:{command.version}:{command.generation}"
    else:
        data = f"category:rename:{command.id}:{command.version}:{command.generation}:{command.name}"
    return sha256(data.encode()).digest()


class CategoryService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def _access(
        self, session: AsyncSession, token: str | None, *, write: bool = False
    ) -> SessionContext:
        account = await require_session(session, token, self._clock(), lock_access=True)
        # Purchase writers share this lock. Category writers serialize with them before taking
        # the sync lock, so reference checks and rename events see the same set of purchases.
        home = await get_home(session, account.home_id, lock="update" if write else "share")
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return account

    async def sync(self, token: str | None, cursor: CategoryCursor | None) -> CategorySync:
        async with connect(self._sessions) as session, session.begin():
            account = await self._access(session, token)
            state = await lock_purchase_sync_state(session, account.home_id)
            after = (
                cursor.revision
                if cursor is not None
                and cursor.home_id == account.home_id
                and cursor.generation == state.generation
                and cursor.revision <= state.revision
                else None
            )
            rows = await list_categories(session, account.home_id, after)
            return CategorySync(
                CategoryCursor(account.home_id, state.generation, state.revision),
                after is None,
                [CategoryEntry(row.id, row.parent_id, row.name, row.version) for row in rows],
                await removed_categories(session, account.home_id, after)
                if after is not None
                else [],
            )

    async def apply(
        self, token: str | None, submission_id: UUID, command: CreateCategory | ChangeCategory
    ) -> int:
        try:
            async with connect(self._sessions) as session, session.begin():
                return await self._apply(session, token, submission_id, command)
        except IntegrityError as error:
            if isinstance(error.orig, ForeignKeyViolation):
                constraint = error.orig.diag.constraint_name
                if constraint == "fk_purchases_home_category":
                    raise CategoryInUseError from error
                if constraint == "fk_categories_home_parent":
                    if isinstance(command, CreateCategory):
                        raise CategoryParentInvalidError from error
                    raise CategoryHasChildrenError from error
            raise

    async def _apply(
        self,
        session: AsyncSession,
        token: str | None,
        submission_id: UUID,
        command: CreateCategory | ChangeCategory,
    ) -> int:
        account = await self._access(session, token, write=True)
        home_id = account.home_id
        deleting = isinstance(command, ChangeCategory) and command.name is None
        if deleting and account.role != AccountRole.ADMINISTRATOR:
            raise HomeForbiddenError

        submission = await lock_submission(session, submission_id, home_id, account.account_id)
        if (
            submission is None
            or submission.expires_at <= self._clock()
            or submission.purchase_id is not None
        ):
            raise ResultUnavailableError
        digest = fingerprint(command)
        if submission.mutation_target_id is not None:
            if submission.fingerprint != digest:
                raise ResultUnavailableError
            return submission.mutation_target_id

        state = await lock_purchase_sync_state(session, home_id, write=True)
        state.revision += 1
        if isinstance(command, CreateCategory):
            if command.parent_id is not None:
                if command.generation != state.generation:
                    raise CategoryParentInvalidError
                parent = await find_category(session, home_id, command.parent_id)
                if parent is None or parent.parent_id is not None:
                    raise CategoryParentInvalidError
            category = Category(home_id=home_id, name=command.name, parent_id=command.parent_id)
            session.add(category)
            await session.flush()
        else:
            found = await find_category(session, home_id, command.id)
            if found is None:
                raise CategoryNotFoundError
            category = found
            if command.generation != state.generation or command.version != category.version:
                raise CategoryVersionConflictError
            if command.name is None:
                if await category_has_children(session, home_id, category.id):
                    raise CategoryHasChildrenError
                if await category_has_purchases(
                    session, home_id, category.id
                ) or await category_has_income(session, home_id, category.id):
                    raise CategoryInUseError
                await session.delete(category)
            else:
                category.name = command.name
                category.version += 1
                await mark_purchase_category_renamed(session, state, category.id)

        await mark_category_change(session, state, category.id, removed=deleting)
        submission.mutation_target_id = category.id
        submission.fingerprint = digest
        return category.id
