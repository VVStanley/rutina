from asyncio import Event, TaskGroup, create_task, gather, run, sleep, wait_for
from collections.abc import Awaitable, Callable, Iterator, Sequence
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from functools import partial
from uuid import UUID, uuid4

import pytest
from fastapi.testclient import TestClient
from httpx2 import Response
from sqlalchemy import delete, func, insert, select, text, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker
from sqlalchemy.orm import Session

from rutina.config import Settings
from rutina.db.queries.categories import category_has_purchases, find_category
from rutina.db.queries.purchases import (
    find_reference,
    lock_purchase_sync_state,
    lock_submission,
    mark_purchase_category_renamed,
    mark_purchase_sync_change,
)
from rutina.db.session import build_engine
from rutina.features.auth.demo_data import (
    DEMO_ADMIN,
    DEMO_MEMBER,
    DEMO_OTHER_ADMIN,
    DEMO_SEED_LOCK_ID,
    DemoAccount,
    seed_demo_accounts,
)
from rutina.features.auth.models import Account, AuthSession, Home, LoginAttemptCounter
from rutina.features.auth.service import digest_token
from rutina.features.finance import service as finance_service
from rutina.features.finance.models import Income, Refund
from rutina.features.finance.service import (
    FinanceService,
    FinanceVersionConflictError,
    RefundAmountError,
)
from rutina.features.finance.types import FinanceMutation, IncomeDraft, RefundDraft
from rutina.features.homes.models import FamilyCard
from rutina.features.purchases import categories as category_service
from rutina.features.purchases import service as purchase_service
from rutina.features.purchases.categories import CategoryService, ChangeCategory, CreateCategory
from rutina.features.purchases.category_router import MutationResponse
from rutina.features.purchases.demo_data import DEMO_ACCOUNTING_START, seed_demo_purchases
from rutina.features.purchases.errors import (
    CategoryHasChildrenError,
    CategoryInUseError,
    CategoryParentInvalidError,
    CategoryUnavailableError,
    DateOutOfRangeError,
    PurchaseNotFoundError,
    PurchaseVersionConflictError,
)
from rutina.features.purchases.models import (
    Category,
    Purchase,
    PurchaseSubmission,
    PurchaseSyncState,
)
from rutina.features.purchases.schemas import (
    CategorySyncResponse,
    CreatePurchaseRequest,
    EditPurchaseRequest,
    EditPurchaseResponse,
    PurchaseDetailsResponse,
    PurchaseFormResponse,
    PurchaseResponse,
    PurchaseSyncMonthResponse,
    PurchaseSyncResponse,
)
from rutina.features.purchases.service import PurchaseService
from rutina.features.purchases.types import (
    PurchaseDetails,
    PurchaseDraft,
    PurchaseOption,
    PurchaseStatus,
    PurchaseSyncCursor,
    PurchaseSyncRequest,
)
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

    def sync(
        self,
        token: str,
        previous: PurchaseSyncResponse | None = None,
        requested: str | None = None,
    ) -> PurchaseSyncResponse:
        cursors = (
            [
                {
                    "home_id": previous.home_id,
                    "month": month.month,
                    "generation": str(previous.generation),
                    "revision": previous.revision,
                }
                for month in previous.months
            ]
            if previous is not None
            else []
        )
        response = self.client.post(
            "/purchases/sync",
            headers=headers(token),
            json={"cursors": cursors, "requested_month": requested},
        )
        assert response.status_code == 200, response.json()
        return PurchaseSyncResponse.model_validate(response.json())


def headers(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def synced_month(response: PurchaseSyncResponse, month: str) -> PurchaseSyncMonthResponse:
    return next(period for period in response.months if period.month == month)


async def seed(database: Settings) -> None:
    engine = build_engine(database)
    try:
        assert await seed_demo_accounts(engine)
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
    assert len(form.categories) == 1
    assert {option.name for option in form.recipients} == {
        "Марина",
        DEMO_ADMIN.card_name,
        DEMO_MEMBER.card_name,
    }
    assert [option.name for option in other_form.categories] == ["Продукты"]
    recipient_id = next(option.id for option in form.recipients if option.name == "Марина")
    assert recipient_id == 1  # The fixture creates this recipient before migration 0006.
    request = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="  Средство  ",
        amount_kopecks=12_345,
        purchased_on=HOME_TODAY,
        category_id=form.categories[0].id,
        recipient_id=recipient_id,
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


def test_purchase_sync_snapshots_deltas_movements_and_restore(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin, member, other = (api.login(a) for a in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN))
    first = api.sync(member, requested="2024-12")
    assert first.current_month == "2026-11"
    assert {month.month for month in first.months} == {"2026-11", "2026-10", "2026-09", "2024-12"}
    assert all(month.full and not month.removed_ids for month in first.months)
    assert synced_month(first, "2024-12").purchases == []
    empty = api.sync(member, first, "2024-12")
    assert empty.revision == first.revision
    assert all(
        not month.full and not month.purchases and not month.removed_ids for month in empty.months
    )
    assert all(month.full for month in api.sync(other, first).months)

    request = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="Покупка для проверки обмена",
        amount_kopecks=150,
        purchased_on=HOME_TODAY,
        category_id=api.form(admin).categories[0].id,
    )
    added = api.save(admin, request)
    assert api.save(admin, request) == added
    delta = api.sync(member, empty)
    assert delta.revision == first.revision + 1
    assert synced_month(delta, "2026-11").purchases == [added]
    assert all(item.id != added.id for month in api.sync(other).months for item in month.purchases)

    changed = request.model_copy(
        update={"submission_id": api.issue(admin), "purchased_on": date(2026, 10, 31)}
    )
    response = api.client.post(
        f"/purchases/{added.id}/edit",
        headers=headers(admin),
        json=changed.model_dump(mode="json") | {"expected_version": 1},
    )
    assert response.status_code == 200
    details = EditPurchaseResponse.model_validate(response.json()).details
    assert details is not None
    moved = api.sync(member, delta)
    assert moved.revision == delta.revision + 1
    assert synced_month(moved, "2026-11").removed_ids == [added.id]
    assert synced_month(moved, "2026-10").purchases == [details.purchase]

    response = api.client.post(
        f"/purchases/{added.id}/delete",
        headers=headers(admin),
        json={"submission_id": str(api.issue(admin)), "expected_version": details.version},
    )
    assert response.status_code == 200
    removed = api.sync(member, moved)
    assert synced_month(removed, "2026-10").removed_ids == [added.id]
    assert removed.revision == moved.revision + 1

    async def rotate_test_generation() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    text(
                        "UPDATE purchase_sync_state SET generation = gen_random_uuid() "
                        "WHERE home_id = :home"
                    ),
                    {"home": first.home_id},
                )
        finally:
            await engine.dispose()

    run(rotate_test_generation())
    restored = api.sync(member, removed)
    assert restored.generation != removed.generation
    assert restored.revision == removed.revision
    assert all(month.full for month in restored.months)
    assert all(item.id != added.id for month in restored.months for item in month.purchases)
    api.clock.now = datetime(2026, 12, 31, 16, tzinfo=UTC)
    rollover = api.sync(member, restored)
    assert rollover.current_month == "2027-01"
    assert {month.month for month in rollover.months} == {"2027-01", "2026-12", "2026-11"}
    assert synced_month(rollover, "2027-01").full


def test_purchase_sync_combines_snapshots_and_deltas_for_distinct_months(
    purchase_api: PurchaseTestApi,
) -> None:
    api = purchase_api
    admin = api.login(DEMO_ADMIN)
    before = api.sync(admin)
    request = CreatePurchaseRequest(
        submission_id=api.issue(admin),
        name="Покупка для пакетного обмена",
        amount_kopecks=150,
        purchased_on=HOME_TODAY,
        category_id=api.form(admin).categories[0].id,
    )
    added = api.save(admin, request)
    cursor = {
        "home_id": before.home_id,
        "generation": str(before.generation),
        "revision": before.revision,
    }
    response = api.client.post(
        "/purchases/sync",
        headers=headers(admin),
        json={
            "retained_months": ["2025-02", "2025-01", "2025-02"],
            "cursors": [
                cursor | {"month": "2026-11"},
                cursor | {"month": "2026-11"},
                cursor | {"month": "2026-10"},
                cursor | {"month": "2026-10", "revision": before.revision + 1},
                cursor | {"month": "2026-09", "revision": before.revision + 1},
            ],
        },
    )
    assert response.status_code == 200
    result = PurchaseSyncResponse.model_validate(response.json())
    assert [month.month for month in result.months] == [
        "2026-11",
        "2026-10",
        "2026-09",
        "2025-02",
        "2025-01",
    ]
    delta = synced_month(result, "2026-11")
    assert not delta.full and delta.purchases == [added]
    assert synced_month(result, "2026-10").full
    assert not synced_month(result, "2026-09").full
    assert synced_month(result, "2025-01").full
    assert synced_month(result, "2025-02").full


def test_purchase_exchange_cannot_advance_past_an_uncommitted_change(
    purchase_api: PurchaseTestApi, database: Settings, monkeypatch: pytest.MonkeyPatch
) -> None:
    api = purchase_api
    admin = api.login(DEMO_ADMIN)
    initial = api.sync(admin)
    first_id, second_id = api.issue(admin), api.issue(admin)
    draft = CreatePurchaseRequest(
        submission_id=first_id,
        name="Одновременный обмен",
        amount_kopecks=110,
        purchased_on=HOME_TODAY,
        category_id=api.form(admin).categories[0].id,
    ).draft()
    month = HOME_TODAY.replace(day=1)
    initial_cursor = PurchaseSyncCursor(
        initial.home_id, month, initial.generation, initial.revision
    )

    async def exchange_during_writes() -> None:
        engine = build_engine(database)
        service = PurchaseService(engine, api.clock)
        first_marked, release, read_reached, second_reached = Event(), Event(), Event(), Event()

        async def hold_first_mark(
            session: AsyncSession,
            state: PurchaseSyncState,
            period: date,
            purchase_id: int,
            *,
            removed: bool,
        ) -> None:
            await mark_purchase_sync_change(session, state, period, purchase_id, removed=removed)
            if not first_marked.is_set():
                first_marked.set()
                await release.wait()

        async def trace_sync_lock(
            session: AsyncSession, home_id: int, *, write: bool = False
        ) -> PurchaseSyncState:
            if not write:
                read_reached.set()
            elif first_marked.is_set():
                second_reached.set()
            return await lock_purchase_sync_state(session, home_id, write=write)

        monkeypatch.setattr(purchase_service, "mark_purchase_sync_change", hold_first_mark)
        monkeypatch.setattr(purchase_service, "lock_purchase_sync_state", trace_sync_lock)
        first = create_task(service.create(admin, first_id, draft))
        try:
            await wait_for(first_marked.wait(), 5)
            read = create_task(service.sync(admin, PurchaseSyncRequest([initial_cursor], [], None)))
            second = create_task(service.create(admin, second_id, draft))
            try:
                await wait_for(gather(read_reached.wait(), second_reached.wait()), 5)
                assert not read.done() and not second.done()
                release.set()
                added_first, during, added_second = await wait_for(gather(first, read, second), 5)
                assert during.revision in (initial.revision + 1, initial.revision + 2)
                cursor = PurchaseSyncCursor(
                    initial.home_id, month, during.generation, during.revision
                )
                after = await service.sync(admin, PurchaseSyncRequest([cursor], [], None))
                assert after.revision == initial.revision + 2
                received = [
                    item.id
                    for result in (during, after)
                    for period in result.months
                    if period.month == month
                    for item in period.purchases
                ]
                assert sorted(received) == sorted((added_first.id, added_second.id))
            finally:
                read.cancel()
                second.cancel()
                await gather(read, second, return_exceptions=True)
        finally:
            first.cancel()
            await gather(first, return_exceptions=True)
            await engine.dispose()

    run(exchange_during_writes())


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
        purchase=saved, version=1, can_delete=False, generation=api.sync(member).generation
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


