from asyncio import gather, run
from collections.abc import Iterator, Sequence
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import delete, func, insert, select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker
from sqlalchemy.orm import Session

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.features.auth.demo_data import (
    DEMO_ADMIN,
    DEMO_MEMBER,
    DEMO_OTHER_ADMIN,
    DEMO_SEED_LOCK_ID,
    DemoAccount,
)
from rutina.features.auth.models import Account, Home, LoginAttemptCounter
from rutina.features.purchases.demo_data import DEMO_ACCOUNTING_START, seed_demo_purchases
from rutina.features.purchases.errors import PurchaseVersionConflictError
from rutina.features.purchases.models import Category, FamilyCard, Purchase, PurchaseSubmission
from rutina.features.purchases.schemas import (
    CreatePurchaseRequest,
    EditPurchaseRequest,
    EditPurchaseResponse,
    PurchaseDetailsResponse,
    PurchaseFormResponse,
    PurchaseResponse,
)
from rutina.features.purchases.service import PurchaseService
from rutina.features.purchases.types import PurchaseStatus
from rutina.main import create_app

pytestmark = pytest.mark.integration
START = datetime(2026, 11, 29, 16, 1, tzinfo=UTC)
HOME_TODAY = date(2026, 11, 30)


@dataclass
class Clock:
    now: datetime = START

    def __call__(self) -> datetime:
        return self.now


@dataclass(frozen=True)
class PurchaseTestApi:
    client: TestClient
    clock: Clock

    def login(self, account: DemoAccount) -> str:
        response = self.client.post(
            "/auth/login", json={"email": account.email, "password": account.password}
        )
        assert response.status_code == 200
        token: str = response.json()["token"]
        return token

    def form(self, token: str) -> PurchaseFormResponse:
        response = self.client.get("/purchases/form", headers=headers(token))
        assert response.status_code == 200
        return PurchaseFormResponse.model_validate(response.json())

    def issue(self, token: str) -> UUID:
        response = self.client.post("/purchases/submissions", headers=headers(token))
        assert response.status_code == 201
        return UUID(response.json()["submission_id"])

    def save(self, token: str, request: CreatePurchaseRequest) -> PurchaseResponse:
        response = self.client.post(
            "/purchases", headers=headers(token), json=request.model_dump(mode="json")
        )
        assert response.status_code == 200
        return PurchaseResponse.model_validate(response.json())

    def items(self, token: str) -> list[PurchaseResponse]:
        response = self.client.get("/purchases", headers=headers(token))
        assert response.status_code == 200
        return [PurchaseResponse.model_validate(item) for item in response.json()["purchases"]]


