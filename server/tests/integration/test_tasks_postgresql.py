from asyncio import run
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, date, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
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
from rutina.features.tasks.router import PortionView, SyncView, TaskResult
from rutina.features.tasks.types import PENDING_SCOPE, TaskPriority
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
