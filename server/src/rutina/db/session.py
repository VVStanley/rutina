from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from sqlalchemy import URL
from sqlalchemy.exc import InterfaceError, OperationalError
from sqlalchemy.exc import TimeoutError as PoolTimeoutError
from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)

from rutina.config import Settings
from rutina.errors import AppError, ErrorCode

DATABASE_TIMEOUT_SECONDS = 3


class DatabaseUnavailableError(AppError):
    code = ErrorCode.DATABASE_UNAVAILABLE


@asynccontextmanager
async def connect(sessions: async_sessionmaker[AsyncSession]) -> AsyncIterator[AsyncSession]:
    try:
        async with sessions() as session:
            yield session
    except (InterfaceError, OperationalError, PoolTimeoutError) as error:
        raise DatabaseUnavailableError from error


def build_engine(settings: Settings) -> AsyncEngine:
    url = URL.create(
        drivername="postgresql+psycopg",
        username=settings.database_user,
        password=settings.database_password.get_secret_value(),
        host=settings.database_host,
        port=settings.database_port,
        database=settings.database_name,
    )
    return create_async_engine(
        url,
        connect_args={"connect_timeout": DATABASE_TIMEOUT_SECONDS},
        pool_timeout=DATABASE_TIMEOUT_SECONDS,
        pool_pre_ping=True,
        hide_parameters=True,
    )
