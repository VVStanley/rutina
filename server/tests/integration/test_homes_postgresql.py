from asyncio import Event, create_task, gather, run, sleep, timeout, wait_for
from datetime import UTC, date, datetime
from typing import Literal
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from rutina.config import Settings
from rutina.db.queries.homes import get_home
from rutina.db.session import build_engine
from rutina.features.auth.credentials import hash_password
from rutina.features.auth.models import Account, Home
from rutina.features.auth.service import AuthService
from rutina.features.auth.types import AccountRole
from rutina.features.homes import service as home_service
from rutina.features.homes.errors import FamilyCardInUseError, HomeCreationError
from rutina.features.homes.models import FamilyCard
from rutina.features.homes.service import HomeService
from rutina.features.homes.types import FamilyCardKind
from rutina.features.purchases import service as purchase_service
from rutina.features.purchases.errors import RecipientUnavailableError
from rutina.features.purchases.models import Category, Purchase
from rutina.features.purchases.service import PurchaseService
from rutina.features.purchases.types import PurchasedItem, PurchaseDraft
from rutina.main import create_app

pytestmark = pytest.mark.integration
BEFORE_MIDNIGHT = datetime(2026, 12, 3, 15, 59, tzinfo=UTC)
AFTER_MIDNIGHT = datetime(2026, 12, 3, 16, 1, tzinfo=UTC)
TEST_PASSWORD = "Fictional test-only password"