def headers(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


async def seed(database: Settings) -> None:
    engine = build_engine(database)
    try:
        await seed_demo_purchases(
            engine, DEMO_SEED_LOCK_ID, (DEMO_ADMIN.email, DEMO_OTHER_ADMIN.email)
        )
    finally:
        await engine.dispose()


@pytest.fixture
def purchase_api(database: Settings) -> Iterator[PurchaseTestApi]:
    run(seed(database))
    engine = build_engine(database)

    async def activate_member() -> None:
        try:
            async with engine.begin() as connection:
                await connection.execute(delete(LoginAttemptCounter))
                await connection.execute(
                    update(Account)
                    .where(
                        Account.normalized_email == DEMO_MEMBER.email,
                    )
                    .values(is_active=True)
                )
        finally:
            await engine.dispose()

    run(activate_member())
    clock = Clock()
    with TestClient(create_app(database, clock=clock), client=("198.51.100.100", 12345)) as client:
        yield PurchaseTestApi(client, clock)


def test_purchase_household_and_date_boundaries(purchase_api: PurchaseTestApi) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )
    form = api.form(admin)
    other_form = api.form(other)
    assert form.today == HOME_TODAY
    assert form.accounting_starts_on == DEMO_ACCOUNTING_START
    assert len(form.categories) == len(form.recipients) == 1
    assert [option.name for option in form.recipients] == ["Марина"]
    assert [option.name for option in other_form.categories] == ["Продукты"]
    request = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="  Средство  ",
        amount_kopecks=12_345,
        purchased_on=HOME_TODAY,
        category_id=form.categories[0].id,
        recipient_id=form.recipients[0].id,
        comment="  Для дома  ",
    )
    saved = api.save(admin, request)
    assert saved.name == "Средство" and saved.comment == "Для дома"
    assert saved.status == PurchaseStatus.PURCHASED
    assert saved.amount_kopecks == 12_345 and saved.purchased_on == HOME_TODAY
    assert saved in api.items(member)
    assert api.items(other) == []

    zero = CreatePurchaseRequest(
        submission_id=api.issue(member),
        name="Образец",
        amount_kopecks=0,
        purchased_on=DEMO_ACCOUNTING_START,
        category_id=form.categories[0].id,
    )
    assert api.save(member, zero).recipient is None

    endpoint = "/purchases"
    new_id = api.issue(admin)
    body = request.model_dump(mode="json") | {"submission_id": str(new_id)}
    for changes, error in (
        ({"purchased_on": "2024-12-31"}, "purchase_date_out_of_range"),
        ({"purchased_on": "2026-12-01"}, "purchase_date_out_of_range"),
        ({"purchased_on": "2026-11-30T00:00:00"}, "invalid_request"),
        ({"purchased_on": 0}, "invalid_request"),
        ({"amount_kopecks": -1}, "invalid_request"),
        ({"amount_kopecks": 2**63}, "invalid_request"),
        ({"amount_kopecks": 0.01}, "invalid_request"),
        ({"amount_kopecks": None}, "invalid_request"),
        ({"category_id": other_form.categories[0].id}, "purchase_category_unavailable"),
        ({"recipient_id": other_form.recipients[0].id}, "purchase_recipient_unavailable"),
    ):
        result = api.client.post(endpoint, headers=headers(admin), json=body | changes)
        assert result.json() == {"code": error}
    assert api.client.post(endpoint, headers=headers(member), json=body).json() == {
        "code": "purchase_result_unavailable"
    }
    assert api.client.post(endpoint, headers=headers(other), json=body).json() == {
        "code": "purchase_result_unavailable"
    }
    assert api.client.get(endpoint).status_code == 401


def test_purchase_edit_conflict_and_repeat(purchase_api: PurchaseTestApi) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )
    create = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="Покупка для проверки правки",
        amount_kopecks=12_345,
        purchased_on=HOME_TODAY,
        category_id=api.form(admin).categories[0].id,
    )
    saved = api.save(admin, create)
    details_path = f"/purchases/{saved.id}"
    edit_path = f"{details_path}/edit"
    initial = api.client.get(details_path, headers=headers(member))
    assert initial.status_code == 200
    assert PurchaseDetailsResponse.model_validate(initial.json()) == PurchaseDetailsResponse(
        purchase=saved, version=1, can_delete=False
    )
    assert api.client.get(details_path, headers=headers(admin)).json()["can_delete"] is True
    missing = {"code": "purchase_not_found"}
    assert api.client.get(details_path, headers=headers(other)).json() == missing
    assert (
        api.client.get("/purchases/9223372036854775807", headers=headers(admin)).json() == missing
    )

    base = create.model_dump(mode="json")
    request = {
        **base,
        "submission_id": str(api.issue(member)),
        "expected_version": 1,
        "amount_kopecks": 10_050,
        "purchased_on": str(DEMO_ACCOUNTING_START),
    }
    stale = {
        **base,
        "submission_id": str(api.issue(admin)),
        "expected_version": 1,
        "comment": "Правка",
    }
    assert (
        api.client.post(
            edit_path,
            headers=headers(other),
            json={**stale, "submission_id": str(api.issue(other))},
        ).json()
        == missing
    )
    invalid = api.client.post(
        edit_path, headers=headers(member), json={**request, "purchased_on": "2026-12-01"}
    )
    assert invalid.json() == {"code": "purchase_date_out_of_range"}

    # The first response can be lost. The same request proves the accepted edit.
    assert api.client.post(edit_path, headers=headers(member), json=request).status_code == 200
    replay = api.client.post(edit_path, headers=headers(member), json=request)
    details = EditPurchaseResponse.model_validate(replay.json()).details
    assert details is not None and details.version == 2
    assert details.purchase.amount_kopecks == 10_050
    assert details.purchase.purchased_on == DEMO_ACCOUNTING_START

    conflict = api.client.post(edit_path, headers=headers(admin), json=stale)
    assert conflict.status_code == 409
    assert conflict.json() == {"code": "purchase_version_conflict"}
    changed = api.client.post(
        edit_path, headers=headers(member), json={**request, "comment": "Другое"}
    )
    assert changed.json() == {"code": "purchase_result_unavailable"}

    newer = {
        **request,
        "submission_id": str(api.issue(admin)),
        "expected_version": 2,
        "comment": "Правка",
    }
    assert api.client.post(edit_path, headers=headers(admin), json=newer).status_code == 200
    replay = api.client.post(edit_path, headers=headers(member), json=request)
    newest = EditPurchaseResponse.model_validate(replay.json()).details
    assert newest is not None and newest.version == 3 and newest.purchase.comment == "Правка"
    assert [item for item in api.items(admin) if item.id == saved.id] == [newest.purchase]

    api.clock.now += timedelta(hours=24)
    assert api.client.post(edit_path, headers=headers(member), json=request).json() == {
        "code": "purchase_result_unavailable"
    }