def saved_purchase_for_mutation(
    api: PurchaseTestApi,
) -> tuple[str, PurchaseResponse, CreatePurchaseRequest]:
    token = api.login(DEMO_ADMIN)
    request = CreatePurchaseRequest(
        submission_id=api.issue(token),
        name="Покупка для проверки повторов",
        amount_kopecks=125,
        purchased_on=HOME_TODAY,
        category_id=api.form(token).categories[0].id,
    )
    return token, api.save(token, request), request


def test_stale_generation_rejects_edit_and_delete_at_same_version(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    token, item, request = saved_purchase_for_mutation(api)
    path = f"/purchases/{item.id}"
    before = PurchaseDetailsResponse.model_validate(
        api.client.get(path, headers=headers(token)).json()
    )

    async def restore() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                home = api_home
                await connection.execute(
                    update(PurchaseSyncState)
                    .where(PurchaseSyncState.home_id == home)
                    .values(generation=uuid4())
                )
                await connection.execute(
                    update(Purchase)
                    .where(Purchase.id == item.id)
                    .values(name="Восстановленная покупка")
                )
        finally:
            await engine.dispose()

    api_home = api.sync(token).home_id
    run(restore())
    restored = PurchaseDetailsResponse.model_validate(
        api.client.get(path, headers=headers(token)).json()
    )
    assert restored.version == before.version and restored.generation != before.generation
    for action in ("edit", "delete"):
        body = request.model_dump(mode="json") if action == "edit" else {}
        body.update(
            submission_id=str(api.issue(token)),
            expected_version=before.version,
            expected_generation=str(before.generation),
        )
        response = api.client.post(f"{path}/{action}", headers=headers(token), json=body)
        assert response.status_code == 409
        assert response.json() == {"code": "purchase_version_conflict"}
    final = PurchaseDetailsResponse.model_validate(
        api.client.get(path, headers=headers(token)).json()
    )
    assert final == restored


@pytest.mark.parametrize("first", ["edit", "delete"])
def test_parallel_edit_and_delete_respect_the_first_accepted_version(
    purchase_api: PurchaseTestApi, database: Settings, monkeypatch: pytest.MonkeyPatch, first: str
) -> None:
    token, item, request = saved_purchase_for_mutation(purchase_api)
    edit_id, delete_id = purchase_api.issue(token), purchase_api.issue(token)

    async def compete() -> None:
        engine = build_engine(database)
        service = PurchaseService(engine, purchase_api.clock)
        first_locked, second_reached, release = Event(), Event(), Event()
        backends: list[int] = []

        async def coordinated_state(
            session: AsyncSession, home_id: int, *, write: bool = False
        ) -> PurchaseSyncState:
            backend = await session.scalar(text("SELECT pg_backend_pid()"))
            assert isinstance(backend, int)
            backends.append(backend)
            if len(backends) == 1:
                state = await lock_purchase_sync_state(session, home_id, write=write)
                first_locked.set()
                await release.wait()
                return state
            second_reached.set()
            return await lock_purchase_sync_state(session, home_id, write=write)

        async def apply(operation: str) -> PurchaseDetails | None:
            if operation == "edit":
                return await service.edit(token, item.id, edit_id, 1, request.draft())
            await service.delete(token, item.id, delete_id, 1)
            return None

        monkeypatch.setattr(purchase_service, "lock_purchase_sync_state", coordinated_state)
        tasks = [create_task(apply(first))]
        try:
            await wait_for(first_locked.wait(), 5)
            tasks.append(create_task(apply("delete" if first == "edit" else "edit")))
            await wait_for(second_reached.wait(), 5)
            assert len(set(backends)) == 2
            release.set()
            result, error = await gather(*tasks, return_exceptions=True)
            if first == "edit":
                assert isinstance(result, PurchaseDetails) and result.version == 2
                assert isinstance(error, PurchaseVersionConflictError)
            else:
                assert result is None
                assert isinstance(error, PurchaseNotFoundError)
        finally:
            for task in tasks:
                task.cancel()
            await gather(*tasks, return_exceptions=True)
            await engine.dispose()

    run(compete())


@pytest.mark.parametrize("operation", ["confirm", "edit"])
def test_purchase_replay_reads_after_concurrent_unconfirm(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
) -> None:
    api = purchase_api
    admin, item, request = saved_purchase_for_mutation(api)
    member = api.login(DEMO_MEMBER)
    generation = api.sync(admin).generation
    unconfirm_id, mutation_id, concurrent_id = api.issue(admin), api.issue(admin), api.issue(member)
    cleanup_id = api.issue(admin)

    async def compete() -> None:
        engine = build_engine(database)
        service = PurchaseService(engine, api.clock)

        async def mutate() -> PurchaseDetails | None:
            if operation == "edit":
                return await service.edit(
                    admin,
                    item.id,
                    mutation_id,
                    1,
                    request.draft(),
                    expected_generation=generation,
                    include_plans=True,
                )
            return (
                await service.transition(
                    admin,
                    item.id,
                    mutation_id,
                    2,
                    generation,
                    confirmation=(125, HOME_TODAY),
                )
            ).details

        unconfirm_locked, replay_ready = Event(), Event()
        backends: list[int] = []

        async def coordinate_state(
            session: AsyncSession, home_id: int, *, write: bool = False
        ) -> PurchaseSyncState:
            backend = await session.scalar(text("SELECT pg_backend_pid()"))
            assert isinstance(backend, int)
            backends.append(backend)
            if unconfirm_locked.is_set():
                replay_ready.set()
                return await lock_purchase_sync_state(session, home_id, write=write)
            state = await lock_purchase_sync_state(session, home_id, write=write)
            unconfirm_locked.set()
            await wait_for(replay_ready.wait(), 5)
            return state

        try:
            if operation == "confirm":
                await service.transition(
                    admin, item.id, unconfirm_id, 1, generation, confirmation=None
                )
            original = await mutate()
            assert original is not None
            with monkeypatch.context() as patch:
                patch.setattr(purchase_service, "lock_purchase_sync_state", coordinate_state)
                async with TaskGroup() as tasks:
                    unconfirm = tasks.create_task(
                        service.transition(
                            member,
                            item.id,
                            concurrent_id,
                            original.version,
                            generation,
                            confirmation=None,
                        )
                    )
                    await wait_for(unconfirm_locked.wait(), 5)
                    replay = tasks.create_task(mutate())
            assert len(set(backends)) == 2
            current = unconfirm.result().details
            assert current is not None and current.purchase.status == PurchaseStatus.PLANNED
            assert current.version == original.version + 1
            replayed = replay.result()
            assert replayed is not None and replayed.purchase == current.purchase
            assert (replayed.version, replayed.generation) == (current.version, current.generation)
            assert replayed.can_delete and not current.can_delete
        finally:
            try:
                details = await service.details(admin, item.id, include_plans=True)
                await service.delete(
                    admin,
                    item.id,
                    cleanup_id,
                    details.version,
                    expected_generation=generation,
                    include_plans=True,
                )
            finally:
                await engine.dispose()

    run(compete())


@pytest.mark.parametrize("operation", ["edit", "delete"])
def test_parallel_mutation_replays_with_the_same_submission_have_one_effect(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
) -> None:
    token, purchase, request = saved_purchase_for_mutation(purchase_api)
    submission = purchase_api.issue(token)

    async def repeat() -> None:
        engine = build_engine(database)
        service = PurchaseService(engine, purchase_api.clock)
        both_reached = Event()
        backends: list[int] = []

        async def coordinated_lock(
            session: AsyncSession, submission_id: UUID, home_id: int, account_id: int
        ) -> PurchaseSubmission | None:
            backend = await session.scalar(text("SELECT pg_backend_pid()"))
            assert isinstance(backend, int)
            backends.append(backend)
            if len(backends) == 2:
                both_reached.set()
            await wait_for(both_reached.wait(), 5)
            return await lock_submission(session, submission_id, home_id, account_id)

        monkeypatch.setattr(purchase_service, "lock_submission", coordinated_lock)
        try:
            if operation == "edit":
                responses = await gather(
                    *(
                        service.edit(token, purchase.id, submission, 1, request.draft())
                        for _ in range(2)
                    )
                )
                assert [item.version for item in responses if item is not None] == [2, 2]
            else:
                await gather(*(service.delete(token, purchase.id, submission, 1) for _ in range(2)))
            assert len(set(backends)) == 2
        finally:
            await engine.dispose()

    run(repeat())
    details = purchase_api.client.get(f"/purchases/{purchase.id}", headers=headers(token))
    if operation == "edit":
        assert details.json()["version"] == 2
    else:
        assert details.json() == {"code": "purchase_not_found"}


def test_edit_rolls_back_purchase_and_confirmation_together(
    purchase_api: PurchaseTestApi, monkeypatch: pytest.MonkeyPatch
) -> None:
    api = purchase_api
    token, item, request = saved_purchase_for_mutation(api)
    before = api.sync(token)
    path = f"/purchases/{item.id}"
    body = request.model_dump(mode="json") | {
        "submission_id": str(api.issue(token)),
        "expected_version": 1,
        "comment": "Правка после отката",
    }
    original_flush = Session.flush

    def fail_after_flush(session: Session, objects: Sequence[object] | None = None) -> None:
        dirty = set(session.dirty)
        original_flush(session, objects)
        if any(isinstance(row, Purchase) for row in dirty):
            assert any(isinstance(row, PurchaseSubmission) for row in dirty)
            raise RuntimeError("Test failure after flushing purchase and submission")

    with monkeypatch.context() as patch:
        patch.setattr(Session, "flush", fail_after_flush)
        assert api.client.post(f"{path}/edit", headers=headers(token), json=body).status_code == 500
    original = api.client.get(path, headers=headers(token)).json()
    assert original["version"] == 1
    assert original["purchase"]["comment"] == item.comment
    after = api.sync(token, before)
    assert after.revision == before.revision
    assert all(not month.purchases and not month.removed_ids for month in after.months)
    confirmed = api.client.post(f"{path}/edit", headers=headers(token), json=body).json()
    assert confirmed["details"]["version"] == 2
    assert confirmed["details"]["purchase"]["comment"] == body["comment"]


@pytest.mark.parametrize("operation", ["edit", "delete"])
def test_mutation_replay_checks_command_and_current_access(
    purchase_api: PurchaseTestApi, database: Settings, operation: str
) -> None:
    api = purchase_api
    token, item, request = saved_purchase_for_mutation(api)
    _, another, _ = saved_purchase_for_mutation(api)
    path = f"/purchases/{item.id}/{operation}"
    alternate_target = f"/purchases/{another.id}/{operation}"
    command = {"submission_id": str(api.issue(token)), "expected_version": 1}
    draft = request.model_dump(mode="json")
    body = draft | command if operation == "edit" else command
    unavailable = {"code": "purchase_result_unavailable"}
    assert (
        api.client.post(
            path, headers=headers(token), json=body | {"submission_id": str(uuid4())}
        ).json()
        == unavailable
    )
    assert api.client.post(path, headers=headers(token), json=body).status_code == 200
    assert (
        api.client.post(path, headers=headers(token), json=body | {"expected_version": 2}).json()
        == unavailable
    )
    assert (
        api.client.post(alternate_target, headers=headers(token), json=body).json() == unavailable
    )
    other_operation = "delete" if operation == "edit" else "edit"
    other_body = command if operation == "edit" else draft | command
    assert (
        api.client.post(
            f"/purchases/{item.id}/{other_operation}", headers=headers(token), json=other_body
        ).json()
        == unavailable
    )

    async def change_account_access(active: bool) -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    update(Account)
                    .where(Account.normalized_email == DEMO_ADMIN.email)
                    .values(is_active=active)
                )
        finally:
            await engine.dispose()

    async def expire_session() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    update(AuthSession)
                    .where(AuthSession.token_hash == digest_token(token))
                    .values(expires_at=api.clock.now)
                )
        finally:
            await engine.dispose()

    run(change_account_access(False))
    try:
        assert api.client.post(path, headers=headers(token), json=body).json() == {
            "code": "auth_inactive_account"
        }
    finally:
        run(change_account_access(True))

    unused = api.issue(token)
    api.clock.now += timedelta(hours=24)
    assert api.client.post(path, headers=headers(token), json=body).json() == unavailable
    assert (
        api.client.post(
            alternate_target, headers=headers(token), json=body | {"submission_id": str(unused)}
        ).json()
        == unavailable
    )

    api.clock.now -= timedelta(hours=24)
    assert api.client.post(path, headers=headers(token), json=body).status_code == 200
    run(expire_session())
    assert api.client.post(path, headers=headers(token), json=body).json() == {
        "code": "auth_invalid_session"
    }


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
                other_home = (
                    await session.scalars(
                        select(Account.home_id).where(
                            Account.normalized_email == DEMO_OTHER_ADMIN.email
                        )
                    )
                ).one()
                assert other_home != home.id
                other_category = (
                    await session.scalars(select(Category.id).where(Category.home_id == other_home))
                ).one()
                other_recipient = (
                    await session.scalars(
                        select(FamilyCard.id).where(
                            FamilyCard.home_id == other_home, FamilyCard.name == "Алексей"
                        )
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
    assert len(api.form(admin).categories) == 1
    assert len(api.form(admin).recipients) == 3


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


def test_categories_access_retries_and_purchase_sync(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )

    def sync(token: str, previous: CategorySyncResponse | None = None) -> CategorySyncResponse:
        response = api.client.post(
            "/categories/sync",
            headers=headers(token),
            json={"cursor": previous.cursor.model_dump(mode="json")} if previous else {},
        )
        assert response.status_code == 200, response.json()
        return CategorySyncResponse.model_validate(response.json())

    def change(token: str, **fields: str | int | None) -> Response:
        if "submission_id" not in fields:
            fields["submission_id"] = str(api.issue(token))
        return api.client.post("/categories/mutations", headers=headers(token), json=fields)

    initial = sync(member)
    assert initial.full
    unchanged = sync(member, initial)
    assert not unchanged.full and not unchanged.categories and not unchanged.removed_ids
    assert sync(other, initial).full
    ticket = str(api.issue(member))
    create = {"action": "create", "submission_id": ticket, "name": "Инструменты"}
    root = MutationResponse.model_validate(change(member, **create).json()).id
    assert change(member, **create).json() == {"id": root}
    assert (
        change(member, **(create | {"name": "Иное"})).json()["code"]
        == "purchase_result_unavailable"
    )
    child = MutationResponse.model_validate(
        change(
            member,
            action="create",
            name="Молотки",
            parent_id=root,
            generation=str(initial.cursor.generation),
        ).json()
    ).id
    assert (
        change(
            member,
            action="create",
            name="Ещё уровень",
            parent_id=child,
            generation=str(initial.cursor.generation),
        ).json()["code"]
        == "category_parent_invalid"
    )
    assert (
        change(
            other,
            action="create",
            name="Чужая",
            parent_id=root,
            generation=str(sync(other).cursor.generation),
        ).json()["code"]
        == "category_parent_invalid"
    )
    assert change(member, action="create", name="  ").status_code == 422
    new = sync(admin, initial)
    assert not new.full and {row.id for row in new.categories} == {root, child}
    assert all(row.id not in {root, child} for row in sync(other).categories)
    other_home = sync(other).cursor.home_id

    async def reject_cross_home_parent() -> None:
        engine = build_engine(database)
        try:
            with pytest.raises(IntegrityError) as rejected:
                async with engine.begin() as connection:
                    await connection.execute(
                        insert(Category).values(
                            home_id=other_home, parent_id=root, name="Чужая связь"
                        )
                    )
            assert "fk_categories_home_parent" in str(rejected.value)
        finally:
            await engine.dispose()

    run(reject_cross_home_parent())
    generation = str(new.cursor.generation)
    assert (
        change(admin, action="delete", id=root, version=1, generation=generation).json()["code"]
        == "category_has_children"
    )
    assert (
        change(member, action="delete", id=child, version=1, generation=generation).status_code
        == 403
    )

    purchased = api.save(
        member,
        CreatePurchaseRequest(
            submission_id=api.issue(member),
            name="Молоток",
            amount_kopecks=150,
            purchased_on=HOME_TODAY,
            category_id=child,
        ),
    )
    previous_purchases = api.sync(member)
    rename: dict[str, str | int | None] = {
        "action": "rename",
        "id": child,
        "version": 1,
        "generation": generation,
        "name": "Ручные инструменты",
    }
    rename_ticket = str(api.issue(admin))
    assert change(admin, **rename, submission_id=rename_ticket).json() == {"id": child}
    renamed = sync(member, new)
    assert change(admin, **rename, submission_id=rename_ticket).json() == {"id": child}
    assert sync(member, renamed).cursor == renamed.cursor
    assert change(member, **rename).json()["code"] == "category_version_conflict"
    assert (
        change(admin, action="delete", id=child, version=2, generation=generation).json()["code"]
        == "category_in_use"
    )
    delta = api.sync(member, previous_purchases)
    updated = synced_month(delta, "2026-11").purchases
    assert [(row.id, row.category.name) for row in updated] == [
        (purchased.id, "Ручные инструменты")
    ]

    unused = MutationResponse.model_validate(
        change(admin, action="create", name="Свободная").json()
    ).id
    before_removal = sync(member, new)
    delete_request: dict[str, str | int | None] = {
        "action": "delete",
        "id": unused,
        "version": 1,
        "generation": generation,
        "submission_id": str(api.issue(admin)),
    }
    assert change(admin, **delete_request).json() == {"id": unused}
    assert change(admin, **delete_request).json() == {"id": unused}
    removed = sync(member, before_removal)
    assert removed.removed_ids == [unused] and removed.categories == []

    async def rotate_generation() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    update(PurchaseSyncState)
                    .where(PurchaseSyncState.home_id == new.cursor.home_id)
                    .values(generation=uuid4())
                )
        finally:
            await engine.dispose()

    run(rotate_generation())
    restored = sync(member, removed)
    assert restored.full and str(restored.cursor.generation) != generation
    for stale in (None, generation):
        assert (
            change(
                member, action="create", name="Старый ввод", parent_id=root, generation=stale
            ).json()["code"]
            == "category_parent_invalid"
        )
    stale_purchase = CreatePurchaseRequest(
        submission_id=api.issue(member),
        name="Покупка после восстановления",
        amount_kopecks=150,
        purchased_on=HOME_TODAY,
        category_id=child,
        category_generation=UUID(generation),
    )
    response = api.client.post(
        "/purchases", headers=headers(member), json=stale_purchase.model_dump(mode="json")
    )
    assert response.json()["code"] == "purchase_category_unavailable"
    fresh = stale_purchase.model_copy(update={"category_generation": restored.cursor.generation})
    assert api.save(member, fresh).category.id == child


@pytest.mark.parametrize("purchase_first", [True, False])
@pytest.mark.parametrize("operation", ["create_purchase", "edit_purchase", "create_child"])
def test_category_removal_and_purchase_are_serialized(
    purchase_api: PurchaseTestApi,
    database: Settings,
    purchase_first: bool,
    operation: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)

    async def race() -> None:
        engine = build_engine(database)
        try:
            purchases = PurchaseService(engine, api.clock)
            categories = CategoryService(engine, api.clock)
            category = await categories.apply(
                admin, await purchases.issue_submission(admin), CreateCategory("Параллельная", None)
            )
            generation = (await categories.sync(admin, None)).cursor.generation
            delete_ticket = await purchases.issue_submission(admin)
            purchase_ticket = await purchases.issue_submission(member)
            draft = PurchaseDraft("Проверка связи", 150, HOME_TODAY, category, None, None)
            command = ChangeCategory(category, 1, generation, None)
            prior = None
            if operation == "edit_purchase":
                original = api.form(member).categories[0].id
                prior = await purchases.create(
                    member,
                    await purchases.issue_submission(member),
                    PurchaseDraft("До переноса", 150, HOME_TODAY, original, None, None),
                )
            locked = Event()
            release = Event()

            async def write_reference() -> None:
                if operation == "create_child":
                    await categories.apply(
                        member, purchase_ticket, CreateCategory("Дочерняя", category, generation)
                    )
                elif prior is not None:
                    edited = await purchases.edit(member, prior.id, purchase_ticket, 1, draft)
                    assert edited is not None and edited.purchase.category.id == category
                else:
                    assert (
                        await purchases.create(member, purchase_ticket, draft)
                    ).category.id == category

            async def pause_parent(
                session: AsyncSession, home_id: int, category_id: int
            ) -> Category | None:
                result = await find_category(session, home_id, category_id)
                locked.set()
                await wait_for(release.wait(), timeout=5)
                return result

            async def pause_reference(
                session: AsyncSession,
                home_id: int,
                item_id: int,
                model: type[Category] | type[FamilyCard],
            ) -> PurchaseOption | None:
                result = await find_reference(session, home_id, item_id, model)
                if model is Category:
                    locked.set()
                    await wait_for(release.wait(), timeout=5)
                return result

            async def pause_removal(session: AsyncSession, home_id: int, category_id: int) -> bool:
                result = await category_has_purchases(session, home_id, category_id)
                locked.set()
                await wait_for(release.wait(), timeout=5)
                return result

            if purchase_first:
                if operation == "create_child":
                    monkeypatch.setattr(category_service, "find_category", pause_parent)
                else:
                    monkeypatch.setattr(purchase_service, "find_reference", pause_reference)
                purchase = create_task(write_reference())
                await wait_for(locked.wait(), timeout=5)
                removal = create_task(categories.apply(admin, delete_ticket, command))
                release.set()
                await wait_for(purchase, timeout=5)
                with pytest.raises(
                    CategoryHasChildrenError if operation == "create_child" else CategoryInUseError
                ):
                    await wait_for(removal, timeout=5)
            else:
                monkeypatch.setattr(category_service, "category_has_purchases", pause_removal)
                removal = create_task(categories.apply(admin, delete_ticket, command))
                await wait_for(locked.wait(), timeout=5)
                purchase = create_task(write_reference())
                release.set()
                assert await wait_for(removal, timeout=5) == category
                with pytest.raises(
                    CategoryParentInvalidError
                    if operation == "create_child"
                    else CategoryUnavailableError
                ):
                    await wait_for(purchase, timeout=5)
        finally:
            await engine.dispose()

    run(race())


def test_category_rename_serializes_with_purchase_write_and_exchange(
    purchase_api: PurchaseTestApi, database: Settings, monkeypatch: pytest.MonkeyPatch
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)

    async def race() -> None:
        engine = build_engine(database)
        try:
            purchases = PurchaseService(engine, api.clock)
            categories = CategoryService(engine, api.clock)
            category = await categories.apply(
                admin, await purchases.issue_submission(admin), CreateCategory("До", None)
            )
            draft = PurchaseDraft("Покупка", 100, HOME_TODAY, category, None, None)
            existing = await purchases.create(
                member, await purchases.issue_submission(member), draft
            )
            before = await purchases.sync(member, PurchaseSyncRequest([], [], None))
            rename_ticket = await purchases.issue_submission(admin)
            purchase_ticket = await purchases.issue_submission(member)
            locked, release = Event(), Event()

            async def pause_rename(
                session: AsyncSession, state: PurchaseSyncState, category_id: int
            ) -> None:
                await mark_purchase_category_renamed(session, state, category_id)
                locked.set()
                await wait_for(release.wait(), timeout=5)

            def request(revision: int) -> PurchaseSyncRequest:
                return PurchaseSyncRequest(
                    [
                        PurchaseSyncCursor(before.home_id, month.month, before.generation, revision)
                        for month in before.months
                    ],
                    [],
                    None,
                )

            monkeypatch.setattr(category_service, "mark_purchase_category_renamed", pause_rename)
            renamed = create_task(
                categories.apply(
                    admin, rename_ticket, ChangeCategory(category, 1, before.generation, "После")
                )
            )
            await wait_for(locked.wait(), timeout=5)
            written = create_task(purchases.create(member, purchase_ticket, draft))
            exchanged = create_task(purchases.sync(member, request(before.revision)))
            release.set()
            _, new, current = await wait_for(gather(renamed, written, exchanged), timeout=5)
            following = await purchases.sync(member, request(current.revision))
            changed = {
                item.id: item.category.name
                for response in (current, following)
                for month in response.months
                for item in month.purchases
            }
            assert changed == {existing.id: "После", new.id: "После"}
        finally:
            await engine.dispose()

    run(race())


def test_planned_purchase_transitions_keep_identity_and_sync_both_sets(
    purchase_api: PurchaseTestApi,
) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )

    def sync(previous: PurchaseSyncResponse | None = None) -> PurchaseSyncResponse:
        cursor = (
            {
                "home_id": previous.home_id,
                "generation": str(previous.generation),
                "revision": previous.revision,
            }
            if previous is not None
            else None
        )
        cursors = (
            [cursor | {"month": row.month} for row in previous.months]
            if previous is not None and cursor is not None
            else []
        )
        response = api.client.post(
            "/purchases/sync",
            headers=headers(member),
            json={
                "include_plans": True,
                "plans_cursor": cursor,
                "cursors": cursors,
                "income_cursors": cursors,
            },
        )
        assert response.status_code == 200, response.json()
        return PurchaseSyncResponse.model_validate(response.json())

    def balance(snapshot: PurchaseSyncResponse) -> int:
        assert snapshot.finances is not None
        return int(snapshot.finances.current_kopecks)

    empty = sync()
    starting_balance = balance(empty)
    assert empty.plans is not None and empty.plans.full and empty.plans.purchases == []
    form = api.form(admin)
    payload = {
        "submission_id": str(api.issue(admin)),
        "status": "planned",
        "name": "План покупки для проверки",
        "amount_kopecks": None,
        "due_on": "2024-06-01",
        "category_id": form.categories[0].id,
        "recipient_id": form.recipients[0].id,
        "comment": "Сохранить после подтверждения",
    }
    assert (
        api.client.post(
            "/purchases", headers=headers(admin), json=payload | {"amount_kopecks": -1}
        ).status_code
        == 422
    )
    response = api.client.post("/purchases", headers=headers(admin), json=payload)
    assert response.status_code == 200, response.json()
    plan = PurchaseResponse.model_validate(response.json())
    assert plan.status == PurchaseStatus.PLANNED and plan.amount_kopecks is None
    endpoint = f"/purchases/{plan.id}"
    assert api.client.get(endpoint, headers=headers(admin)).status_code == 404
    assert (
        api.client.get(f"{endpoint}?include_plans=true", headers=headers(other)).status_code == 404
    )
    created = sync(empty)
    assert created.plans is not None and created.plans.purchases == [plan]

    member_detail = api.client.get(f"{endpoint}?include_plans=true", headers=headers(member))
    details = PurchaseDetailsResponse.model_validate(member_detail.json())
    reference: dict[str, str | int] = {
        "expected_version": details.version,
        "expected_generation": str(details.generation),
    }
    edit = api.client.post(
        f"{endpoint}/edit?include_plans=true",
        headers=headers(member),
        json=payload | reference | {"submission_id": str(api.issue(member)), "amount_kopecks": 0},
    )
    assert edit.status_code == 200, edit.json()
    edited = PurchaseDetailsResponse.model_validate(edit.json()["details"])
    assert edited.purchase.status == PurchaseStatus.PLANNED and edited.purchase.amount_kopecks == 0
    changed = sync(created)
    assert changed.plans is not None and changed.plans.purchases == [edited.purchase]
    assert balance(changed) == starting_balance

    command = reference | {
        "expected_version": edited.version,
        "submission_id": str(api.issue(member)),
        "amount_kopecks": 4321,
        "purchased_on": HOME_TODAY.isoformat(),
    }
    confirmed = api.client.post(f"{endpoint}/confirm", headers=headers(member), json=command)
    assert confirmed.status_code == 200, confirmed.json()
    bought = PurchaseDetailsResponse.model_validate(confirmed.json()["details"])
    assert bought.purchase.id == plan.id and bought.purchase.amount_kopecks == 4321
    same = api.client.post(
        f"{endpoint}/confirm",
        headers=headers(admin),
        json=command | {"submission_id": str(api.issue(admin))},
    )
    assert same.status_code == 200 and same.json()["already_purchased"]
    conflict = api.client.post(
        f"{endpoint}/confirm",
        headers=headers(admin),
        json=command | {"submission_id": str(api.issue(admin)), "amount_kopecks": 4322},
    )
    assert conflict.status_code == 409
    moved = sync(changed)
    assert balance(moved) == starting_balance - 4321
    assert moved.revision == changed.revision + 1
    assert moved.plans is not None and moved.plans.removed_ids == [plan.id]
    assert synced_month(moved, "2026-11").purchases == [bought.purchase]
    assert sum(item.amount_kopecks or 0 for item in api.items(member) if item.id == plan.id) == 4321

    remove_mark = reference | {
        "expected_version": bought.version,
        "submission_id": str(api.issue(admin)),
    }
    for _ in range(2):
        response = api.client.post(
            f"{endpoint}/unconfirm", headers=headers(admin), json=remove_mark
        )
        assert response.status_code == 200, response.json()
        restored = PurchaseDetailsResponse.model_validate(response.json()["details"])
        assert restored.purchase == plan.model_copy(update={"amount_kopecks": 4321})
    delta = sync(moved)
    assert balance(delta) == starting_balance
    assert delta.revision == moved.revision + 1
    assert delta.plans is not None and delta.plans.purchases == [restored.purchase]
    assert synced_month(delta, "2026-11").removed_ids == [plan.id]
    assert synced_month(api.sync(member, moved), "2026-11").removed_ids == [plan.id]
    assert all(item.id != plan.id for item in api.items(member))

    assert bought.version == edited.version + 1
    assert restored.version == bought.version + 1
    reconfirm = command | {
        "expected_version": restored.version,
        "submission_id": str(api.issue(member)),
        "amount_kopecks": 5000,
        "purchased_on": "2026-10-31",
    }
    for _ in range(2):
        response = api.client.post(f"{endpoint}/confirm", headers=headers(member), json=reconfirm)
        assert response.status_code == 200, response.json()
        confirmed_again = PurchaseDetailsResponse.model_validate(response.json()["details"])
        assert confirmed_again.version == restored.version + 1
        assert confirmed_again.purchase.id == plan.id
    final = sync(delta)
    assert balance(final) == starting_balance - 5000
    assert final.revision == delta.revision + 1
    assert final.plans is not None and final.plans.removed_ids == [plan.id]
    assert synced_month(final, "2026-10").purchases == [confirmed_again.purchase]
    assert [item for item in api.items(member) if item.id == plan.id] == [confirmed_again.purchase]
    assert confirmed_again.purchase.amount_kopecks == 5000

    archive_day = date(2025, 1, 2)
    archive_edit = EditPurchaseRequest(
        submission_id=api.issue(member),
        expected_version=confirmed_again.version,
        expected_generation=confirmed_again.generation,
        name=plan.name,
        amount_kopecks=6000,
        purchased_on=archive_day,
        category_id=plan.category.id,
        recipient_id=plan.recipient.id if plan.recipient is not None else None,
    )
    response = api.client.post(
        f"{endpoint}/edit?include_plans=true",
        headers=headers(member),
        json=archive_edit.model_dump(mode="json"),
    )
    assert response.status_code == 200, response.json()
    archived = PurchaseDetailsResponse.model_validate(response.json()["details"])
    archived_sync = sync(final)
    assert balance(archived_sync) == starting_balance - 6000
    assert synced_month(archived_sync, "2026-10").removed_ids == [plan.id]
    stop = reference | {
        "expected_version": archived.version,
        "submission_id": str(api.issue(admin)),
    }
    assert (
        api.client.post(f"{endpoint}/unconfirm", headers=headers(admin), json=stop).status_code
        == 200
    )
    assert balance(sync()) == starting_balance
    archive_reconfirm = reconfirm | {
        "expected_version": archived.version + 1,
        "submission_id": str(api.issue(member)),
        "purchased_on": archive_day.isoformat(),
    }
    assert (
        api.client.post(
            f"{endpoint}/confirm", headers=headers(member), json=archive_reconfirm
        ).status_code
        == 200
    )
    assert balance(sync()) == starting_balance - 5000