def test_home_setup_and_family(database: Settings) -> None:
    suffix = uuid4().hex
    admin_email = f"setup-{suffix}@example.test"
    other_email = f"other-{suffix}@example.test"
    member_email = f"member-{suffix}@example.test"

    async def prepare() -> tuple[int, int, int]:
        engine = build_engine(database)
        try:
            service = HomeService(engine, lambda: BEFORE_MIDNIGHT)
            home_id = await service.create_home(
                "Asia/Irkutsk", admin_email, "Первый", TEST_PASSWORD
            )
            other_id = await service.create_home("UTC", other_email, "Второй", TEST_PASSWORD)
            with pytest.raises(HomeCreationError, match="уже зарегистрирована"):
                await service.create_home("UTC", admin_email, "Повтор", TEST_PASSWORD)
            with pytest.raises(HomeCreationError, match="IANA"):
                await service.create_home("invalid/time-zone", admin_email, "Я", TEST_PASSWORD)

            sessions = async_sessionmaker(engine)
            async with sessions.begin() as session:
                member = Account(
                    home_id=home_id,
                    normalized_email=member_email,
                    password_hash=hash_password(TEST_PASSWORD),
                    role=AccountRole.MEMBER,
                    is_active=True,
                )
                category = Category(home_id=home_id, name="QA")
                session.add_all([member, category])
                await session.flush()
                session.add(
                    FamilyCard(
                        home_id=home_id,
                        name="Участник",
                        kind=FamilyCardKind.PERSON,
                        account_id=member.id,
                    )
                )
                await session.flush()
                category_id = category.id
                admin_id = (
                    await session.scalars(
                        select(Account.id).where(Account.normalized_email == admin_email)
                    )
                ).one()
            with pytest.raises(IntegrityError):
                async with sessions.begin() as session:
                    session.add(
                        FamilyCard(
                            home_id=other_id,
                            name="Чужая",
                            kind=FamilyCardKind.PERSON,
                            account_id=admin_id,
                        )
                    )
            return home_id, other_id, category_id
        finally:
            await engine.dispose()

    async def concurrent_setup(first: str, second: str) -> None:
        engine = build_engine(database)
        try:
            before = HomeService(engine, lambda: BEFORE_MIDNIGHT)
            after = HomeService(engine, lambda: AFTER_MIDNIGHT)
            left, right = await gather(before.setup(first, -1275), after.setup(second, 2390))
            assert left == right
            assert (left.opening_balance_kopecks, left.accounting_starts_on) in {
                (-1275, date(2026, 12, 3)),
                (2390, date(2026, 12, 4)),
            }
        finally:
            await engine.dispose()

    home_id, other_id, category_id = run(prepare())
    with TestClient(create_app(database, clock=lambda: AFTER_MIDNIGHT)) as client:

        def token(email: str) -> str:
            result = client.post("/auth/login", json={"email": email, "password": TEST_PASSWORD})
            assert result.status_code == 200
            value: str = result.json()["token"]
            return value

        first, second = token(admin_email), token(admin_email)
        admin = {"Authorization": f"Bearer {first}"}
        other = {"Authorization": f"Bearer {token(other_email)}"}
        member = {"Authorization": f"Bearer {token(member_email)}"}
        assert client.get("/home").status_code == 401
        assert client.post("/home", headers=admin).status_code == 405
        assert client.get("/home", headers=admin).json() == {
            "time_zone": "Asia/Irkutsk",
            "opening_balance_kopecks": None,
            "accounting_starts_on": None,
            "can_manage": True,
        }
        assert client.get("/auth/session", headers=admin).json()["home_id"] == home_id
        assert client.get("/auth/session", headers=other).json()["home_id"] == other_id
        assert client.get("/home/family", headers=member).status_code == 403
        assert (
            client.put(
                "/home/setup", headers=member, json={"opening_balance_kopecks": 0}
            ).status_code
            == 403
        )
        assert client.put("/home/setup", headers=admin, json={}).status_code == 422
        for path in ("/purchases", "/purchases/form"):
            assert client.get(path, headers=admin).json() == {
                "code": "purchase_home_not_configured"
            }
        assert client.post("/purchases/sync", headers=admin, json={}).json() == {
            "code": "purchase_home_not_configured"
        }

        original = client.get("/home/family", headers=admin).json()["cards"]
        assert len(original) == 2
        assert all(card["has_account"] for card in original)
        foreign_card = client.get("/home/family", headers=other).json()["cards"][0]
        assert client.delete(f"/home/family/{foreign_card['id']}", headers=admin).status_code == 404
        zero = client.put("/home/setup", headers=other, json={"opening_balance_kopecks": 0})
        assert zero.json()["opening_balance_kopecks"] == 0
        assert client.get("/purchases", headers=other).status_code == 200

        run(concurrent_setup(first, second))
        configured = client.get("/home", headers=admin).json()
        assert (
            client.put("/home/setup", headers=admin, json={"opening_balance_kopecks": 0}).json()
            == configured
        )
        assert client.get("/home/family", headers=member).json()["cards"] == original
        request = {"request_id": str(uuid4()), "name": "Питомец QA", "kind": "pet"}
        assert client.post("/home/family", headers=member, json=request).status_code == 403
        card_response = client.post("/home/family", headers=admin, json=request)
        assert card_response.status_code == 200
        card = card_response.json()
        assert card["has_account"] is False
        assert client.post("/home/family", headers=admin, json=request).json() == card
        form = client.get("/purchases/form", headers=admin).json()
        assert {"id": card["id"], "name": card["name"]} in form["recipients"]
        issued = client.post("/purchases/submissions", headers=admin).json()["submission_id"]
        purchase = client.post(
            "/purchases",
            headers=admin,
            json={
                "submission_id": issued,
                "name": "Корм QA",
                "amount_kopecks": 2500,
                "purchased_on": "2026-12-04",
                "category_id": category_id,
                "recipient_id": card["id"],
            },
        )
        assert purchase.status_code == 200
        for linked in [card, *original]:
            response = client.delete(f"/home/family/{linked['id']}", headers=admin)
            assert response.status_code == 409
            assert response.json()["code"] == "family_card_in_use"

        async def deactivate_member() -> int:
            engine = build_engine(database)
            try:
                async with async_sessionmaker(engine).begin() as session:
                    account_id = (
                        await session.scalars(
                            update(Account)
                            .where(Account.normalized_email == member_email)
                            .values(is_active=False)
                            .returning(Account.id)
                        )
                    ).one()
                    return (
                        await session.scalars(
                            select(FamilyCard.id).where(FamilyCard.account_id == account_id)
                        )
                    ).one()
            finally:
                await engine.dispose()

        inactive_card_id = run(deactivate_member())
        refused = client.delete(f"/home/family/{inactive_card_id}", headers=admin)
        assert refused.status_code == 409
        assert refused.json()["code"] == "family_card_in_use"

        free_request = {"request_id": str(uuid4()), "name": "Свободная QA", "kind": "person"}
        free = client.post("/home/family", headers=admin, json=free_request).json()
        assert client.delete(f"/home/family/{free['id']}", headers=member).status_code == 403
        assert client.delete(f"/home/family/{free['id']}", headers=admin).status_code == 204
        assert client.post("/home/family", headers=admin, json=free_request).json() == {
            "code": "family_card_submission_conflict"
        }