def test_only_one_parallel_purchase_edit_is_applied(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    token = api.login(DEMO_ADMIN)
    create = CreatePurchaseRequest(
        submission_id=api.issue(token),
        name="Параллельные правки",
        amount_kopecks=100,
        purchased_on=HOME_TODAY,
        category_id=api.form(token).categories[0].id,
    )
    saved = api.save(token, create)
    edits = [
        EditPurchaseRequest.model_validate(
            {
                **create.model_dump(),
                "submission_id": api.issue(token),
                "expected_version": 1,
                "comment": comment,
            }
        )
        for comment in ("Одна правка", "Другая правка")
    ]

    async def edit_both() -> list[int]:
        engine = build_engine(database)
        service = PurchaseService(engine, api.clock)
        try:
            outcomes = await gather(
                *(
                    service.edit(token, saved.id, edit.submission_id, 1, edit.draft())
                    for edit in edits
                ),
                return_exceptions=True,
            )
            assert (
                sum(isinstance(outcome, PurchaseVersionConflictError) for outcome in outcomes) == 1
            )
            return [
                outcome.version
                for outcome in outcomes
                if outcome is not None and not isinstance(outcome, BaseException)
            ]
        finally:
            await engine.dispose()

    assert run(edit_both()) == [2]


def test_purchase_delete_checks_role_version_and_replays_after_removal(
    purchase_api: PurchaseTestApi, monkeypatch: pytest.MonkeyPatch
) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )
    create = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="Покупка для удаления",
        amount_kopecks=150,
        purchased_on=HOME_TODAY,
        category_id=api.form(admin).categories[0].id,
    )
    purchase = api.save(admin, create)
    target = f"/purchases/{purchase.id}"
    draft = create.model_dump(mode="json")
    edit = {
        **draft,
        "submission_id": str(api.issue(member)),
        "expected_version": 1,
        "amount_kopecks": 200,
    }
    assert api.client.post(f"{target}/edit", headers=headers(member), json=edit).status_code == 200

    def remove(token: str, version: int, submission: UUID | None = None) -> tuple[int, object]:
        command = {
            "submission_id": str(submission or api.issue(token)),
            "expected_version": version,
        }
        response = api.client.post(f"{target}/delete", headers=headers(token), json=command)
        return response.status_code, response.json()

    assert remove(member, 2) == (403, {"code": "purchase_delete_forbidden"})
    assert remove(other, 2) == (404, {"code": "purchase_not_found"})
    assert remove(admin, 1) == (409, {"code": "purchase_version_conflict"})
    assert remove(admin, 2, create.submission_id) == (409, {"code": "purchase_result_unavailable"})
    assert [item.amount_kopecks for item in api.items(admin) if item.id == purchase.id] == [200]

    submission = api.issue(admin)
    flush = Session.flush

    def fail_after_deletion(session: Session, objects: Sequence[object] | None = None) -> None:
        deleting_purchase = any(isinstance(item, Purchase) for item in session.deleted)
        flush(session, objects)
        if deleting_purchase:
            raise RuntimeError("Simulated failure after deleting the purchase, before commit")

    with monkeypatch.context() as patch:
        patch.setattr(Session, "flush", fail_after_deletion)
        assert remove(admin, 2, submission)[0] == 500
    assert purchase.id in {item.id for item in api.items(member)}

    assert remove(admin, 2, submission) == (200, {"deleted": True})
    assert remove(admin, 2, submission) == (200, {"deleted": True})
    assert remove(admin, 1, submission) == (409, {"code": "purchase_result_unavailable"})
    assert remove(admin, 2) == (404, {"code": "purchase_not_found"})
    assert purchase.id not in {item.id for item in api.items(member)}

    replay = api.client.post(f"{target}/edit", headers=headers(member), json=edit)
    assert replay.status_code == 200 and replay.json() == {"details": None}
    new_edit = {**edit, "submission_id": str(api.issue(member)), "expected_version": 2}
    assert api.client.post(f"{target}/edit", headers=headers(member), json=new_edit).json() == {
        "code": "purchase_not_found"
    }
    assert api.client.post("/purchases", headers=headers(admin), json=draft).json() == {
        "code": "purchase_result_unavailable"
    }


