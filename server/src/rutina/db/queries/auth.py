from collections.abc import Sequence
from datetime import datetime

from sqlalchemy import delete, func, select, tuple_
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import contains_eager

from rutina.features.auth.models import Account, AuthSession, LoginAttemptCounter
from rutina.features.auth.types import AttemptKey


async def find_account_by_email(session: AsyncSession, email: str) -> Account | None:
    result = await session.scalars(select(Account).where(Account.normalized_email == email))
    return result.one_or_none()


async def lock_account(session: AsyncSession, account_id: int) -> Account | None:
    result = await session.scalars(
        select(Account).where(Account.id == account_id).with_for_update()
    )
    return result.one_or_none()


async def find_session(
    session: AsyncSession, token_hash: bytes, *, lock_access: bool = False
) -> AuthSession | None:
    query = (
        select(AuthSession)
        .join(AuthSession.account)
        .where(AuthSession.token_hash == token_hash)
        .options(contains_eager(AuthSession.account))
    )
    if lock_access:
        query = query.with_for_update(read=True, of=(AuthSession, Account))
    result = await session.scalars(query)
    return result.one_or_none()


async def lock_login_counter(
    session: AsyncSession, key_type: AttemptKey, key_value: str, now: datetime
) -> LoginAttemptCounter:
    locked_counter = (
        select(LoginAttemptCounter)
        .where(LoginAttemptCounter.key_type == key_type, LoginAttemptCounter.key_value == key_value)
        .with_for_update()
    )
    new_counter = (
        insert(LoginAttemptCounter)
        .values(key_type=key_type, key_value=key_value, attempts=0, window_ends_at=now)
        .on_conflict_do_nothing(index_elements=["key_type", "key_value"])
        .returning(LoginAttemptCounter)
    )
    while True:
        counter = (await session.scalars(locked_counter)).one_or_none()
        if counter is not None:
            return counter
        # Another transaction can create the missing row while this one is inserting it.
        counter = (await session.scalars(new_counter)).one_or_none()
        if counter is not None:
            return counter


async def delete_expired_counters(session: AsyncSession, now: datetime, batch_size: int) -> None:
    expired = (
        select(LoginAttemptCounter.key_type, LoginAttemptCounter.key_value)
        .where(LoginAttemptCounter.window_ends_at <= now)
        .order_by(
            LoginAttemptCounter.window_ends_at,
            LoginAttemptCounter.key_type,
            LoginAttemptCounter.key_value,
        )
        .limit(batch_size)
        .with_for_update(skip_locked=True)
        .cte()
    )
    await session.execute(
        delete(LoginAttemptCounter).where(
            tuple_(LoginAttemptCounter.key_type, LoginAttemptCounter.key_value).in_(
                select(expired.c.key_type, expired.c.key_value)
            )
        )
    )


async def list_accounts_by_email(session: AsyncSession, emails: Sequence[str]) -> Sequence[Account]:
    return (
        await session.scalars(select(Account).where(Account.normalized_email.in_(emails)))
    ).all()


async def lock_demo_seed(session: AsyncSession, lock_id: int) -> None:
    await session.execute(select(func.pg_advisory_xact_lock(lock_id)))