def test_finance_history_permissions_and_retry(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin = api.login(DEMO_ADMIN)
    member = api.login(DEMO_MEMBER)
    outsider = api.login(DEMO_OTHER_ADMIN)

    def finances(token: str, cursors: list[dict[str, int | str]]) -> PurchaseSyncResponse:
        response = api.client.post(
            "/purchases/sync", headers=headers(token), json={"income_cursors": cursors}
        )
        assert response.status_code == 200
        return PurchaseSyncResponse.model_validate(response.json())

    before = finances(member, [])
    assert before.finances is not None and not before.finances.can_manage
    starting = int(before.finances.current_kopecks)
    assert api.sync(member).finances is None
    category_response = api.client.post(
        "/categories/mutations",
        headers=headers(member),
        json={
            "action": "create",
            "submission_id": str(api.issue(member)),
            "name": "Доход для проверки",
        },
    )
    assert category_response.status_code == 200
    category = MutationResponse.model_validate(category_response.json()).id
    foreign = api.form(outsider).categories[0].id
    request: dict[str, int | str] = {
        "submission_id": str(api.issue(member)),
        "generation": str(before.generation),
        "amount_kopecks": 10010,
        "received_on": "2025-01-01",
        "category_id": category,
    }
    for amount, received, selected, expected in (
        (0, "2025-01-01", category, 422),
        (-1, "2025-01-01", category, 422),
        (10010, "2024-12-31", category, 422),
        (10010, "2026-12-01", category, 422),
        (10010, "2025-01-01", foreign, 409),
    ):
        invalid = dict(request, amount_kopecks=amount, received_on=received, category_id=selected)
        response = api.client.post("/finance/incomes", headers=headers(member), json=invalid)
        assert response.status_code == expected
    create = api.client.post("/finance/incomes", headers=headers(member), json=request)
    assert create.status_code == 201
    income_id = create.json()["id"]
    assert (
        api.client.post("/finance/incomes", headers=headers(member), json=request).json()
        == create.json()
    )
    assert (
        api.client.get(f"/finance/incomes/{income_id}", headers=headers(outsider)).status_code
        == 404
    )

    async def verify_category_foreign_key() -> None:
        engine = build_engine(database)
        try:
            async with async_sessionmaker(engine).begin() as session:
                with pytest.raises(IntegrityError) as failure:
                    async with session.begin_nested():
                        await session.execute(
                            update(Income).where(Income.id == income_id).values(category_id=foreign)
                        )
                assert getattr(failure.value.orig, "sqlstate", None) == "23503"
        finally:
            await engine.dispose()

    run(verify_category_foreign_key())
    category_delete = {
        "action": "delete",
        "id": category,
        "version": 1,
        "generation": str(before.generation),
        "submission_id": str(api.issue(admin)),
    }
    refused = api.client.post("/categories/mutations", headers=headers(admin), json=category_delete)
    assert refused.status_code == 409
    assert refused.json() == {"code": "category_in_use"}

    cursors: list[dict[str, int | str]] = [
        {
            "home_id": before.home_id,
            "month": bucket.month,
            "generation": str(before.generation),
            "revision": before.revision,
        }
        for bucket in before.finances.months
    ]
    archived = finances(admin, cursors)
    assert archived.finances is not None
    assert int(archived.finances.current_kopecks) == starting + 10010
    assert all(not bucket.full and not bucket.incomes for bucket in archived.finances.months)
    previous = api.client.post(
        "/purchases/sync",
        headers=headers(admin),
        json={"income_cursors": [], "requested_month": "2025-01"},
    )
    assert previous.status_code == 200
    previous_sync = PurchaseSyncResponse.model_validate(previous.json())
    assert previous_sync.finances is not None
    assert any(
        item.id == income_id for month in previous_sync.finances.months for item in month.incomes
    )
    previous_cursors = [
        {
            "home_id": previous_sync.home_id,
            "month": bucket.month,
            "generation": str(previous_sync.generation),
            "revision": previous_sync.revision,
        }
        for bucket in previous_sync.finances.months
    ]

    edit = dict(
        request,
        submission_id=str(api.issue(admin)),
        amount_kopecks=11010,
        received_on="2026-11-30",
        version=1,
    )
    path = f"/finance/incomes/{income_id}"
    assert api.client.post(f"{path}/edit", headers=headers(admin), json=edit).status_code == 200
    assert (
        api.client.post(
            f"{path}/edit",
            headers=headers(admin),
            json=dict(edit, submission_id=str(api.issue(admin))),
        ).status_code
        == 409
    )
    moved = api.client.post(
        "/purchases/sync",
        headers=headers(admin),
        json={"income_cursors": previous_cursors, "retained_months": ["2025-01"]},
    )
    assert moved.status_code == 200
    moved_sync = PurchaseSyncResponse.model_validate(moved.json())
    assert moved_sync.finances is not None
    assert int(moved_sync.finances.current_kopecks) == starting + 11010
    by_month = {month.month: month for month in moved_sync.finances.months}
    assert income_id in by_month["2025-01"].removed_ids
    assert any(item.id == income_id and item.version == 2 for item in by_month["2026-11"].incomes)
    assert (
        api.client.post(
            f"{path}/delete",
            headers=headers(member),
            json={
                "submission_id": str(api.issue(member)),
                "generation": str(before.generation),
                "version": 2,
            },
        ).status_code
        == 403
    )

    original_opening = moved_sync.finances.opening_kopecks
    opening = {
        "submission_id": str(api.issue(admin)),
        "generation": str(before.generation),
        "version": moved_sync.finances.opening_version,
        "amount_kopecks": -1025,
    }
    assert (
        api.client.post(
            "/finance/opening-balance", headers=headers(member), json=opening
        ).status_code
        == 403
    )
    accepted = api.client.post("/finance/opening-balance", headers=headers(admin), json=opening)
    assert accepted.status_code == 200
    assert (
        api.client.post("/finance/opening-balance", headers=headers(admin), json=opening).json()
        == accepted.json()
    )
    removal = {
        "submission_id": str(api.issue(admin)),
        "generation": str(before.generation),
        "version": 2,
    }
    assert (
        api.client.post(f"{path}/delete", headers=headers(admin), json=removal).status_code == 200
    )
    assert (
        api.client.post(f"{path}/delete", headers=headers(admin), json=removal).status_code == 200
    )
    assert (
        api.client.post(
            "/categories/mutations", headers=headers(admin), json=category_delete
        ).status_code
        == 200
    )
    after = finances(member, [])
    assert after.finances is not None
    assert after.finances.opening_kopecks == -1025
    assert after.finances.accounting_starts_on == before.finances.accounting_starts_on
    assert int(after.finances.current_kopecks) == starting - original_opening - 1025

    generation = uuid4()

    async def switch_generation() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    update(PurchaseSyncState)
                    .where(PurchaseSyncState.home_id == before.home_id)
                    .values(generation=generation)
                )
        finally:
            await engine.dispose()

    run(switch_generation())
    restored = finances(member, [])
    assert restored.generation == generation

    # The action and its receipt survived the simulated restore. The original UUID still
    # confirms it, even though the income and category were subsequently removed.
    replay = api.client.post("/finance/incomes", headers=headers(member), json=request)
    assert replay.status_code == 201
    assert replay.json() == create.json()
    opening_replay = api.client.post(
        "/finance/opening-balance", headers=headers(admin), json=opening
    )
    assert opening_replay.status_code == 200
    assert opening_replay.json() == accepted.json()

    changed_replay = api.client.post(
        "/finance/incomes", headers=headers(member), json=dict(request, amount_kopecks=10011)
    )
    assert changed_replay.json() == {"code": "purchase_result_unavailable"}
    old_unapplied = api.client.post(
        "/finance/incomes",
        headers=headers(member),
        json=dict(request, submission_id=str(api.issue(member))),
    )
    assert old_unapplied.json() == {"code": "finance_version_conflict"}
    assert finances(member, []).revision == restored.revision


