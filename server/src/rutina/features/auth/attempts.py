from collections.abc import Callable
from datetime import datetime, timedelta

from sqlalchemy.ext.asyncio import AsyncSession

from rutina.db.queries.auth import delete_expired_counters, lock_login_counter
from rutina.features.auth.errors import LoginRateLimitedError
from rutina.features.auth.types import AttemptKey

ATTEMPT_WINDOW = timedelta(minutes=15)
EMAIL_ATTEMPT_LIMIT = 5
IP_ATTEMPT_LIMIT = 30
EXPIRED_COUNTER_BATCH_SIZE = 100


async def admit_login_attempt(
    session: AsyncSession, email: str, source_ip: str, clock: Callable[[], datetime]
) -> None:
    async with session.begin():
        now = clock()
        # All callers acquire the email lock first, then the IP lock.
        email_counter = await lock_login_counter(session, AttemptKey.EMAIL, email, now)
        ip_counter = await lock_login_counter(session, AttemptKey.IP, source_ip, now)
        now = clock()
        for counter, limit in (
            (email_counter, EMAIL_ATTEMPT_LIMIT),
            (ip_counter, IP_ATTEMPT_LIMIT),
        ):
            if counter.window_ends_at <= now:
                counter.attempts = 0
                counter.window_ends_at = now + ATTEMPT_WINDOW
            if counter.attempts >= limit:
                raise LoginRateLimitedError
            counter.attempts += 1


async def clean_login_counters(session: AsyncSession, now: datetime) -> None:
    async with session.begin():
        await delete_expired_counters(session, now, EXPIRED_COUNTER_BATCH_SIZE)
