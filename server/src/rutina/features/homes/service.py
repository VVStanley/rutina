from collections.abc import Callable
from dataclasses import dataclass
from datetime import date, datetime
from uuid import UUID
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from psycopg.errors import UniqueViolation
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine, async_sessionmaker

from rutina.db.queries.homes import (
    card_has_purchases,
    find_card,
    find_card_submission,
    get_home,
    list_cards,
)
from rutina.db.queries.payments import recipient_has_schedules
from rutina.db.queries.tasks import card_has_tasks
from rutina.db.session import connect
from rutina.features.auth.credentials import (
    MAX_LOGIN_EMAIL_LENGTH,
    MAX_PASSWORD_LENGTH,
    hash_password,
    normalize_email,
)
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.models import Account, Home
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole
from rutina.features.homes.errors import (
    FamilyCardInUseError,
    FamilyCardNotFoundError,
    FamilyCardSubmissionConflictError,
    HomeCreationError,
    HomeTimeZoneMissingError,
)
from rutina.features.homes.models import FamilyCard, FamilyCardSubmission
from rutina.features.homes.types import FamilyCardKind


@dataclass(frozen=True, slots=True)
class HomeState:
    time_zone: str | None
    opening_balance_kopecks: int | None
    accounting_starts_on: date | None
    can_manage: bool


@dataclass(frozen=True, slots=True)
class FamilyMember:
    id: int
    name: str
    kind: FamilyCardKind | None
    has_account: bool


def family_member(card: FamilyCard) -> FamilyMember:
    return FamilyMember(card.id, card.name, card.kind, card.account_id is not None)


def home_state(home: Home, role: AccountRole) -> HomeState:
    return HomeState(
        home.time_zone,
        home.opening_balance_kopecks,
        home.accounting_starts_on,
        role == AccountRole.ADMINISTRATOR,
    )


class HomeService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def state(self, token: str | None) -> HomeState:
        async with connect(self._sessions) as session:
            current = await require_session(session, token, self._clock(), lock_access=True)
            return home_state(await get_home(session, current.home_id), current.role)

    async def setup(self, token: str | None, opening_balance_kopecks: int) -> HomeState:
        async with connect(self._sessions) as session, session.begin():
            current = await require_session(session, token, self._clock(), lock_access=True)
            if current.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError

            home = await get_home(session, current.home_id, lock="update")
            if home.time_zone is None:
                raise HomeTimeZoneMissingError
            if home.accounting_starts_on is None:
                home.opening_balance_kopecks = opening_balance_kopecks
                home.accounting_starts_on = (
                    self._clock().astimezone(ZoneInfo(home.time_zone)).date()
                )
            return home_state(home, current.role)

    async def cards(self, token: str | None) -> list[FamilyMember]:
        async with connect(self._sessions) as session:
            current = await require_session(session, token, self._clock(), lock_access=True)
            home = await get_home(session, current.home_id, lock="share")
            if home.accounting_starts_on is None and current.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError
            return [family_member(card) for card in await list_cards(session, home.id)]

    async def add_card(
        self, token: str | None, request_id: UUID, name: str, kind: FamilyCardKind
    ) -> FamilyMember:
        async with connect(self._sessions) as session, session.begin():
            current = await require_session(session, token, self._clock(), lock_access=True)
            if current.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError
            home = await get_home(session, current.home_id, lock="update")
            receipt = await find_card_submission(session, home.id, request_id)
            if receipt is not None:
                saved = await find_card(session, home.id, receipt.card_id)
                if saved is None or saved.name != name or saved.kind != kind:
                    raise FamilyCardSubmissionConflictError
                return family_member(saved)

            card = FamilyCard(home_id=home.id, name=name, kind=kind)
            session.add(card)
            await session.flush()
            session.add(
                FamilyCardSubmission(home_id=home.id, request_id=request_id, card_id=card.id)
            )
            return family_member(card)

    async def remove_card(self, token: str | None, card_id: int) -> None:
        async with connect(self._sessions) as session, session.begin():
            current = await require_session(session, token, self._clock(), lock_access=True)
            if current.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError
            home = await get_home(session, current.home_id, lock="update")
            card = await find_card(session, home.id, card_id)
            if card is None:
                raise FamilyCardNotFoundError
            if (
                card.account_id is not None
                or await card_has_purchases(session, home.id, card_id)
                or await card_has_tasks(session, home.id, card_id)
                or await recipient_has_schedules(session, home.id, card_id)
            ):
                raise FamilyCardInUseError
            await session.delete(card)

    async def create_home(self, time_zone: str, email: str, name: str, password: str) -> int:
        try:
            ZoneInfo(time_zone)
        except (ValueError, ZoneInfoNotFoundError) as error:
            raise HomeCreationError("Укажите часовой пояс IANA.") from error

        normalized_email = normalize_email(email)
        local, separator, domain = normalized_email.partition("@")
        if (
            not separator
            or not local
            or not domain
            or "@" in domain
            or len(normalized_email) > MAX_LOGIN_EMAIL_LENGTH
            or any(character.isspace() for character in normalized_email)
            or "\x00" in normalized_email
        ):
            raise HomeCreationError("Укажите корректную почту администратора.")
        if not name.strip() or "\x00" in name:
            raise HomeCreationError("Введите имя администратора.")
        if not 1 <= len(password) <= MAX_PASSWORD_LENGTH:
            raise HomeCreationError("Недопустимая длина пароля.")

        password_hash = hash_password(password)
        try:
            async with connect(self._sessions) as session, session.begin():
                home = Home(time_zone=time_zone)
                session.add(home)
                await session.flush()
                account = Account(
                    home_id=home.id,
                    normalized_email=normalized_email,
                    password_hash=password_hash,
                    role=AccountRole.ADMINISTRATOR,
                    is_active=True,
                )
                session.add(account)
                await session.flush()
                session.add(
                    FamilyCard(
                        home_id=home.id,
                        name=name.strip(),
                        kind=FamilyCardKind.PERSON,
                        account_id=account.id,
                    )
                )
                return home.id
        except IntegrityError as error:
            if (
                isinstance(error.orig, UniqueViolation)
                and error.orig.diag.constraint_name == "uq_accounts_normalized_email"
            ):
                raise HomeCreationError("Эта почта уже зарегистрирована.") from error
            raise