@pytest.mark.parametrize(
    ("operation", "delete_first"),
    [
        ("create", False),
        ("create", True),
        ("edit", False),
        ("edit", True),
        ("income_version", False),
        ("opening_version", False),
    ],
)
def test_finance_commands_serialize_on_postgresql(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
    delete_first: bool,
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)
    before = api.client.post("/purchases/sync", headers=headers(admin), json={"income_cursors": []})
    initial = PurchaseSyncResponse.model_validate(before.json())
    assert initial.finances is not None
    opening_version = initial.finances.opening_version
    category_id = api.form(member).categories[0].id

    async def wait_for_blocked_writer(engine: AsyncEngine) -> None:
        async with engine.connect() as observer:
            while True:
                waiting = await observer.scalar(
                    text(
                        "SELECT EXISTS (SELECT FROM pg_stat_activity "
                        "WHERE datname = current_database() "
                        "AND cardinality(pg_blocking_pids(pid)) > 0)"
                    )
                )
                if waiting:
                    return
                await sleep(0.01)

    async def race() -> None:
        engine = build_engine(database)
        try:
            finance = FinanceService(engine, api.clock)
            categories = CategoryService(engine, api.clock)
            purchases = PurchaseService(engine, api.clock)

            async def ticket(token: str) -> FinanceMutation:
                return FinanceMutation(await purchases.issue_submission(token), initial.generation)

            first_ticket = await ticket(member)
            original = None
            if operation in {"edit", "income_version"}:
                original = await finance.save_income(
                    member, await ticket(member), IncomeDraft(100, HOME_TODAY, category_id, None)
                )
            first: Callable[[], Awaitable[int]]
            second: Callable[[], Awaitable[int]]
            expected: type[Exception]

            if operation == "opening_version":
                one, two = await ticket(admin), await ticket(admin)
                first = partial(finance.correct_opening, admin, one, opening_version, -1025)
                second = partial(finance.correct_opening, admin, two, opening_version, -1026)
                expected = FinanceVersionConflictError
            elif operation == "income_version":
                other = await ticket(admin)
                draft = IncomeDraft(200, HOME_TODAY, category_id, None)
                first = partial(
                    finance.save_income, member, first_ticket, draft, income_id=original, version=1
                )
                second = partial(
                    finance.save_income, admin, other, draft, income_id=original, version=1
                )
                expected = FinanceVersionConflictError
            else:
                target = await categories.apply(
                    admin,
                    await purchases.issue_submission(admin),
                    CreateCategory(f"Конкурентный доход {operation} {delete_first}", None),
                )
                delete_ticket = await purchases.issue_submission(admin)
                deletion = ChangeCategory(target, 1, initial.generation, None)
                target_draft = IncomeDraft(200, HOME_TODAY, target, None)

                async def write_income() -> int:
                    return await finance.save_income(
                        member,
                        first_ticket,
                        target_draft,
                        income_id=original,
                        version=1 if original is not None else None,
                    )

                async def delete_category() -> int:
                    return await categories.apply(admin, delete_ticket, deletion)

                first, second = (
                    (delete_category, write_income)
                    if delete_first
                    else (write_income, delete_category)
                )
                expected = CategoryUnavailableError if delete_first else CategoryInUseError

            held, release = Event(), Event()

            async def pause_after_lock(
                session: AsyncSession,
                home_id: int,
                *,
                write: bool = False,
            ) -> PurchaseSyncState:
                state = await lock_purchase_sync_state(session, home_id, write=write)
                if not held.is_set():
                    held.set()
                    await wait_for(release.wait(), timeout=5)
                return state

            async def succeed() -> int:
                return await first()

            async def reject() -> None:
                with pytest.raises(expected):
                    await second()

            monkeypatch.setattr(
                category_service if delete_first else finance_service,
                "lock_purchase_sync_state",
                pause_after_lock,
            )
            async with TaskGroup() as tasks:
                winner = tasks.create_task(succeed())
                await wait_for(held.wait(), timeout=5)
                loser = tasks.create_task(reject())
                try:
                    await wait_for(wait_for_blocked_writer(engine), timeout=5)
                finally:
                    release.set()
                await wait_for(winner, timeout=5)
                await wait_for(loser, timeout=5)
        finally:
            await engine.dispose()

    run(race())


