from argparse import Namespace
from asyncio import run
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from alembic import command
from alembic.config import Config
from fastapi.testclient import TestClient
from sqlalchemy import inspect, text
from sqlalchemy.engine import Connection

from rutina.config import Environment, Settings
from rutina.db.session import build_engine
from rutina.features.auth.credentials import hash_password
from rutina.features.auth.demo_data import DEMO_HOMES
from rutina.features.auth.service import digest_token
from rutina.main import create_app

AUTH_TABLES = {"accounts", "homes", "sessions", "login_attempt_counters"}
PURCHASE_TABLES = {
    "categories",
    "category_sync_changes",
    "family_cards",
    "family_card_submissions",
    "purchases",
    "purchase_submissions",
    "purchase_sync_changes",
    "purchase_plan_sync_changes",
    "purchase_sync_state",
    "incomes",
    "income_sync_changes",
    "refunds",
    "refund_sync_changes",
}
TASK_TABLES = {"tasks", "task_sync_changes"}
NOTE_TABLES = {"notes", "note_deletions"}
PAYMENT_TABLES = {"payment_schedules"}
MIGRATION_CLOCK = datetime(2026, 11, 29, tzinfo=UTC)
MIGRATION_TOKEN = "demo-session-created-before-purchases"
LEGACY_RECIPIENT_ID = 1


