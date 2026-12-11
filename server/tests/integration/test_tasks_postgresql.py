from asyncio import run
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, date, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from httpx2 import Response
from sqlalchemy import select, update
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import async_sessionmaker

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.errors import ErrorCode
from rutina.features.auth.credentials import hash_password
from rutina.features.auth.models import Account
from rutina.features.auth.types import AccountRole
from rutina.features.homes.router import FamilyCardResponse
from rutina.features.homes.service import HomeService
from rutina.features.tasks.models import Task
from rutina.features.tasks.router import PortionView, SyncView, TaskResult, TaskView
from rutina.features.tasks.types import PENDING_SCOPE, TaskPriority, TaskRepeat
from rutina.main import create_app

pytestmark = pytest.mark.integration
NOW = datetime(2026, 12, 3, 16, 1, tzinfo=UTC)
PASSWORD = "Fictional tasks test password"


def portion(group: SyncView, scope: str) -> PortionView:
    return next(p for p in group.portions if p.scope == scope)


def test_task_permissions_receipts_and_period_movements(database: Settings) -> None:
    unique = uuid4().hex
    admin_email, member_email, other_email = [
        f"{role}-{unique}@example.test" for role in ("admin", "member", "other")
    ]

    async def prepare() -> int:
        engine = build_engine(database)
        try:
            service = HomeService(engine, lambda: NOW)
            home = await service.create_home("Asia/Irkutsk", admin_email, "Администратор", PASSWORD)
            await service.create_home("UTC", other_email, "Другой дом", PASSWORD)
            async with async_sessionmaker(engine).begin() as session:
                member = Account(
                    home_id=home,
                    normalized_email=member_email,
                    password_hash=hash_password(PASSWORD),
                    role=AccountRole.MEMBER,
                    is_active=True,
                )
                session.add(member)
                await session.flush()
                return member.id
        finally:
            await engine.dispose()

    member_id = run(prepare())
    with TestClient(create_app(database, clock=lambda: NOW)) as client:

        def login(email: str) -> dict[str, str]:
            result = client.post("/auth/login", json={"email": email, "password": PASSWORD})
            assert result.status_code == 200
            return {"Authorization": f"Bearer {result.json()['token']}"}

        def issue(headers: dict[str, str]) -> str:
            result = client.post("/purchases/submissions", headers=headers)
            assert result.status_code == 201, result.json()
            return str(result.json()["submission_id"])

        def sync(
            headers: dict[str, str], previous: SyncView | None = None, archive: str | None = None
        ) -> SyncView:
            body = {
                "archive_month": archive,
                "generation": str(previous.generation) if previous is not None else None,
                "cursors": [
                    {"scope": p.scope, "revision": previous.revision} for p in previous.portions
                ]
                if previous is not None
                else [],
            }
            result = client.post("/tasks/sync", headers=headers, json=body)
            assert result.status_code == 200, result.json()
            return SyncView.model_validate(result.json())

        def add_card(headers: dict[str, str]) -> int:
            response = client.post(
                "/home/family",
                headers=headers,
                json={"request_id": str(uuid4()), "name": "Тестовая карточка", "kind": "person"},
            )
            assert response.status_code == 200, response.json()
            return FamilyCardResponse.model_validate(response.json()).id

        admin, member, other = login(admin_email), login(member_email), login(other_email)
        assert client.post("/tasks/sync", headers=member, json={}).json() == {
            "code": ErrorCode.PURCHASE_HOME_NOT_CONFIGURED
        }
        for headers in (admin, other):
            assert (
                client.put(
                    "/home/setup", headers=headers, json={"opening_balance_kopecks": 0}
                ).status_code
                == 200
            )

        card = add_card(admin)
        other_card = add_card(other)
        initial = sync(admin)
        assert initial.today == date(2026, 12, 4)
        assert len(initial.portions) == 4 and all(
            p.snapshot and not p.tasks for p in initial.portions
        )
        generation = str(initial.generation)
        create = {
            "submission_id": issue(admin),
            "generation": generation,
            "name": "Дело без даты",
            "recipient_id": card,
        }
        assert client.post(
            "/tasks", headers=admin, json={**create, "recipient_id": other_card}
        ).json() == {
            "code": ErrorCode.TASK_RECIPIENT_UNAVAILABLE,
        }
        assert (
            client.post("/tasks", headers=admin, json={**create, "planned_at": "18:00"}).status_code
            == 422
        )
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(
                pool.map(lambda _: client.post("/tasks", headers=admin, json=create), range(2))
            )
        assert all(result.status_code == 201 for result in results)
        task_id = TaskResult.model_validate(results[0].json()).id
        assert TaskResult.model_validate(results[1].json()).id == task_id
        active = sync(member, initial)
        original = portion(active, PENDING_SCOPE).tasks
        assert len(original) == 1 and original[0].priority == TaskPriority.MINIMAL
        assert original[0].recipient_name == "Тестовая карточка"
        assert all(not p.tasks for p in sync(other).portions)
        assert (
            client.get(
                f"/tasks/{task_id}",
                headers=other,
                params={"generation": str(sync(other).generation)},
            ).status_code
            == 404
        )
        assert client.delete(f"/home/family/{card}", headers=admin).status_code == 409

        edit = {
            "submission_id": issue(member),
            "generation": generation,
            "version": original[0].version,
            "name": "На приём",
            "comment": "Принести документ",
            "planned_on": "2026-12-20",
            "planned_at": "18:00",
            "priority": "high",
            "recipient_id": card,
        }
        assert client.post(f"/tasks/{task_id}/edit", headers=member, json=edit).status_code == 200
        stale = {
            "submission_id": issue(admin),
            "generation": generation,
            "version": original[0].version,
            "completed": True,
        }
        assert client.post(f"/tasks/{task_id}/mark", headers=admin, json=stale).json() == {
            "code": ErrorCode.TASK_VERSION_CONFLICT
        }
        after_edit = sync(member, active)
        edited = portion(after_edit, PENDING_SCOPE).tasks[0]
        assert edited.priority == TaskPriority.HIGH and edited.comment == "Принести документ"
        mark = {**stale, "submission_id": issue(member), "version": edited.version}
        assert client.post(f"/tasks/{task_id}/mark", headers=member, json=mark).status_code == 200
        assert client.delete(f"/home/family/{card}", headers=admin).status_code == 409
        after_mark = sync(admin, after_edit)
        done = portion(after_mark, "2026-12-01").tasks[0]
        assert done.completed_on == after_mark.today
        assert portion(after_mark, PENDING_SCOPE).removed_ids == [task_id]

        backdate = {
            **mark,
            "submission_id": issue(admin),
            "version": done.version,
            "date": "2026-06-18",
        }
        assert (
            client.post(f"/tasks/{task_id}/mark", headers=admin, json=backdate).status_code == 200
        )
        assert (
            client.post(f"/tasks/{task_id}/mark", headers=admin, json=backdate).status_code == 200
        )
        archived = sync(member, after_mark, "2026-06-01")
        archived_task = portion(archived, "2026-06-01").tasks[0]
        assert archived_task.completed_on == date(2026, 6, 18)
        assert archived_task.planned_on == date(2026, 12, 20)
        assert portion(archived, "2026-12-01").removed_ids == [task_id]
        assert all(
            not p.snapshot and not p.tasks and not p.removed_ids
            for p in sync(admin, archived).portions
        )

        async def check_stored_fields() -> None:
            engine = build_engine(database)
            try:
                async with async_sessionmaker(engine)() as session:
                    record = (await session.scalars(select(Task).where(Task.id == task_id))).one()
                    assert (
                        record.author_id != member_id
                        and record.marked_by == member_id
                        and record.marked_at == NOW
                    )
                with pytest.raises(IntegrityError):
                    async with async_sessionmaker(engine).begin() as session:
                        await session.execute(
                            update(Task).where(Task.id == task_id).values(recipient_id=other_card)
                        )
            finally:
                await engine.dispose()

        run(check_stored_fields())
        forbidden_delete = {
            "submission_id": issue(member),
            "generation": generation,
            "version": archived_task.version,
        }
        assert (
            client.post(
                f"/tasks/{task_id}/delete", headers=member, json=forbidden_delete
            ).status_code
            == 403
        )
        unmark = {**forbidden_delete, "completed": False}
        assert client.post(f"/tasks/{task_id}/mark", headers=member, json=unmark).status_code == 200
        reopened = sync(admin, archived)
        assert portion(reopened, "2026-06-01").removed_ids == [task_id]
        pending = portion(reopened, PENDING_SCOPE).tasks[0]
        assert pending.completed_on is None

        deletion = {
            "submission_id": issue(admin),
            "generation": generation,
            "version": pending.version,
        }
        assert (
            client.post(f"/tasks/{task_id}/delete", headers=admin, json=deletion).status_code == 200
        )
        assert (
            client.post(f"/tasks/{task_id}/delete", headers=admin, json=deletion).status_code == 200
        )
        assert (
            client.get(
                f"/tasks/{task_id}", headers=admin, params={"generation": generation}
            ).status_code
            == 404
        )
        assert portion(sync(member, reopened), PENDING_SCOPE).removed_ids == [task_id]
        assert client.delete(f"/home/family/{card}", headers=admin).status_code == 204
        check_recurring_tasks(
            client, database, admin, member, member_id, generation, add_card(admin)
        )

        async def deactivate_member() -> None:
            engine = build_engine(database)
            try:
                async with async_sessionmaker(engine).begin() as session:
                    await session.execute(
                        update(Account).where(Account.id == member_id).values(is_active=False)
                    )
            finally:
                await engine.dispose()

        run(deactivate_member())
        assert client.post("/tasks/sync", headers=member, json={}).json() == {
            "code": ErrorCode.AUTH_INACTIVE_ACCOUNT
        }
        assert client.post(f"/tasks/{task_id}/mark", headers=member, json=unmark).json() == {
            "code": ErrorCode.AUTH_INACTIVE_ACCOUNT
        }