def test_finance_exact_totals_deltas_and_replay_after_access_revocation(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)
    category = api.form(member).categories[0].id

    def exchange(previous: PurchaseSyncResponse | None = None) -> Response:
        cursors = (
            [
                {
                    "home_id": previous.home_id,
                    "generation": str(previous.generation),
                    "month": month.month,
                    "revision": previous.revision,
                }
                for month in previous.months
            ]
            if previous is not None
            else []
        )
        result = api.client.post(
            "/purchases/sync",
            headers=headers(member),
            json={"cursors": cursors, "income_cursors": cursors},
        )
        assert result.status_code == 200, result.json()
        return result

    initial = PurchaseSyncResponse.model_validate(exchange().json())
    assert initial.finances is not None
    before = int(initial.finances.current_kopecks)
    unit = (1 << 63) - 1
    body = {
        "generation": str(initial.generation),
        "amount_kopecks": unit,
        "received_on": HOME_TODAY.isoformat(),
        "category_id": category,
    }
    ids = []
    for _ in range(2):
        saved = api.client.post(
            "/finance/incomes",
            headers=headers(member),
            json=body | {"submission_id": str(api.issue(member))},
        )
        assert saved.status_code == 201, saved.json()
        ids.append(int(saved.json()["id"]))
    full = PurchaseSyncResponse.model_validate(exchange().json())
    assert full.finances is not None
    assert full.finances.current_kopecks == str(before + 2 * unit)
    assert int(full.finances.current_kopecks) > unit

    path = f"/finance/incomes/{ids[0]}"
    edit = body | {
        "submission_id": str(api.issue(member)),
        "amount_kopecks": unit - 1,
        "version": 1,
    }
    assert api.client.post(f"{path}/edit", headers=headers(member), json=edit).status_code == 200
    delta_response = exchange(full)
    delta = PurchaseSyncResponse.model_validate(delta_response.json())
    assert delta.finances is not None
    assert delta.finances.current_kopecks == str(before + 2 * unit - 1)
    assert [income.id for month in delta.finances.months for income in month.incomes] == ids[:1]
    empty_response = exchange(delta)
    empty = PurchaseSyncResponse.model_validate(empty_response.json())
    assert empty.finances is not None
    assert all(
        not month.full and not month.incomes and not month.removed_ids
        for month in empty.finances.months
    )
    assert empty.revision == delta.revision
    assert len(empty_response.content) < len(delta_response.content)

    async def set_active(active: bool) -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    update(Account)
                    .where(Account.normalized_email == DEMO_MEMBER.email)
                    .values(is_active=active)
                )
        finally:
            await engine.dispose()

    run(set_active(False))
    try:
        replay = api.client.post(f"{path}/edit", headers=headers(member), json=edit)
        assert replay.status_code == 403
        assert replay.json() == {"code": "auth_inactive_account"}
        assert api.client.get(path, headers=headers(admin)).json()["version"] == 2
    finally:
        run(set_active(True))

    for income_id, version in zip(ids, (2, 1), strict=True):
        command = {
            "submission_id": str(api.issue(admin)),
            "generation": str(initial.generation),
            "version": version,
        }
        assert (
            api.client.post(
                f"/finance/incomes/{income_id}/delete", headers=headers(admin), json=command
            ).status_code
            == 200
        )


