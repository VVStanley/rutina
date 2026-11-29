from collections.abc import AsyncIterator, Callable
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from secrets import token_urlsafe

from anyio import CapacityLimiter, to_thread
from sqlalchemy.exc import InterfaceError, OperationalError
from sqlalchemy.exc import TimeoutError as PoolTimeoutError
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.auth import find_account_by_email, find_session, lock_account
from rutina.db.session import DatabaseUnavailableError
from rutina.features.auth.attempts import admit_login_attempt, clean_login_counters
from rutina.features.auth.credentials import hash_password, normalize_email, verify_password
from rutina.features.auth.errors import (
    HomeForbiddenError,
    InactiveAccountError,
    InvalidCredentialsError,
    InvalidSessionError,
)
from rutina.features.auth.models import AuthSession
from rutina.features.auth.types import IssuedSession, SessionContext

SESSION_LIFETIME = timedelta(days=90)
TOKEN_RANDOM_BYTES = 32
PARALLEL_PASSWORD_VERIFICATIONS = 4


def utc_now() -> datetime:
    return datetime.now(UTC)


def digest_token(token: str) -> bytes:
    return sha256(token.encode()).digest()


async def require_session(
    session: AsyncSession, token: str | None, now: datetime, *, home_id: int | None = None
) -> SessionContext:
    if not token:
        raise InvalidSessionError
    stored_session = await find_session(session, digest_token(token))
    if stored_session is None or stored_session.expires_at <= now:
        raise InvalidSessionError

    account = stored_session.account
    if not account.is_active:
        raise InactiveAccountError
    if home_id is not None and account.home_id != home_id:
        raise HomeForbiddenError
    return SessionContext(account.id, account.home_id, account.role, stored_session.expires_at)


class AuthService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock
        self._password_limiter = CapacityLimiter(PARALLEL_PASSWORD_VERIFICATIONS)
        self._dummy_hash = hash_password(token_urlsafe(TOKEN_RANDOM_BYTES))

    @asynccontextmanager
    async def _connect(self) -> AsyncIterator[AsyncSession]:
        try:
            async with self._sessions() as session:
                yield session
        except (InterfaceError, OperationalError, PoolTimeoutError) as error:
            raise DatabaseUnavailableError from error

    async def login(self, email: str, password: str, source_ip: str) -> IssuedSession:
        normalized_email = normalize_email(email)
        async with self._connect() as session:
            await clean_login_counters(session, self._clock())
            await admit_login_attempt(session, normalized_email, source_ip, self._clock)
            async with session.begin():
                account = await find_account_by_email(session, normalized_email)
                account_id = account.id if account is not None else None
                password_hash = account.password_hash if account is not None else self._dummy_hash

            password_matches = await to_thread.run_sync(
                verify_password, password_hash, password, limiter=self._password_limiter
            )
            if not password_matches or account_id is None:
                raise InvalidCredentialsError

            async with session.begin():
                account = await lock_account(session, account_id)
                if account is None or account.password_hash != password_hash:
                    raise InvalidCredentialsError
                if not account.is_active:
                    raise InactiveAccountError

                token = token_urlsafe(TOKEN_RANDOM_BYTES)
                session.add(
                    AuthSession(
                        token_hash=digest_token(token),
                        account_id=account_id,
                        expires_at=self._clock() + SESSION_LIFETIME,
                    )
                )
            return IssuedSession(account_id, token)

    async def session_context(self, token: str | None) -> SessionContext:
        async with self._connect() as session:
            return await require_session(session, token, self._clock())
