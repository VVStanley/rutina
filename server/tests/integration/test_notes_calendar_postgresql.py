from asyncio import run
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from sqlalchemy import update
from sqlalchemy.ext.asyncio import async_sessionmaker

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.errors import ErrorCode
from rutina.features.auth.credentials import hash_password
from rutina.features.auth.models import Account
from rutina.features.auth.types import AccountRole
from rutina.features.homes.models import FamilyCard
from rutina.features.homes.service import HomeService
from rutina.features.homes.types import FamilyCardKind
from rutina.main import create_app

pytestmark = pytest.mark.integration
NOW = datetime(2026, 4, 4, 9, tzinfo=UTC)
PASSWORD = "Fictional calendar test password"


def test_note_exchange_and_calendar_use_scheduled_date(database: Settings) -> None:
    unique = uuid4().hex
    admin_email, member_email, other_email = [
        f"{role}-{unique}@example.test" for role in ("admin", "member", "other")
    ]

    async def seed() -> int:
        engine = build_engine(database)
        try:
            service = HomeService(engine, lambda: NOW)
            home = await service.create_home("Asia/Irkutsk", admin_email, "Марина", PASSWORD)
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
                session.add(
                    FamilyCard(
                        home_id=home,
                        account_id=member.id,
                        name="Алексей",
                        kind=FamilyCardKind.PERSON,
                    )
                )
                return member.id
        finally:
            await engine.dispose()

    member_id = run(seed())
    with TestClient(create_app(database, clock=lambda: NOW)) as client:

        def login(email: str) -> dict[str, str]:
            response = client.post("/auth/login", json={"email": email, "password": PASSWORD})
            assert response.status_code == 200
            return {"Authorization": f"Bearer {response.json()['token']}"}

        def issue(headers: dict[str, str], generation: str) -> dict[str, str]:
            reply = client.post("/purchases/submissions", headers=headers)
            assert reply.status_code == 201
            return {"submission_id": reply.json()["submission_id"], "generation": generation}

        admin, member, other = login(admin_email), login(member_email), login(other_email)
        assert client.post("/notes/sync", headers=member, json={}).json() == {
            "code": ErrorCode.PURCHASE_HOME_NOT_CONFIGURED
        }
        for user in (admin, other):
            assert (
                client.put(
                    "/home/setup", headers=user, json={"opening_balance_kopecks": 0}
                ).status_code
                == 200
            )

        initial = client.post("/notes/sync", headers=admin, json={}).json()
        assert initial["snapshot"] and not initial["notes"]
        generation = str(initial["generation"])
        cursor = {"generation": generation, "after": initial["revision"]}
        command = issue(member, generation)
        assert (
            client.post("/notes", headers=member, json={**command, "text": "  "}).status_code == 422
        )
        draft = {**command, "text": "Размер полки", "dated_on": "2026-01-31"}
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(
                pool.map(lambda _: client.post("/notes", headers=member, json=draft), range(2))
            )
        assert all(reply.status_code == 201 for reply in replies)
        note_id = replies[0].json()["id"]
        assert replies[1].json()["id"] == note_id
        received = client.post("/notes/sync", headers=admin, json=cursor).json()
        assert not received["snapshot"] and len(received["notes"]) == 1
        note = received["notes"][0]
        assert (note["author_id"], note["author_name"], note["dated_on"]) == (
            member_id,
            "Алексей",
            "2026-01-31",
        )
        cursor["after"] = received["revision"]
        assert client.post("/notes/sync", headers=admin, json=cursor).json()["notes"] == []
        assert client.post("/notes/sync", headers=other, json=cursor).json()["notes"] == []
        other_generation = client.post("/notes/sync", headers=other, json={}).json()["generation"]
        assert (
            client.get(
                f"/notes/{note_id}", headers=other, params={"generation": other_generation}
            ).status_code
            == 404
        )
        forbidden = {**issue(member, generation), "version": note["version"]}
        assert (
            client.post(f"/notes/{note_id}/delete", headers=member, json=forbidden).status_code
            == 403
        )

        edits = [
            {
                **issue(admin, generation),
                "version": note["version"],
                "text": "Правка",
                "dated_on": None,
            },
            {
                **issue(admin, generation),
                "version": note["version"],
                "text": "Другая правка",
                "dated_on": None,
            },
        ]
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(
                pool.map(
                    lambda fields: client.post(
                        f"/notes/{note_id}/edit", headers=admin, json=fields
                    ),
                    edits,
                )
            )
        assert sorted(reply.status_code for reply in replies) == [200, 409]
        changed = client.post("/notes/sync", headers=member, json=cursor).json()
        actual = changed["notes"][0]
        assert actual["author_id"] == member_id and actual["dated_on"] is None
        cursor["after"] = changed["revision"]
        deletion = {**issue(admin, generation), "version": actual["version"]}
        assert (
            client.post(f"/notes/{note_id}/delete", headers=admin, json=deletion).status_code == 200
        )
        assert (
            client.post(f"/notes/{note_id}/delete", headers=admin, json=deletion).status_code == 200
        )
        assert client.post("/notes/sync", headers=member, json=cursor).json()["removed_ids"] == [
            note_id
        ]

        task = client.post(
            "/tasks",
            headers=admin,
            json={**issue(admin, generation), "name": "Дело января", "planned_on": "2026-01-31"},
        ).json()["id"]
        assert (
            client.post(
                f"/tasks/{task}/mark",
                headers=admin,
                json={
                    **issue(admin, generation),
                    "version": 1,
                    "completed": True,
                    "date": "2026-02-01",
                },
            ).status_code
            == 200
        )
        january = client.get("/tasks/calendar/2026-01", headers=member).json()
        assert [(row["id"], row["completed_on"]) for row in january["tasks"]] == [
            (task, "2026-02-01")
        ]
        assert client.get("/tasks/calendar/2026-02", headers=member).json()["tasks"] == []
        params = {"generation": generation, "revision": january["revision"]}
        assert (
            client.get("/tasks/calendar/2026-01", headers=member, params=params).json()["tasks"]
            is None
        )
        assert (
            client.get("/tasks/calendar/2026-01", headers=other, params=params).json()["tasks"]
            == []
        )
        undated = {**issue(admin, generation), "text": "Ещё одна заметка без даты"}
        assert client.post("/notes", headers=admin, json=undated).status_code == 201
        calendar_params = {**params, "digest": january["digest"]}
        after_note = client.get(
            "/tasks/calendar/2026-01", headers=member, params=calendar_params
        ).json()
        assert after_note["revision"] > january["revision"]
        assert after_note["tasks"] is None and after_note["digest"] == january["digest"]

        moved = {
            **issue(admin, generation),
            "version": january["tasks"][0]["version"],
            "name": "Дело января",
            "planned_on": "2026-01-30",
        }
        assert client.post(f"/tasks/{task}/edit", headers=admin, json=moved).status_code == 200
        after_move = client.get(
            "/tasks/calendar/2026-01", headers=member, params=calendar_params
        ).json()
        assert after_move["digest"] != january["digest"]
        assert [row["planned_on"] for row in after_move["tasks"]] == ["2026-01-30"]

        assert client.post("/tasks/sync", headers=member, json={}).status_code == 200

        async def revoke() -> None:
            engine = build_engine(database)
            try:
                async with async_sessionmaker(engine).begin() as session:
                    await session.execute(
                        update(Account).where(Account.id == member_id).values(is_active=False)
                    )
            finally:
                await engine.dispose()

        run(revoke())
        for path, body in (("/notes/sync", cursor), ("/notes", draft)):
            assert client.post(path, headers=member, json=body).json() == {
                "code": ErrorCode.AUTH_INACTIVE_ACCOUNT
            }
        assert client.get("/tasks/calendar/2026-01", headers=member).status_code == 403