def _sync_with_refunds(
    api: PurchaseTestApi,
    token: str,
    cursor: PurchaseSyncResponse | None = None,
    *,
    requested_range: tuple[str, str] | None = None,
    include_categories: bool = False,
) -> PurchaseSyncResponse:
    positions = (
        [
            dict(
                home_id=cursor.home_id,
                generation=str(cursor.generation),
                revision=cursor.revision,
                month=period.month,
            )
            for period in cursor.months
        ]
        if cursor is not None
        else []
    )
    payload: dict[str, object] = {
        "cursors": positions,
        "income_cursors": positions,
        "refund_cursors": positions,
        "requested_range": dict(zip(("first", "last"), requested_range, strict=True))
        if requested_range is not None
        else None,
    }
    if include_categories:
        payload["categories"] = {
            "cursor": cursor.categories.cursor.model_dump(mode="json")
            if cursor is not None and cursor.categories is not None
            else None
        }
    response = api.client.post("/purchases/sync", headers=headers(token), json=payload)
    assert response.status_code == 200, response.json()
    return PurchaseSyncResponse.model_validate(response.json())


def test_report_range_exchanges_purchases_and_refunds_with_independent_dates(
    purchase_api: PurchaseTestApi,
) -> None:
    api = purchase_api
    admin = api.login(DEMO_ADMIN)
    member = api.login(DEMO_MEMBER)
    outsider = api.login(DEMO_OTHER_ADMIN)
    before = _sync_with_refunds(api, admin)
    category_id = api.form(admin).categories[0].id
    purchase = api.save(
        admin,
        CreatePurchaseRequest(
            submission_id=api.issue(admin),
            name="Покупка отчёта",
            amount_kopecks=10_000,
            purchased_on=date(2026, 1, 20),
            category_id=category_id,
        ),
    )
    response = api.client.post(
        f"/finance/purchases/{purchase.id}/refunds",
        headers=headers(admin),
        json={
            "amount_kopecks": 10_000,
            "received_on": "2026-02-05",
            "generation": str(before.generation),
            "version": 1,
            "submission_id": str(api.issue(admin)),
        },
    )
    assert response.status_code == 201, response.json()
    refund_id = response.json()["id"]

    requested = ("2026-01", "2026-12")
    report = _sync_with_refunds(api, member, requested_range=requested)
    assert report.time_zone == "Asia/Irkutsk"
    months = {month.month: month for month in report.months}
    assert months.keys() == {f"2026-{month:02d}" for month in range(1, 12)}
    assert [item.id for item in months["2026-01"].purchases] == [purchase.id]
    assert months["2026-03"].full and not months["2026-03"].purchases
    assert report.finances is not None and report.finances.refund_months is not None
    refund_months = {month.month: month for month in report.finances.refund_months}
    assert refund_months.keys() == months.keys()
    (refund,) = refund_months["2026-02"].refunds
    assert (refund.id, refund.purchase_id, refund.category_id) == (
        refund_id,
        purchase.id,
        category_id,
    )
    assert not refund_months["2026-01"].refunds

    repeat = _sync_with_refunds(api, member, report, requested_range=requested)
    assert repeat.revision == report.revision
    assert all(
        not month.full and not month.purchases and not month.removed_ids for month in repeat.months
    )
    assert repeat.finances is not None and repeat.finances.refund_months is not None
    assert all(
        not month.full and not month.refunds and not month.removed_ids
        for month in repeat.finances.refund_months
    )
    outside = _sync_with_refunds(api, outsider, report, requested_range=requested)
    assert outside.home_id != report.home_id
    assert all(item.id != purchase.id for month in outside.months for item in month.purchases)
    assert outside.finances is not None and outside.finances.refund_months is not None
    assert all(
        item.id != refund_id for month in outside.finances.refund_months for item in month.refunds
    )
    invalid = api.client.post(
        "/purchases/sync",
        headers=headers(member),
        json={"requested_range": {"first": "2026-02", "last": "2026-01"}},
    )
    assert invalid.status_code == 422
    assert "2026-01" not in {month.month for month in _sync_with_refunds(api, member).months}


def test_joint_exchange_moves_a_purchase_and_refund_with_category_removal(
    purchase_api: PurchaseTestApi,
) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )

    def mutate_category(**fields: str | int) -> Response:
        return api.client.post(
            "/categories/mutations",
            headers=headers(admin),
            json={"submission_id": str(api.issue(admin)), **fields},
        )

    created = mutate_category(action="create", name="Старая категория отчёта")
    assert created.status_code == 200, created.json()
    old_category = MutationResponse.model_validate(created.json()).id
    new_category = api.form(admin).categories[0].id
    assert new_category != old_category
    purchase = api.save(
        admin,
        CreatePurchaseRequest(
            submission_id=api.issue(admin),
            name="Расход с изменившейся категорией",
            amount_kopecks=1_000,
            purchased_on=HOME_TODAY - timedelta(days=31),
            category_id=old_category,
        ),
    )
    before_refund = _sync_with_refunds(api, admin)
    assert before_refund.categories is None
    created_refund = api.client.post(
        f"/finance/purchases/{purchase.id}/refunds",
        headers=headers(admin),
        json={
            "submission_id": str(api.issue(admin)),
            "generation": str(before_refund.generation),
            "version": 1,
            "amount_kopecks": 300,
            "received_on": HOME_TODAY.isoformat(),
        },
    )
    assert created_refund.status_code == 201, created_refund.json()
    refund_id = created_refund.json()["id"]
    old = _sync_with_refunds(api, member, include_categories=True)
    assert old.categories is not None and old.categories.full
    assert old.categories.cursor.revision == old.revision
    assert old_category in {row.id for row in old.categories.categories}
    assert (
        next(
            row.category.id
            for bucket in old.months
            for row in bucket.purchases
            if row.id == purchase.id
        )
        == old_category
    )

    assert purchase.purchased_on is not None
    edit = EditPurchaseRequest(
        submission_id=api.issue(admin),
        generation=old.generation,
        expected_version=2,
        name=purchase.name,
        amount_kopecks=1_000,
        purchased_on=purchase.purchased_on,
        category_id=new_category,
    )
    edited = api.client.post(
        f"/purchases/{purchase.id}/edit",
        headers=headers(admin),
        json=edit.model_dump(mode="json"),
    )
    assert edited.status_code == 200, edited.json()
    deleted = mutate_category(
        action="delete", id=old_category, version=1, generation=str(old.generation)
    )
    assert deleted.status_code == 200, deleted.json()

    delta = _sync_with_refunds(api, member, old, include_categories=True)
    assert delta.categories is not None and not delta.categories.full
    assert (
        delta.categories.cursor.home_id,
        delta.categories.cursor.generation,
        delta.categories.cursor.revision,
    ) == (delta.home_id, delta.generation, delta.revision)
    assert delta.categories.removed_ids == [old_category]
    assert [row.category.id for bucket in delta.months for row in bucket.purchases] == [
        new_category
    ]
    assert delta.finances is not None and delta.finances.refund_months is not None
    assert [
        (row.id, row.category_id)
        for bucket in delta.finances.refund_months
        for row in bucket.refunds
    ] == [(refund_id, new_category)]

    repeat = _sync_with_refunds(api, member, delta, include_categories=True)
    assert repeat.categories is not None and not repeat.categories.full
    assert repeat.categories.cursor == delta.categories.cursor
    assert not repeat.categories.categories and not repeat.categories.removed_ids
    outside = _sync_with_refunds(api, other, delta, include_categories=True)
    assert outside.categories is not None and outside.categories.full
    assert outside.categories.cursor.home_id == outside.home_id != delta.home_id
    assert new_category not in {row.id for row in outside.categories.categories}


def test_refund_bounds_rights_finances_and_sync(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin, member, outsider = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )

    other_home = _sync_with_refunds(api, outsider)
    outsider_generation = str(other_home.generation)
    before = _sync_with_refunds(api, admin)
    assert before.finances is not None
    beginning = int(before.finances.current_kopecks)
    form = api.form(member)
    bought_on = date(2026, 10, 31)
    purchase_request = CreatePurchaseRequest(
        submission_id=api.issue(member),
        name="Покупка для возврата",
        amount_kopecks=40040,
        purchased_on=bought_on,
        category_id=form.categories[0].id,
        recipient_id=None,
        comment=None,
    )
    purchase = api.save(member, purchase_request)
    generation = str(before.generation)
    path = f"/finance/purchases/{purchase.id}/refunds"
    purchase_path = f"/purchases/{purchase.id}"
    draft = dict(
        amount_kopecks=15015,
        received_on=HOME_TODAY.isoformat(),
        generation=generation,
        version=1,
        submission_id=str(api.issue(member)),
    )
    for changes in (
        {"amount_kopecks": 0},
        {"amount_kopecks": 40041},
        {"received_on": "2026-10-30"},
        {"received_on": "2026-12-01"},
    ):
        rejected = api.client.post(path, headers=headers(member), json=draft | changes)
        assert rejected.status_code == 422, rejected.json()
    assert (
        api.client.post(
            path,
            headers=headers(outsider),
            json=draft
            | {"submission_id": str(api.issue(outsider)), "generation": outsider_generation},
        ).status_code
        == 404
    )
    accepted = api.client.post(path, headers=headers(member), json=draft)
    assert accepted.status_code == 201, accepted.json()
    refund_id = accepted.json()["id"]
    assert api.save(member, purchase_request).refund_id == refund_id
    repeated_confirm = {
        "submission_id": str(api.issue(admin)),
        "expected_generation": generation,
        "expected_version": 1,
        "purchased_on": bought_on.isoformat(),
        "amount_kopecks": 40040,
    }
    for already_purchased in (True, False):
        result = api.client.post(
            f"{purchase_path}/confirm", headers=headers(admin), json=repeated_confirm
        )
        assert result.status_code == 200, result.json()
        body = result.json()
        assert body["already_purchased"] is already_purchased
        assert body["details"]["purchase"]["refund_id"] == refund_id
        assert body["details"]["can_delete"] is False

    assert api.client.post(path, headers=headers(member), json=draft).json() == {"id": refund_id}
    assert api.client.post(
        path, headers=headers(member), json=draft | {"received_on": bought_on.isoformat()}
    ).json() == {"code": "purchase_result_unavailable"}
    assert (
        api.client.post(
            path,
            headers=headers(member),
            json=draft | {"submission_id": str(api.issue(member)), "version": 2},
        ).status_code
        == 409
    )

    async def assert_cross_home_link_is_rejected() -> None:
        engine = build_engine(database)
        try:
            with pytest.raises(IntegrityError, match="fk_refunds_home_purchase"):
                async with engine.begin() as connection:
                    await connection.execute(
                        insert(Refund).values(
                            home_id=other_home.home_id,
                            purchase_id=purchase.id,
                            amount_kopecks=1,
                            received_on=HOME_TODAY,
                        )
                    )
        finally:
            await engine.dispose()

    run(assert_cross_home_link_is_rejected())
    refund_path = f"{path}/{refund_id}"
    assert (
        api.client.get(
            refund_path, headers=headers(outsider), params={"generation": outsider_generation}
        ).status_code
        == 404
    )
    delta = _sync_with_refunds(api, admin, before)
    assert delta.finances is not None and delta.finances.refund_months is not None
    assert int(delta.finances.current_kopecks) == beginning - 40040 + 15015
    assert [refund.id for bucket in delta.finances.refund_months for refund in bucket.refunds] == [
        refund_id
    ]
    assert synced_month(delta, "2026-10").purchases[0].refund_id == refund_id
    assert api.client.get(purchase_path, headers=headers(admin)).json()["can_delete"] is False

    command = {"generation": generation, "version": 1, "submission_id": str(api.issue(member))}
    assert (
        api.client.post(f"{refund_path}/delete", headers=headers(member), json=command).status_code
        == 403
    )
    edited = api.client.post(
        f"{refund_path}/edit",
        headers=headers(member),
        json=command | {"amount_kopecks": 40040, "received_on": bought_on.isoformat()},
    )
    assert edited.status_code == 200, edited.json()
    moved = _sync_with_refunds(api, admin, delta)
    assert moved.finances is not None and moved.finances.refund_months is not None
    assert int(moved.finances.current_kopecks) == beginning
    affected = {month.month: month for month in moved.finances.refund_months}
    assert affected["2026-11"].removed_ids == [refund_id]
    assert affected["2026-10"].refunds[0].received_on == bought_on

    purchase_command = {
        "expected_generation": generation,
        "expected_version": 2,
        "submission_id": str(api.issue(admin)),
    }
    assert (
        api.client.post(
            f"{purchase_path}/unconfirm", headers=headers(admin), json=purchase_command
        ).status_code
        == 409
    )
    assert (
        api.client.post(
            f"{purchase_path}/delete", headers=headers(admin), json=purchase_command
        ).status_code
        == 403
    )
    purchase_edit = purchase_command | {
        "name": "Исправленная покупка",
        "amount_kopecks": 40040,
        "purchased_on": bought_on.isoformat(),
        "category_id": form.categories[0].id,
        "recipient_id": form.recipients[0].id,
        "comment": None,
    }
    for changes in ({"amount_kopecks": 40039}, {"purchased_on": "2026-11-01"}):
        assert (
            api.client.post(
                f"{purchase_path}/edit", headers=headers(admin), json=purchase_edit | changes
            ).status_code
            == 422
        )
    renamed = api.client.post(f"{purchase_path}/edit", headers=headers(admin), json=purchase_edit)
    assert renamed.status_code == 200, renamed.json()
    renamed_delta = _sync_with_refunds(api, admin, moved)
    assert renamed_delta.finances is not None and renamed_delta.finances.refund_months is not None
    updated = next(
        refund for bucket in renamed_delta.finances.refund_months for refund in bucket.refunds
    )
    assert (updated.id, updated.purchase_name, updated.recipient_id) == (
        refund_id,
        "Исправленная покупка",
        form.recipients[0].id,
    )
    removed = api.client.post(
        f"{refund_path}/delete",
        headers=headers(admin),
        json={"generation": generation, "version": 2, "submission_id": str(api.issue(admin))},
    )
    assert removed.status_code == 200, removed.json()
    latest = _sync_with_refunds(api, admin, renamed_delta)
    assert latest.finances is not None and latest.finances.refund_months is not None
    assert any(bucket.removed_ids == [refund_id] for bucket in latest.finances.refund_months)
    assert int(latest.finances.current_kopecks) == beginning - 40040
    assert api.client.get(purchase_path, headers=headers(admin)).json()["can_delete"] is True
    steady = _sync_with_refunds(api, admin, latest)
    assert steady.finances is not None and steady.finances.refund_months is not None
    assert steady.revision == latest.revision
    assert all(
        not bucket.full and not bucket.refunds and not bucket.removed_ids
        for bucket in steady.finances.refund_months
    )