def test_purchase_retries_and_rollback(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    api = purchase_api
    token = api.login(DEMO_ADMIN)
    category = api.form(token).categories[0].id
    request = CreatePurchaseRequest(
        submission_id=api.issue(token),
        name="Повтор после потери ответа",
        amount_kopecks=100_001,
        purchased_on=HOME_TODAY,
        category_id=category,
        comment="Фиктивная запись",
    )
    # Discard the first response and check the original submission.
    assert (
        api.client.post(
            "/purchases", headers=headers(token), json=request.model_dump(mode="json")
        ).status_code
        == 200
    )
    replay = api.save(token, request)
    assert [item.id for item in api.items(token) if item.name == request.name] == [replay.id]
    altered = request.model_dump(mode="json") | {"amount_kopecks": 1}
    assert api.client.post("/purchases", headers=headers(token), json=altered).status_code == 409

    rollback = request.model_copy(update={"submission_id": api.issue(token), "name": "Откат"})
    flush = AsyncSession.flush

    async def fail_after_insert(session: AsyncSession) -> None:
        inserts_purchase = any(isinstance(item, Purchase) for item in session.new)
        await flush(session)
        if inserts_purchase:
            raise RuntimeError("Simulated failure after insert, before commit")

    with monkeypatch.context() as patch:
        patch.setattr(AsyncSession, "flush", fail_after_insert)
        assert (
            api.client.post(
                "/purchases",
                headers=headers(token),
                json=rollback.model_dump(mode="json"),
            ).status_code
            == 500
        )
    assert all(item.name != "Откат" for item in api.items(token))
    assert api.save(token, rollback).name == "Откат"

    parallel = request.model_copy(
        update={"submission_id": api.issue(token), "name": "Параллельные сохранения"}
    )

    async def concurrent_save() -> tuple[int, int]:
        engine = build_engine(database)
        service = PurchaseService(engine, api.clock)
        try:
            first, second = await gather(
                *(service.create(token, parallel.submission_id, parallel.draft()) for _ in range(2))
            )
            return first.id, second.id
        finally:
            await engine.dispose()

    first, second = run(concurrent_save())
    assert first == second
    assert [item.id for item in api.items(token) if item.name == parallel.name] == [first]
    assert (
        api.save(token, parallel.model_copy(update={"submission_id": api.issue(token)})).id != first
    )

    api.clock.now += timedelta(hours=24)
    old = request.model_dump(mode="json")
    for body in (old, old | {"submission_id": str(uuid4())}, old):
        assert api.client.post("/purchases", headers=headers(token), json=body).status_code == 409
        api.issue(token)

    assert str(request.submission_id) not in caplog.text
    assert request.name not in caplog.text
    assert request.comment is not None and request.comment not in caplog.text


def test_database_links_money_and_revoked_confirmation(
    purchase_api: PurchaseTestApi,
    database: Settings,
) -> None:
    api = purchase_api
    token = api.login(DEMO_MEMBER)
    category = api.form(token).categories[0].id
    request = CreatePurchaseRequest(
        submission_id=api.issue(token),
        name="Для проверки остатков",
        amount_kopecks=200_005,
        purchased_on=HOME_TODAY,
        category_id=category,
    )
    saved = api.save(token, request)
    assert api.save(token, request).id == saved.id

    async def check() -> None:
        engine = build_engine(database)
        try:
            async with async_sessionmaker(engine).begin() as session:
                purchase = (
                    await session.scalars(select(Purchase).where(Purchase.id == saved.id))
                ).one()
                home = (
                    await session.scalars(select(Home).where(Home.id == purchase.home_id))
                ).one()
                assert home.opening_balance_kopecks is not None
                total = (
                    await session.execute(
                        select(func.sum(Purchase.amount_kopecks)).where(
                            Purchase.home_id == home.id,
                            Purchase.name == request.name,
                        )
                    )
                ).scalar_one()
                assert total == 200_005
                assert home.opening_balance_kopecks - total < 0
                other_category = (
                    await session.scalars(select(Category.id).where(Category.home_id != home.id))
                ).one()
                other_recipient = (
                    await session.scalars(
                        select(FamilyCard.id).where(FamilyCard.home_id != home.id)
                    )
                ).one()
                for statement, code in (
                    (update(Purchase).values(amount_kopecks=-1), "23514"),
                    (update(Purchase).values(category_id=other_category), "23503"),
                    (update(Purchase).values(recipient_id=other_recipient), "23503"),
                ):
                    with pytest.raises(IntegrityError) as failure:
                        async with session.begin_nested():
                            await session.execute(statement.where(Purchase.id == saved.id))
                    assert getattr(failure.value.orig, "sqlstate", None) == code
                await session.execute(
                    update(Account)
                    .where(
                        Account.normalized_email == DEMO_MEMBER.email,
                    )
                    .values(is_active=False)
                )
        finally:
            await engine.dispose()

    run(check())
    refused = api.client.post(
        "/purchases", headers=headers(token), json=request.model_dump(mode="json")
    )
    assert refused.status_code == 403
    assert refused.json() == {"code": "auth_inactive_account"}
    run(seed(database))
    admin = api.login(DEMO_ADMIN)
    assert [item.id for item in api.items(admin) if item.name == request.name] == [saved.id]
    assert len(api.form(admin).categories) == len(api.form(admin).recipients) == 1


def test_database_rejects_submission_account_from_another_home(
    purchase_api: PurchaseTestApi,
    database: Settings,
) -> None:
    async def check() -> None:
        engine = build_engine(database)
        try:
            async with engine.connect() as connection:
                home_id = (
                    await connection.execute(
                        select(Account.home_id).where(Account.normalized_email == DEMO_MEMBER.email)
                    )
                ).scalar_one()
                other_account_id = (
                    await connection.execute(
                        select(Account.id).where(
                            Account.normalized_email == DEMO_OTHER_ADMIN.email,
                            Account.home_id != home_id,
                        )
                    )
                ).scalar_one()
                with pytest.raises(IntegrityError) as failure:
                    await connection.execute(
                        insert(PurchaseSubmission).values(
                            id=uuid4(),
                            home_id=home_id,
                            account_id=other_account_id,
                            expires_at=purchase_api.clock.now + timedelta(hours=1),
                        )
                    )
                error = failure.value.orig
                assert getattr(error, "sqlstate", None) == "23503"
                assert (
                    getattr(getattr(error, "diag", None), "constraint_name", None)
                    == "fk_purchase_submissions_home_account"
                )
        finally:
            await engine.dispose()

    run(check())
