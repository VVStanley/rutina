import logging
from asyncio import gather, run
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import async_sessionmaker

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.features.auth import service
from rutina.features.auth.attempts import admit_login_attempt, clean_login_counters
from rutina.features.auth.demo_data import (
    DEMO_ADMIN,
    DEMO_MEMBER,
    DEMO_OTHER_ADMIN,
    DEMO_SEED_LOCK_ID,
    seed_demo_accounts,
)
from rutina.features.auth.errors import HomeForbiddenError, LoginRateLimitedError
from rutina.features.auth.models import Account, AuthSession, LoginAttemptCounter
from rutina.features.auth.types import AttemptKey
from rutina.features.homes.models import FamilyCard
from rutina.features.homes.types import FamilyCardKind
from rutina.features.purchases.demo_data import seed_demo_purchases
from rutina.main import create_app

pytestmark = pytest.mark.integration
START = datetime(2026, 11, 28, 9, tzinfo=UTC)


@dataclass
class Clock:
    now: datetime = START

    def __call__(self) -> datetime:
        return self.now


def test_first_migration_and_demo_data(database: Settings) -> None:
    async def check() -> None:
        engine = build_engine(database)
        try:
            assert await seed_demo_accounts(engine)
            assert await seed_demo_accounts(engine)
            for _ in range(2):
                await seed_demo_purchases(
                    engine, DEMO_SEED_LOCK_ID, (DEMO_ADMIN.email, DEMO_OTHER_ADMIN.email)
                )
            async with async_sessionmaker(engine).begin() as session:
                expected_emails = {
                    DEMO_ADMIN.email,
                    DEMO_MEMBER.email,
                    DEMO_OTHER_ADMIN.email,
                }
                accounts = (
                    await session.scalars(
                        select(Account).where(Account.normalized_email.in_(expected_emails))
                    )
                ).all()
                assert {account.normalized_email for account in accounts} == expected_emails
                homes = {account.home_id for account in accounts}
                assert len(homes) == 2
                for home in homes:
                    assert (
                        sum(
                            account.home_id == home and account.role == DEMO_ADMIN.role
                            for account in accounts
                        )
                        == 1
                    )

                linked = (
                    await session.scalars(
                        select(FamilyCard).where(
                            FamilyCard.account_id.in_([account.id for account in accounts])
                        )
                    )
                ).all()
                demos = {demo.email: demo for demo in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)}
                assert {
                    (card.account_id, card.home_id, card.name, card.kind) for card in linked
                } == {
                    (
                        account.id,
                        account.home_id,
                        demos[account.normalized_email].card_name,
                        FamilyCardKind.PERSON,
                    )
                    for account in accounts
                }

                account = accounts[0]
                token_hash = bytes(32)
                session.add(
                    AuthSession(token_hash=token_hash, account_id=account.id, expires_at=START)
                )
                await session.flush()
                insert_account = text(
                    "INSERT INTO accounts "
                    "(home_id, normalized_email, password_hash, role, is_active) "
                    "VALUES (:home, :email, 'unused fixture', :role, true)"
                )
                cases = (
                    (-1, "foreign@example.test", "member", "23503"),
                    (account.home_id, account.normalized_email, "member", "23505"),
                    (account.home_id, "role@example.test", "bad role", "23514"),
                    (account.home_id, "duplicate-admin@example.test", "administrator", "23505"),
                )
                for home, email, role, sqlstate in cases:
                    with pytest.raises(IntegrityError) as error:
                        async with session.begin_nested():
                            await session.execute(
                                insert_account, {"home": home, "email": email, "role": role}
                            )
                    assert getattr(error.value.orig, "sqlstate", None) == sqlstate

                for account_id, digest, sqlstate in (
                    (-1, bytes(31), "23503"),
                    (account.id, token_hash, "23505"),
                ):
                    with pytest.raises(IntegrityError) as error:
                        async with session.begin_nested():
                            await session.execute(
                                text(
                                    "INSERT INTO sessions (token_hash, account_id, expires_at) "
                                    "VALUES (:hash, :account, :expires)"
                                ),
                                {"hash": digest, "account": account_id, "expires": START},
                            )
                    assert getattr(error.value.orig, "sqlstate", None) == sqlstate
        finally:
            await engine.dispose()

    run(check())