@pytest.mark.parametrize(
    ("operation", "refund_first"),
    [("create", True)]
    + [
        (operation, refund_first)
        for operation in ("edit", "move", "delete", "unconfirm")
        for refund_first in (True, False)
    ],
)
def test_refund_serializes_with_purchase_writes(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
    refund_first: bool,
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)
    category = api.form(admin).categories[0].id
    generation = api.sync(admin).generation
    purchase_day = HOME_TODAY - timedelta(days=2)
    purchase = api.save(
        admin,
        CreatePurchaseRequest(
            submission_id=api.issue(admin),
            name=f"Возврат и правка: {operation}, {refund_first}",
            amount_kopecks=200,
            purchased_on=purchase_day,
            category_id=category,
            recipient_id=None,
            comment=None,
        ),
    )
    refund_ticket = FinanceMutation(api.issue(member), generation)
    another_ticket = FinanceMutation(api.issue(admin), generation)
    edit_ticket = api.issue(admin)

    async def race() -> None:
        engine = build_engine(database)
        service = FinanceService(engine, api.clock)
        purchases = PurchaseService(engine, api.clock)

        async def create() -> int:
            return await service.save_refund(
                member,
                refund_ticket,
                purchase.id,
                1,
                RefundDraft(150, HOME_TODAY - timedelta(days=1)),
            )

        async def duplicate() -> int:
            return await service.save_refund(
                admin,
                another_ticket,
                purchase.id,
                1,
                RefundDraft(150, HOME_TODAY - timedelta(days=1)),
            )

        async def change_purchase() -> None:
            if operation == "delete":
                await purchases.delete(
                    admin, purchase.id, edit_ticket, 1, expected_generation=generation
                )
            elif operation == "unconfirm":
                await purchases.transition(
                    admin, purchase.id, edit_ticket, 1, generation, confirmation=None
                )
            else:
                draft = (
                    PurchaseDraft(purchase.name, 100, purchase_day, category, None, None)
                    if operation == "edit"
                    else PurchaseDraft(purchase.name, 200, HOME_TODAY, category, None, None)
                )
                await purchases.edit(
                    admin, purchase.id, edit_ticket, 1, draft, expected_generation=generation
                )

        first: Callable[[], Awaitable[object]]
        second: Callable[[], Awaitable[object]]
        expected: type[Exception]
        if operation == "create":
            first, second, expected = create, duplicate, FinanceVersionConflictError
        elif refund_first:
            first, second, expected = create, change_purchase, PurchaseVersionConflictError
        else:
            first, second = change_purchase, create
            expected = (
                PurchaseNotFoundError if operation == "delete" else FinanceVersionConflictError
            )

        try:
            await _assert_serialized_writes(
                engine, monkeypatch, refund_first, first, second, expected
            )
        finally:
            await engine.dispose()

    run(race())


async def _assert_serialized_writes(
    engine: AsyncEngine,
    monkeypatch: pytest.MonkeyPatch,
    finance_first: bool,
    first: Callable[[], Awaitable[object]],
    second: Callable[[], Awaitable[object]],
    expected_error: type[Exception],
) -> object:
    held, release = Event(), Event()
    blocking_pid: int | None = None

    async def pause_after_lock(
        session: AsyncSession, home_id: int, *, write: bool = False
    ) -> PurchaseSyncState:
        nonlocal blocking_pid
        state = await lock_purchase_sync_state(session, home_id, write=write)
        if blocking_pid is None:
            blocking_pid = await session.scalar(text("SELECT pg_backend_pid()"))
            held.set()
            await wait_for(release.wait(), timeout=5)
        return state

    async def wait_for_blocked_writer() -> None:
        async with engine.connect() as observer:
            while not await observer.scalar(
                text(
                    "SELECT EXISTS (SELECT FROM pg_stat_activity "
                    "WHERE datname = current_database() AND :pid = ANY(pg_blocking_pids(pid)))"
                ),
                {"pid": blocking_pid},
            ):
                await sleep(0.01)

    async def succeed() -> object:
        return await first()

    async def reject() -> None:
        with pytest.raises(expected_error):
            await second()

    with monkeypatch.context() as patch:
        patch.setattr(
            finance_service if finance_first else purchase_service,
            "lock_purchase_sync_state",
            pause_after_lock,
        )
        async with TaskGroup() as tasks:
            winner = tasks.create_task(succeed())
            await wait_for(held.wait(), timeout=5)
            tasks.create_task(reject())
            try:
                await wait_for(wait_for_blocked_writer(), timeout=5)
            finally:
                release.set()
            await wait_for(winner, timeout=5)
        return winner.result()


@pytest.mark.parametrize("operation", ["price", "date", "edit", "delete"])
@pytest.mark.parametrize("refund_first", [True, False])
def test_existing_refund_serializes_with_incompatible_writes(
    purchase_api: PurchaseTestApi,
    database: Settings,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
    refund_first: bool,
) -> None:
    api = purchase_api
    admin, member = api.login(DEMO_ADMIN), api.login(DEMO_MEMBER)
    category = api.form(admin).categories[0].id
    bought_on = date(2026, 10, 30)
    earlier_refund_date = date(2026, 10, 31)
    later_purchase_date = date(2026, 11, 1)
    initial = _sync_with_refunds(api, admin)
    assert initial.finances is not None
    generation = initial.generation
    purchase_price, changed_price = 100000, 50000
    original_amount, edited_amount, competing_amount = 30000, 80000, 60000
    purchase = api.save(
        admin,
        CreatePurchaseRequest(
            submission_id=api.issue(admin),
            name=f"Правка возврата: {operation}, {refund_first}",
            amount_kopecks=purchase_price,
            purchased_on=bought_on,
            category_id=category,
            recipient_id=None,
            comment=None,
        ),
    )
    created = api.client.post(
        f"/finance/purchases/{purchase.id}/refunds",
        headers=headers(member),
        json={
            "submission_id": str(api.issue(member)),
            "generation": str(generation),
            "version": 1,
            "amount_kopecks": original_amount,
            "received_on": HOME_TODAY.isoformat(),
        },
    )
    assert created.status_code == 201, created.json()
    refund_id = int(created.json()["id"])
    before = _sync_with_refunds(api, admin)
    edit_ticket = FinanceMutation(api.issue(member), generation)
    competing_ticket = FinanceMutation(api.issue(admin), generation)
    edit_date = earlier_refund_date if operation in {"date", "delete"} else HOME_TODAY
    purchase_edit = PurchaseDraft(
        purchase.name,
        changed_price if operation == "price" else purchase_price,
        later_purchase_date if operation == "date" else bought_on,
        category,
        None,
        None,
    )

    expected_price = purchase_price
    expected_date = bought_on
    expected_purchase_version = 2
    expected_refund: tuple[int, int, date, int] | None
    if refund_first:
        expected_refund = (refund_id, edited_amount, edit_date, 2)
    elif operation == "edit":
        expected_refund = (refund_id, competing_amount, HOME_TODAY, 2)
    elif operation == "delete":
        expected_refund = None
        expected_purchase_version = 3
    else:
        expected_refund = (refund_id, original_amount, HOME_TODAY, 1)
        expected_price = changed_price if operation == "price" else purchase_price
        expected_date = later_purchase_date if operation == "date" else bought_on
        expected_purchase_version = 3

    async def race() -> None:
        engine = build_engine(database)
        finances = FinanceService(engine, api.clock)
        purchases = PurchaseService(engine, api.clock)

        async def edit_refund() -> int:
            return await finances.save_refund(
                member,
                edit_ticket,
                purchase.id,
                1,
                RefundDraft(edited_amount, edit_date),
                refund_id=refund_id,
            )

        async def compete() -> object:
            if operation in {"price", "date"}:
                return await purchases.edit(
                    admin,
                    purchase.id,
                    competing_ticket.submission_id,
                    2,
                    purchase_edit,
                    expected_generation=generation,
                )
            draft = RefundDraft(competing_amount, HOME_TODAY) if operation == "edit" else None
            return await finances.save_refund(
                admin, competing_ticket, purchase.id, 1, draft, refund_id=refund_id
            )

        errors: dict[str, type[Exception]] = {
            "price": RefundAmountError,
            "date": DateOutOfRangeError,
            "edit": FinanceVersionConflictError,
            "delete": FinanceVersionConflictError if refund_first else PurchaseNotFoundError,
        }
        first, second = (edit_refund, compete) if refund_first else (compete, edit_refund)
        try:
            winner = await _assert_serialized_writes(
                engine,
                monkeypatch,
                refund_first or operation in {"edit", "delete"},
                first,
                second,
                errors[operation],
            )
            assert await first() == winner

            async with engine.connect() as connection:
                actual_purchase = (
                    await connection.execute(
                        select(
                            Purchase.amount_kopecks, Purchase.purchased_on, Purchase.version
                        ).where(Purchase.id == purchase.id)
                    )
                ).one()
                actual_refunds = (
                    await connection.execute(
                        select(
                            Refund.id, Refund.amount_kopecks, Refund.received_on, Refund.version
                        ).where(Refund.purchase_id == purchase.id)
                    )
                ).all()
            assert tuple(actual_purchase) == (
                expected_price,
                expected_date,
                expected_purchase_version,
            )
            assert list(map(tuple, actual_refunds)) == (
                [expected_refund] if expected_refund else []
            )
        finally:
            await engine.dispose()

    run(race())

    delta, full = _sync_with_refunds(api, admin, before), _sync_with_refunds(api, admin)
    assert delta.revision == full.revision == before.revision + 1
    assert delta.finances is not None and delta.finances.refund_months is not None
    assert full.finances is not None and full.finances.refund_months is not None
    amount = expected_refund[1] if expected_refund else 0
    assert (
        int(delta.finances.current_kopecks)
        == int(initial.finances.current_kopecks) - expected_price + amount
    )
    assert delta.finances.current_kopecks == full.finances.current_kopecks
    full_refunds = [
        r for period in full.finances.refund_months for r in period.refunds if r.id == refund_id
    ]
    assert [r.amount_kopecks for r in full_refunds] == ([amount] if expected_refund else [])
    delta_refunds = [
        r for period in delta.finances.refund_months for r in period.refunds if r.id == refund_id
    ]
    assert delta_refunds == full_refunds
    removed_from = [
        period.month for period in delta.finances.refund_months if refund_id in period.removed_ids
    ]
    moved = refund_first and edit_date != HOME_TODAY
    assert removed_from == (["2026-11"] if moved or expected_refund is None else [])
    purchases = [p for period in full.months for p in period.purchases if p.id == purchase.id]
    assert len(purchases) == 1
    assert purchases[0].refund_id == (refund_id if expected_refund else None)