@pytest.mark.parametrize("purchase_first", [True, False], ids=["purchase-first", "delete-first"])
def test_purchase_and_card_deletion_serialize(
    database: Settings, monkeypatch: pytest.MonkeyPatch, purchase_first: bool
) -> None:
    async def check() -> None:
        engine = build_engine(database)
        sessions = async_sessionmaker(engine, expire_on_commit=False)

        def clock() -> datetime:
            return AFTER_MIDNIGHT

        homes = HomeService(engine, clock)
        purchases = PurchaseService(engine, clock)
        try:
            email = f"card-race-{uuid4().hex}@example.test"
            home_id = await homes.create_home("UTC", email, "Администратор QA", TEST_PASSWORD)
            token = (
                await AuthService(engine, clock).login(email, TEST_PASSWORD, "198.51.100.44")
            ).token
            await homes.setup(token, 0)
            card = await homes.add_card(token, uuid4(), "Получатель QA", FamilyCardKind.PERSON)
            submission = await purchases.issue_submission(token)
            async with sessions.begin() as session:
                category = Category(home_id=home_id, name="Категория QA")
                session.add(category)
            draft = PurchaseDraft(
                "Покупка QA", 100, AFTER_MIDNIGHT.date(), category.id, card.id, None
            )

            first_locked, second_ready, release = Event(), Event(), Event()
            first_lock = "share" if purchase_first else "update"
            backends: dict[str, int] = {}

            async def coordinated_home(
                session: AsyncSession,
                home_id: int,
                *,
                lock: Literal["share", "update"] | None = None,
            ) -> Home:
                assert lock is not None
                pid = await session.scalar(text("SELECT pg_backend_pid()"))
                assert isinstance(pid, int)
                backends[lock] = pid
                if lock != first_lock:
                    second_ready.set()
                    return await get_home(session, home_id, lock=lock)
                home = await get_home(session, home_id, lock=lock)
                first_locked.set()
                await release.wait()
                return home

            async def apply(save_purchase: bool) -> PurchasedItem | None:
                if save_purchase:
                    return await purchases.create(token, submission, draft)
                await homes.remove_card(token, card.id)
                return None

            monkeypatch.setattr(home_service, "get_home", coordinated_home)
            monkeypatch.setattr(purchase_service, "get_home", coordinated_home)
            tasks = [create_task(apply(purchase_first))]
            try:
                await wait_for(first_locked.wait(), 5)
                tasks.append(create_task(apply(not purchase_first)))
                await wait_for(second_ready.wait(), 5)
                second_lock = "update" if purchase_first else "share"
                async with timeout(5), engine.connect() as observer:
                    while True:
                        blockers = await observer.scalar(
                            text("SELECT pg_blocking_pids(:pid)"), {"pid": backends[second_lock]}
                        )
                        if backends[first_lock] in blockers:
                            break
                        await sleep(0.01)
                release.set()
                result, refusal = await wait_for(gather(*tasks, return_exceptions=True), 5)
            finally:
                for task in tasks:
                    task.cancel()
                await gather(*tasks, return_exceptions=True)

            async with sessions() as session:
                saved_card = await session.get(FamilyCard, card.id)
                saved_purchase = await session.scalar(
                    select(Purchase).where(
                        Purchase.home_id == home_id, Purchase.recipient_id == card.id
                    )
                )
            if purchase_first:
                assert isinstance(result, PurchasedItem) and result.recipient is not None
                assert result.recipient.id == card.id
                assert isinstance(refusal, FamilyCardInUseError)
                assert saved_card is not None and saved_purchase is not None
            else:
                assert result is None and isinstance(refusal, RecipientUnavailableError)
                assert saved_card is None and saved_purchase is None
        finally:
            await engine.dispose()

    run(check())