def test_login_session_access_and_secret_handling(
    database: Settings, caplog: pytest.LogCaptureFixture, monkeypatch: pytest.MonkeyPatch
) -> None:
    clock = Clock()

    async def seed() -> None:
        engine = build_engine(database)
        try:
            assert await seed_demo_accounts(engine)
        finally:
            await engine.dispose()

    async def check_access(token: str, own_home: int, other_home: int, account_id: int) -> None:
        engine = build_engine(database)
        try:
            async with async_sessionmaker(engine).begin() as session:
                context = await service.require_session(session, token, clock(), home_id=own_home)
                assert context.account_id == account_id
                assert context.expires_at == START + timedelta(days=91)
                with pytest.raises(HomeForbiddenError):
                    await service.require_session(session, token, clock(), home_id=other_home)
                await session.execute(
                    update(Account).where(Account.id == account_id).values(is_active=False)
                )
        finally:
            await engine.dispose()

    run(seed())
    app = create_app(database, clock=clock)
    with TestClient(app, client=("192.0.2.1", 12345)) as client, caplog.at_level(logging.INFO):
        wrong = client.post("/auth/login", json={"email": DEMO_ADMIN.email, "password": "wrong"})
        missing = client.post(
            "/auth/login", json={"email": "missing@example.test", "password": "wrong"}
        )
        assert wrong.status_code == missing.status_code == 401
        assert wrong.json() == missing.json() == {"code": "auth_invalid_credentials"}
        assert client.get("/auth/session").json() == {"code": "auth_invalid_session"}
        assert (
            client.get(
                "/auth/session", headers={"Authorization": "Bearer unknown-token"}
            ).status_code
            == 401
        )

        bad_body = client.post("/auth/login", json={"email": [], "password": DEMO_MEMBER.password})
        assert bad_body.status_code == 422
        assert bad_body.json() == {"code": "invalid_request"}

        first = client.post(
            "/auth/login",
            json={"email": " member.one@EXAMPLE.TEST ", "password": DEMO_MEMBER.password},
        )
        assert first.status_code == 200
        token: str = first.json()["token"]
        first_headers = {"Authorization": f"Bearer {token}"}
        own = client.get("/auth/session", headers=first_headers)
        assert own.status_code == 200
        assert own.json()["role"] == "member"

        other = client.post(
            "/auth/login",
            json={"email": DEMO_OTHER_ADMIN.email, "password": DEMO_OTHER_ADMIN.password},
        )
        assert other.status_code == 200
        other_session = client.get(
            "/auth/session", headers={"Authorization": f"Bearer {other.json()['token']}"}
        )
        assert other_session.status_code == 200

        clock.now += timedelta(days=1)
        second = client.post(
            "/auth/login", json={"email": DEMO_MEMBER.email, "password": DEMO_MEMBER.password}
        )
        assert second.status_code == 200
        second_token: str = second.json()["token"]
        assert second_token != token
        assert second.json()["account_id"] == first.json()["account_id"]
        assert client.get("/auth/session", headers=first_headers).json() == own.json()

        clock.now = START + timedelta(days=90, microseconds=-1)
        assert client.get("/auth/session", headers=first_headers).status_code == 200
        clock.now = START + timedelta(days=90)
        assert client.get("/auth/session", headers=first_headers).status_code == 401

        second_headers = {"Authorization": f"Bearer {second_token}"}
        assert client.get("/auth/session", headers=second_headers).status_code == 200
        run(
            check_access(
                second_token,
                own.json()["home_id"],
                other_session.json()["home_id"],
                own.json()["account_id"],
            )
        )
        disabled = client.get("/auth/session", headers=second_headers)
        assert disabled.status_code == 403
        assert disabled.json() == {"code": "auth_inactive_account"}

        for _ in range(5):
            wrong = client.post(
                "/auth/login", json={"email": "blocked@example.test", "password": "wrong"}
            )
            assert wrong.status_code == 401
        limited = client.post(
            "/auth/login", json={"email": "blocked@EXAMPLE.TEST", "password": "wrong"}
        )
        assert limited.status_code == 429
        assert limited.json() == {"code": "auth_rate_limited"}

        def fail_verification(_password_hash: str, password: str) -> bool:
            raise RuntimeError(f"failed with {password} and {token}")

        monkeypatch.setattr(service, "verify_password", fail_verification)
        failed = client.post(
            "/auth/login", json={"email": DEMO_ADMIN.email, "password": DEMO_ADMIN.password}
        )
        assert failed.status_code == 500
        assert failed.json() == {"code": "internal_error"}
        assert sum(failed.headers["x-request-id"] in line for line in caplog.messages) == 1

    for secret in (
        DEMO_MEMBER.password,
        DEMO_OTHER_ADMIN.password,
        DEMO_ADMIN.password,
        token,
        second_token,
    ):
        assert secret not in caplog.text
        assert secret not in bad_body.text
        assert secret not in failed.text


def test_attempt_limits_use_independent_transactions(database: Settings) -> None:
    async def check() -> None:
        engine = build_engine(database)
        sessions = async_sessionmaker(engine)
        clock = Clock()
        shared_email = "concurrent-email@example.test"
        shared_ip = "198.51.100.1"

        async def attempt(email: str, ip: str) -> bool:
            async with sessions() as session:
                try:
                    await admit_login_attempt(session, email, ip, clock)
                except LoginRateLimitedError:
                    return False
                return True

        async def counters() -> dict[tuple[AttemptKey, str], int]:
            async with sessions() as session:
                rows = (await session.scalars(select(LoginAttemptCounter))).all()
                return {(row.key_type, row.key_value): row.attempts for row in rows}

        try:
            ips = [f"192.0.2.{index}" for index in range(11, 21)]
            emails = [f"concurrent-ip-{index}@example.test" for index in range(34)]
            results = await gather(*(attempt(shared_email, ip) for ip in ips))
            assert sum(results) == 5
            results = await gather(*(attempt(email, shared_ip) for email in emails))
            assert sum(results) == 30

            counts = await counters()
            assert counts[AttemptKey.EMAIL, shared_email] == 5
            assert counts[AttemptKey.IP, shared_ip] == 30
            assert sum((AttemptKey.IP, ip) in counts for ip in ips) == 5
            assert sum((AttemptKey.EMAIL, email) in counts for email in emails) == 30

            clock.now = START + timedelta(minutes=14)
            assert not await attempt(shared_email, "192.0.2.100")
            assert not await attempt("limited-ip@example.test", shared_ip)
            assert await attempt("unexpired@example.test", "203.0.113.2")

            clock.now = START + timedelta(minutes=15)
            assert await attempt(shared_email, "192.0.2.100")
            assert await attempt("limited-ip@example.test", shared_ip)

            async with sessions() as session:
                await clean_login_counters(session, clock())
            counts = await counters()
            assert counts[AttemptKey.EMAIL, shared_email] == 1
            assert counts[AttemptKey.IP, shared_ip] == 1
            assert counts[AttemptKey.EMAIL, "unexpired@example.test"] == 1
            assert all((AttemptKey.IP, ip) not in counts for ip in ips)
            assert all((AttemptKey.EMAIL, email) not in counts for email in emails)
        finally:
            await engine.dispose()

    run(check())