@pytest.fixture(scope="session")
def database() -> Settings:
    settings = Settings(_env_file=None)
    assert settings.environment == Environment.TEST

    def list_tables(connection: Connection) -> set[str]:
        return set(inspect(connection).get_table_names())

    async def tables() -> set[str]:
        engine = build_engine(settings)
        try:
            async with engine.connect() as connection:
                return await connection.run_sync(list_tables)
        finally:
            await engine.dispose()

    async def seed_previous_schema() -> tuple[int, int]:
        engine = build_engine(settings)
        try:
            async with engine.begin() as connection:
                first_home = first_account = 0
                for group in DEMO_HOMES:
                    home_id = (
                        await connection.execute(
                            text("INSERT INTO homes DEFAULT VALUES RETURNING id")
                        )
                    ).scalar_one()
                    for demo in group:
                        account_id = (
                            await connection.execute(
                                text(
                                    "INSERT INTO accounts "
                                    "(home_id, normalized_email, password_hash, role, is_active) "
                                    "VALUES (:home_id, :email, :password_hash, :role, true) "
                                    "RETURNING id"
                                ),
                                {
                                    "home_id": home_id,
                                    "email": demo.email,
                                    "password_hash": hash_password(demo.password),
                                    "role": demo.role.value,
                                },
                            )
                        ).scalar_one()
                        if first_account == 0:
                            first_account, first_home = account_id, home_id
                await connection.execute(
                    text(
                        "INSERT INTO sessions (token_hash, account_id, expires_at) "
                        "VALUES (:token_hash, :account_id, :expires_at)"
                    ),
                    {
                        "token_hash": digest_token(MIGRATION_TOKEN),
                        "account_id": first_account,
                        "expires_at": MIGRATION_CLOCK + timedelta(days=30),
                    },
                )
                return first_account, first_home
        finally:
            await engine.dispose()

    assert run(tables()) == set()
    with TestClient(create_app(settings)) as client:
        assert client.get("/health").status_code == 204

    config = Config(
        Path(__file__).resolve().parents[2] / "alembic.ini",
        cmd_opts=Namespace(x=["environment=test"]),
    )
    command.upgrade(config, "0001_auth")
    assert run(tables()) == AUTH_TABLES | {"alembic_version"}
    account_id, home_id = run(seed_previous_schema())
    command.upgrade(config, "0005_purchase_sync")

    async def add_legacy_recipient() -> None:
        engine = build_engine(settings)
        try:
            async with engine.begin() as connection:
                recipient_id = await connection.scalar(
                    text(
                        "INSERT INTO family_cards (home_id, name) "
                        "VALUES (:home, :name) RETURNING id"
                    ),
                    {"home": home_id, "name": "Марина"},
                )
                assert recipient_id == LEGACY_RECIPIENT_ID
        finally:
            await engine.dispose()

    run(add_legacy_recipient())
    command.upgrade(config, "0006_family_cards")

    async def legacy_category_purchase() -> tuple[int, int]:
        engine = build_engine(settings)
        try:
            async with engine.begin() as connection:
                home = (
                    await connection.execute(text("INSERT INTO homes DEFAULT VALUES RETURNING id"))
                ).scalar_one()
                category = (
                    await connection.execute(
                        text(
                            "INSERT INTO categories (home_id, name) "
                            "VALUES (:home, 'Прежняя категория') RETURNING id"
                        ),
                        {"home": home},
                    )
                ).scalar_one()
                purchase = (
                    await connection.execute(
                        text(
                            "INSERT INTO purchases (home_id, name, status, amount_kopecks, "
                            "purchased_on, category_id) VALUES (:home, 'Прежняя покупка', "
                            "'purchased', 150, DATE '2026-11-28', :category) RETURNING id"
                        ),
                        {"home": home, "category": category},
                    )
                ).scalar_one()
                return int(category), int(purchase)
        finally:
            await engine.dispose()

    category_id, purchase_id = run(legacy_category_purchase())
    command.upgrade(config, "0010_refunds")
    assert run(tables()) == AUTH_TABLES | PURCHASE_TABLES | {"alembic_version"}
    command.upgrade(config, "0011_tasks")

    async def seed_legacy_task() -> int:
        engine = build_engine(settings)
        try:
            async with engine.begin() as connection:
                result = await connection.execute(
                    text(
                        "INSERT INTO tasks (home_id, author_id, version, name, priority) "
                        "VALUES (:home, :account, 2, 'Прежнее дело', 'medium') RETURNING id"
                    ),
                    {"home": home_id, "account": account_id},
                )
                return int(result.scalar_one())
        finally:
            await engine.dispose()

    legacy_task_id = run(seed_legacy_task())
    command.upgrade(config, "0013_purchase_task")
    assert run(tables()) == AUTH_TABLES | PURCHASE_TABLES | TASK_TABLES | {"alembic_version"}
    command.upgrade(config, "0014_notes")
    assert run(tables()) == AUTH_TABLES | PURCHASE_TABLES | TASK_TABLES | NOTE_TABLES | {
        "alembic_version"
    }
    command.upgrade(config, "head")
    assert run(tables()) == (
        AUTH_TABLES
        | PURCHASE_TABLES
        | TASK_TABLES
        | NOTE_TABLES
        | PAYMENT_TABLES
        | {"alembic_version"}
    )
    command.upgrade(config, "head")
    command.check(config)

    async def verify_legacy_category_purchase() -> None:
        engine = build_engine(settings)
        try:
            async with engine.connect() as connection:
                result = await connection.execute(
                    text(
                        "SELECT c.id, c.parent_id, c.version, c.name, p.amount_kopecks "
                        "FROM purchases p JOIN categories c "
                        "ON (c.home_id, c.id) = (p.home_id, p.category_id) WHERE p.id = :purchase"
                    ),
                    {"purchase": purchase_id},
                )
                assert tuple(result.one()) == (category_id, None, 1, "Прежняя категория", 150)
                task = await connection.execute(
                    text(
                        "SELECT version, priority, repeat, previous_task_id "
                        "FROM tasks WHERE id = :task"
                    ),
                    {"task": legacy_task_id},
                )
                assert tuple(task.one()) == (2, "medium", None, None)
        finally:
            await engine.dispose()

    run(verify_legacy_category_purchase())

    with TestClient(create_app(settings, clock=lambda: MIGRATION_CLOCK)) as client:
        headers = {"Authorization": f"Bearer {MIGRATION_TOKEN}"}
        session = client.get("/auth/session", headers=headers)
        assert session.status_code == 200
        assert (session.json()["account_id"], session.json()["home_id"]) == (account_id, home_id)
        for method, path in (
            ("GET", "/purchases"),
            ("GET", "/purchases/form"),
            ("POST", "/purchases/submissions"),
        ):
            assert client.request(method, path, headers=headers).json() == {
                "code": "purchase_home_not_configured"
            }
        assert client.post("/categories/sync", json={}, headers=headers).json() == {
            "code": "purchase_home_not_configured"
        }
    return settings