def test_linked_purchases_are_atomic_and_survive_repeat_removal(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    admin, member, other = (
        api.login(account) for account in (DEMO_ADMIN, DEMO_MEMBER, DEMO_OTHER_ADMIN)
    )
    initial = api.sync(member)
    generation = str(initial.generation)
    category = api.form(member).categories[0].id

    def task(token: str, *, recurring: bool = False) -> int:
        body = {
            "submission_id": str(api.issue(token)),
            "generation": str(api.sync(token).generation),
            "name": "Проверка связи",
            "planned_on": "2026-12-01",
        }
        response = api.client.post(
            "/tasks/recurring/create" if recurring else "/tasks",
            headers=headers(token),
            json=body | ({"repeat": "one_month"} if recurring else {}),
        )
        assert response.status_code == 201, response.json()
        return int(response.json()["id"])

    def mark(task_id: int, completed: bool, version: int, day: str | None = None) -> None:
        response = api.client.post(
            f"/tasks/{task_id}/recurring/mark",
            headers=headers(member),
            json={
                "submission_id": str(api.issue(member)),
                "generation": generation,
                "version": version,
                "completed": completed,
                "date": day,
            },
        )
        assert response.status_code == 200, response.json()

    def details(purchase: int) -> PurchaseDetailsResponse:
        response = api.client.get(
            f"/purchases/{purchase}?include_plans=true", headers=headers(member)
        )
        assert response.status_code == 200, response.json()
        return PurchaseDetailsResponse.model_validate(response.json())

    def link(target: int, entries: list[tuple[int, int]]) -> dict[str, object]:
        return {
            "submission_id": str(api.issue(member)),
            "generation": generation,
            "task_id": target,
            "attach": True,
            "purchases": [
                {"id": purchase_id, "version": version} for purchase_id, version in entries
            ],
        }

    def apply_links(body: dict[str, object]) -> Response:
        return api.client.post("/purchases/task-links", headers=headers(member), json=body)

    first = task(admin, recurring=True)
    competing = task(admin)
    foreign = task(other)
    mark(first, True, 1, "2026-11-30")
    tasks = api.client.post("/tasks/sync", headers=headers(member), json={}).json()["portions"]
    next_task = next(
        item for group in tasks for item in group["tasks"] if item["planned_on"] == "2026-12-30"
    )
    following = int(next_task["id"])
    assert (
        api.client.get(f"/purchases/by-task/{following}", headers=headers(other)).status_code == 404
    )
    created_body = {
        "task_id": following,
        "generation": generation,
        "purchase": {
            "submission_id": str(api.issue(member)),
            "name": "Связанный расход",
            "category_id": category,
            "purchased_on": str(HOME_TODAY),
            "amount_kopecks": 12345,
        },
    }
    created = api.client.post("/purchases/linked", headers=headers(member), json=created_body)
    assert created.status_code == 200, created.json()
    purchase = PurchaseResponse.model_validate(created.json())
    assert purchase.task_id == following
    assert (
        api.client.post("/purchases/linked", headers=headers(member), json=created_body).json()
        == created.json()
    )
    assert len([item for item in api.items(member) if item.id == purchase.id]) == 1

    free = api.save(
        member,
        CreatePurchaseRequest(
            submission_id=api.issue(member),
            name="Обычный расход",
            category_id=category,
            purchased_on=HOME_TODAY,
            amount_kopecks=100,
        ),
    )
    spare = api.save(
        member,
        CreatePurchaseRequest(
            submission_id=api.issue(member),
            name="Ещё один расход",
            category_id=category,
            purchased_on=HOME_TODAY,
            amount_kopecks=200,
        ),
    )
    assert apply_links(link(foreign, [(free.id, 1)])).status_code == 404
    assert apply_links(link(following, [(free.id, 1), (purchase.id, 1)])).status_code == 409
    assert details(free.id).purchase.task_id is None
    request = link(following, [(free.id, 1), (spare.id, 1)])
    candidate = link(competing, [(free.id, 1)])
    with ThreadPoolExecutor(max_workers=2) as pool:
        outcomes = list(pool.map(apply_links, [request, candidate]))
    assert sorted(result.status_code for result in outcomes) == [200, 409]
    if outcomes[0].status_code == 200:
        assert apply_links(request).status_code == 200
        assert details(spare.id).purchase.task_id == following
    else:
        assert details(spare.id).purchase.task_id is None
    assert details(free.id).version == 2

    async def attempt_cross_home_link() -> None:
        engine = build_engine(database)
        try:
            with pytest.raises(IntegrityError, match="fk_purchases_home_task"):
                async with engine.begin() as connection:
                    await connection.execute(
                        update(Purchase).where(Purchase.id == purchase.id).values(task_id=foreign)
                    )
        finally:
            await engine.dispose()

    run(attempt_cross_home_link())
    mark(first, True, 2, "2026-11-29")
    assert details(purchase.id).purchase.task_id == following
    if outcomes[0].status_code == 200:
        unlink = link(following, [(spare.id, 2)]) | {"attach": False}
        assert apply_links(unlink).status_code == 200
        assert apply_links(unlink).status_code == 200
        assert details(spare.id).version == 3
        assert details(spare.id).purchase.task_id is None
    mark(first, False, 3)
    assert (
        api.client.get(f"/purchases/by-task/{following}", headers=headers(member)).status_code
        == 404
    )
    saved = details(purchase.id)
    assert saved.purchase.task_id is None
    assert saved.purchase.amount_kopecks == purchase.amount_kopecks
    assert saved.version == 2
    changed = synced_month(api.sync(member, initial), "2026-11")
    assert next(item for item in changed.purchases if item.id == purchase.id).task_id is None

    def delete_task(task_id: int, token: str) -> Response:
        return api.client.post(
            f"/tasks/{task_id}/delete",
            headers=headers(token),
            json={"submission_id": str(api.issue(token)), "generation": generation, "version": 1},
        )

    def delete_purchase(purchase: PurchaseResponse, version: int) -> Response:
        return api.client.post(
            f"/purchases/{purchase.id}/delete?include_plans=true",
            headers=headers(admin),
            json={
                "submission_id": str(api.issue(admin)),
                "expected_generation": generation,
                "expected_version": version,
            },
        )

    removed_task = task(admin)
    assert delete_task(removed_task, admin).status_code == 200
    assert apply_links(link(removed_task, [(purchase.id, saved.version)])).status_code == 404

    remaining_task = task(admin)
    assert apply_links(link(remaining_task, [(purchase.id, saved.version)])).status_code == 200
    assert delete_task(remaining_task, member).status_code == 403
    assert delete_purchase(purchase, saved.version).status_code == 409
    assert delete_task(remaining_task, admin).status_code == 200
    detached = details(purchase.id)
    assert detached.purchase.task_id is None and detached.purchase.amount_kopecks == 12345
    assert delete_purchase(purchase, detached.version).status_code == 200
    assert apply_links(link(competing, [(purchase.id, detached.version)])).status_code == 404


def test_task_link_exchange_tracks_archived_rows_and_choice_pages(
    purchase_api: PurchaseTestApi, database: Settings
) -> None:
    api = purchase_api
    token = api.login(DEMO_ADMIN)
    initial = api.sync(token)
    generation = str(initial.generation)
    category_id = api.form(token).categories[0].id
    task = api.client.post(
        "/tasks",
        headers=headers(token),
        json={
            "submission_id": str(api.issue(token)),
            "generation": generation,
            "name": "Архивное дело",
        },
    )
    assert task.status_code == 201, task.json()
    task_id = task.json()["id"]
    route = f"/purchases/by-task/{task_id}"
    created = api.client.post(
        "/purchases/linked",
        headers=headers(token),
        json={
            "task_id": task_id,
            "generation": generation,
            "purchase": {
                "submission_id": str(api.issue(token)),
                "name": "Архивная покупка",
                "category_id": category_id,
                "purchased_on": str(DEMO_ACCOUNTING_START),
                "amount_kopecks": 100,
            },
        },
    )
    assert created.status_code == 200, created.json()
    purchase_id = created.json()["id"]
    get = api.client.get(route, headers=headers(token))
    assert get.status_code == 200, get.json()
    original = get.json()
    assert [purchase["id"] for purchase in original["purchases"]] == [purchase_id]
    unchanged = api.client.get(
        route, headers=headers(token), params={"known_digest": original["digest"]}
    )
    assert unchanged.status_code == 200
    assert unchanged.json()["unchanged"] and unchanged.json()["purchases"] == []

    def sync(digest: str | None) -> PurchaseSyncResponse:
        response = api.client.post(
            "/purchases/sync",
            headers=headers(token),
            json={"task_links": [{"task_id": task_id, "digest": digest}]},
        )
        assert response.status_code == 200, response.json()
        assert all(month["month"] != "2025-01" for month in response.json()["months"])
        return PurchaseSyncResponse.model_validate(response.json())

    assert sync(original["digest"]).task_links == []
    unlink = api.client.post(
        "/purchases/task-links",
        headers=headers(token),
        json={
            "task_id": task_id,
            "generation": generation,
            "submission_id": str(api.issue(token)),
            "attach": False,
            "purchases": [{"id": purchase_id, "version": 1}],
        },
    )
    assert unlink.status_code == 200
    changes = sync(original["digest"]).task_links
    assert changes is not None
    (new_snapshot,) = changes
    assert new_snapshot.task_id == task_id and new_snapshot.purchases == []
    assert new_snapshot.task_name == "Архивное дело" and new_snapshot.digest != original["digest"]
    assert sync(new_snapshot.digest).task_links == []

    async def seed_choices() -> None:
        engine = build_engine(database)
        try:
            async with engine.begin() as connection:
                await connection.execute(
                    insert(Purchase),
                    [
                        {
                            "home_id": initial.home_id,
                            "name": f"Строка выбора {index}",
                            "status": PurchaseStatus.PLANNED,
                            "category_id": category_id,
                        }
                        for index in range(41)
                    ],
                )
        finally:
            await engine.dispose()

    run(seed_choices())
    first = api.client.get(
        f"{route}/choices", params={"after": purchase_id}, headers=headers(token)
    )
    assert first.status_code == 200, first.json()
    data = first.json()
    assert len(data["choices"]) == 40
    assert data["next_after"] == data["choices"][-1]["purchase"]["id"]
    second = api.client.get(
        f"{route}/choices", params={"after": data["next_after"]}, headers=headers(token)
    )
    assert second.status_code == 200, second.json()
    assert len(second.json()["choices"]) == 1 and second.json()["next_after"] is None