def check_recurring_tasks(
    client: TestClient,
    database: Settings,
    admin: dict[str, str],
    member: dict[str, str],
    member_id: int,
    generation: str,
    card_id: int,
) -> None:
    def command(headers: dict[str, str], **fields: object) -> dict[str, object]:
        issued = client.post("/purchases/submissions", headers=headers)
        assert issued.status_code == 201
        return {"submission_id": issued.json()["submission_id"], "generation": generation, **fields}

    def details(task_id: int) -> TaskView:
        response = client.get(
            f"/tasks/{task_id}", headers=member, params={"generation": generation}
        )
        assert response.status_code == 200, response.json()
        return TaskView.model_validate(response.json())

    def sync(previous: SyncView | None = None) -> SyncView:
        body = (
            {}
            if previous is None
            else {
                "generation": generation,
                "cursors": [
                    {"scope": portion.scope, "revision": previous.revision}
                    for portion in previous.portions
                ],
            }
        )
        response = client.post("/tasks/sync", headers=member, json=body)
        assert response.status_code == 200
        return SyncView.model_validate(response.json())

    initial = sync()
    fields = {
        "name": "Заменить фильтр",
        "comment": "Перекрыть воду",
        "priority": "high",
        "recipient_id": card_id,
        "repeat": "one_month",
    }
    assert (
        client.post(
            "/tasks/recurring/create", headers=admin, json=command(admin, **fields)
        ).status_code
        == 422
    )
    draft = {**fields, "planned_on": "2026-01-01", "planned_at": "18:00"}
    created = client.post("/tasks/recurring/create", headers=admin, json=command(admin, **draft))
    assert created.status_code == 201, created.json()
    first = details(TaskResult.model_validate(created.json()).id)
    mark_url = f"/tasks/{first.id}/mark"
    admin_mark = command(admin, version=first.version, completed=True, date="2026-01-31")
    member_mark = command(member, version=first.version, completed=True, date="2026-01-31")

    def mark(request: tuple[dict[str, str], dict[str, object]]) -> Response:
        headers, payload = request
        return client.post(mark_url, headers=headers, json=payload)

    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(mark, [(admin, admin_mark), (member, member_mark)]))
    assert [response.status_code for response in responses] == [200, 200]
    already = [
        TaskResult.model_validate(response.json()).already_completed for response in responses
    ]
    assert sorted(already) == [False, True]
    assert mark((admin, admin_mark)).json() == responses[0].json()
    assert mark((member, member_mark)).json() == responses[1].json()
    assert mark(
        (member, command(member, version=first.version, completed=True, date="2026-01-30"))
    ).json() == {
        "code": ErrorCode.TASK_VERSION_CONFLICT,
    }
    after_mark = sync(initial)
    (following,) = portion(after_mark, PENDING_SCOPE).tasks
    assert following.planned_on == date(2026, 2, 28)
    assert following.planned_at == first.planned_at
    assert following.name == first.name and following.comment == first.comment
    assert following.priority == TaskPriority.HIGH
    assert following.repeat == TaskRepeat.ONE_MONTH and following.recipient_id == card_id

    async def check_authorship_and_home_constraint() -> None:
        engine = build_engine(database)
        try:
            sessions = async_sessionmaker(engine)
            async with sessions() as session:
                records = await session.scalars(
                    select(Task).where(Task.id.in_([first.id, following.id])).order_by(Task.id)
                )
                old, new = records.all()
                assert old.marked_by == (old.author_id if already[1] else member_id)
                assert old.marked_at == NOW
                assert (
                    new.author_id == old.author_id
                    and new.marked_by is None
                    and new.marked_at is None
                )
                outsider = (
                    await session.scalars(
                        select(Account).where(Account.home_id != old.home_id).limit(1)
                    )
                ).one()
            with pytest.raises(IntegrityError, match="fk_tasks_home_previous"):
                async with sessions.begin() as session:
                    session.add(
                        Task(
                            home_id=outsider.home_id,
                            author_id=outsider.id,
                            version=1,
                            name="Дело другого дома",
                            priority=TaskPriority.MINIMAL,
                            previous_task_id=first.id,
                        )
                    )
        finally:
            await engine.dispose()

    run(check_authorship_and_home_constraint())
    done = details(first.id)
    correction = command(member, version=done.version, completed=True, date="2026-02-04")
    assert mark((member, correction)).status_code == 200
    after_correction = sync(after_mark)
    assert portion(after_correction, PENDING_SCOPE).tasks[0].id == following.id
    assert details(following.id).planned_on == date(2026, 3, 4)
    done = details(first.id)
    assert mark((member, command(member, version=done.version, completed=False))).status_code == 200
    after_undo = sync(after_correction)
    assert portion(after_undo, PENDING_SCOPE).removed_ids == [following.id]
    assert details(first.id).completed_on is None

    open_task = details(first.id)
    assert (
        mark(
            (member, command(member, version=open_task.version, completed=True, date="2026-01-31"))
        ).status_code
        == 200
    )
    (following,) = portion(sync(), PENDING_SCOPE).tasks
    assert (
        client.post(
            f"/tasks/{first.id}/edit",
            headers=admin,
            json=command(
                admin, version=details(first.id).version, **{**draft, "repeat": "two_months"}
            ),
        ).status_code
        == 422
    )

    # The previous APK omits the repeat field when it saves an existing task.
    old_draft = {key: value for key, value in draft.items() if key != "repeat"}
    old_draft.update(planned_on="2026-02-28", comment="Новый комментарий")
    response = client.post(
        f"/tasks/{following.id}/edit",
        headers=member,
        json=command(member, version=following.version, **old_draft),
    )
    assert response.status_code == 200, response.json()
    assert details(following.id).repeat == TaskRepeat.ONE_MONTH

    def assert_blocked() -> None:
        finished = details(first.id)
        for fields in ({"completed": False}, {"completed": True, "date": "2026-02-04"}):
            legacy = command(member, version=finished.version, **fields)
            result = mark((member, legacy))
            assert result.status_code == 409
            assert result.json() == {"code": ErrorCode.TASK_VERSION_CONFLICT}
            result = client.post(
                f"/tasks/{first.id}/recurring/mark",
                headers=member,
                json={**legacy, "supports_repeat_conflict": True},
            )
            assert result.status_code == 409
            assert result.json() == {"code": ErrorCode.TASK_NEXT_REPEAT_CHANGED}
        assert details(first.id) == finished

    assert_blocked()
    following = details(following.id)
    response = client.post(
        f"/tasks/{following.id}/recurring/edit",
        headers=member,
        json=command(member, version=following.version, **old_draft, repeat="two_months"),
    )
    assert response.status_code == 200, response.json()
    updated = details(following.id)
    assert updated.planned_on == following.planned_on and updated.repeat == TaskRepeat.TWO_MONTHS
    response = client.post(
        f"/tasks/{updated.id}/recurring/mark",
        headers=member,
        json=command(member, version=updated.version, completed=True, date="2026-03-10"),
    )
    assert response.status_code == 200, response.json()
    (last,) = portion(sync(), PENDING_SCOPE).tasks
    assert last.planned_on == date(2026, 5, 10)
    assert_blocked()
    response = client.post(
        f"/tasks/{updated.id}/delete",
        headers=admin,
        json=command(admin, version=details(updated.id).version),
    )
    assert response.status_code == 200, response.json()
    assert_blocked()
    assert [row.id for row in portion(sync(), PENDING_SCOPE).tasks] == [last.id]
