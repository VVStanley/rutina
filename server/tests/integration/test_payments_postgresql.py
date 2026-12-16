from asyncio import run
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient

from rutina.config import Settings
from rutina.db.session import build_engine
from rutina.features.homes.service import HomeService
from rutina.main import create_app

pytestmark = pytest.mark.integration
PASSWORD = "Fictional payment schedule test password"


def test_schedule_plan_and_payment_share_one_purchase(database: Settings) -> None:
    now = datetime(2027, 1, 1, 0, tzinfo=UTC)
    admin_email = f"payment-admin-{uuid4().hex}@example.test"
    other_email = f"payment-other-{uuid4().hex}@example.test"

    async def seed() -> None:
        engine = build_engine(database)
        try:
            service = HomeService(engine, lambda: now)
            await service.create_home("Asia/Irkutsk", admin_email, "Марина", PASSWORD)
            await service.create_home("UTC", other_email, "Второй дом", PASSWORD)
        finally:
            await engine.dispose()

    run(seed())
    with TestClient(create_app(database, clock=lambda: now)) as client:

        def login(email: str) -> dict[str, str]:
            response = client.post("/auth/login", json={"email": email, "password": PASSWORD})
            assert response.status_code == 200
            headers = {"Authorization": f"Bearer {response.json()['token']}"}
            assert (
                client.put(
                    "/home/setup", headers=headers, json={"opening_balance_kopecks": 50000}
                ).status_code
                == 200
            )
            return headers

        admin, other = login(admin_email), login(other_email)
        second_login = client.post("/auth/login", json={"email": admin_email, "password": PASSWORD})
        assert second_login.status_code == 200
        second = {"Authorization": f"Bearer {second_login.json()['token']}"}

        def issue(headers: dict[str, str]) -> str:
            response = client.post("/purchases/submissions", headers=headers)
            assert response.status_code == 201
            return str(response.json()["submission_id"])

        category_reply = client.post(
            "/categories/mutations",
            headers=admin,
            json={"action": "create", "name": "Связь", "submission_id": issue(admin)},
        )
        assert category_reply.status_code == 200
        category = category_reply.json()["id"]
        family_reply = client.post(
            "/home/family",
            headers=admin,
            json={"request_id": str(uuid4()), "kind": "person", "name": "Получатель"},
        )
        assert family_reply.status_code == 200
        recipient = family_reply.json()["id"]
        period = {"first": "2027-01", "last": "2027-12-31"}
        initial = client.post("/payments/plan", headers=admin, json=period)
        assert initial.status_code == 200
        generation = initial.json()["generation"]
        create = {
            "name": "Связь",
            "cadence": "monthly",
            "first_on": "2027-01-31",
            "ends_on": "2027-03-31",
            "amount_kopecks": 10000,
            "category_id": category,
            "recipient_id": recipient,
            "submission_id": issue(admin),
            "generation": generation,
        }
        scheduled = client.post("/payments/schedules", headers=admin, json=create)
        assert scheduled.status_code == 201
        schedule_id = scheduled.json()["id"]
        assert (
            client.post("/payments/schedules", headers=admin, json=create).json()["id"]
            == schedule_id
        )
        assert (
            client.delete(f"/home/family/{recipient}", headers=admin).json()["code"]
            == "family_card_in_use"
        )
        delete_category = {
            "action": "delete",
            "id": category,
            "version": 1,
            "generation": generation,
            "submission_id": issue(admin),
        }
        assert (
            client.post("/categories/mutations", headers=admin, json=delete_category).json()["code"]
            == "category_in_use"
        )

        planned = client.post("/payments/plan", headers=admin, json=period).json()
        assert [item["due_on"] for item in planned["payments"]] == [
            "2027-01-31",
            "2027-02-28",
            "2027-03-31",
        ]
        assert all(item["purchase_id"] is None for item in planned["payments"])
        partial_month = {"first": "2027-01", "last": "2027-01-15"}
        assert (
            client.post("/payments/plan", headers=second, json=partial_month).json()["payments"]
            == []
        )
        repeated = client.post(
            "/payments/plan",
            headers=second,
            json=period | {"generation": generation, "digest": planned["digest"]},
        ).json()
        assert repeated["payments"] is None and repeated["schedules"] is None

        confirmation = {"amount_kopecks": 11000, "purchased_on": "2027-01-01"}
        command = {
            "submission_id": issue(admin),
            "generation": generation,
            "schedule_id": schedule_id,
            "version": 0,
            "month": "2027-03",
            "confirmation": confirmation,
        }
        warning = client.post("/payments/transition", headers=admin, json=command)
        assert warning.status_code == 200 and warning.json()["confirm_advance"] is True
        assert not client.get("/purchases", headers=admin).json()["purchases"]
        other_generation = client.post("/payments/plan", headers=other, json=period).json()[
            "generation"
        ]
        cross_home = client.post(
            "/payments/transition",
            headers=other,
            json=command | {"generation": other_generation, "submission_id": issue(other)},
        )
        assert cross_home.status_code == 404

        command["confirmation"] = confirmation | {"advance_due_on": "2027-03-31"}
        concurrently = command | {"submission_id": issue(second)}
        with ThreadPoolExecutor(max_workers=2) as workers:
            first = workers.submit(client.post, "/payments/transition", headers=admin, json=command)
            second_request = workers.submit(
                client.post, "/payments/transition", headers=second, json=concurrently
            )
        results = [first.result().json(), second_request.result().json()]
        assert sum(result["already_paid"] for result in results) == 1
        paid = results[0]["payment"]
        purchase_id = paid["purchase_id"]
        assert results[1]["payment"] == paid
        assert (
            client.post("/payments/transition", headers=admin, json=command).json()["payment"]
            == paid
        )
        purchases = client.get("/purchases", headers=admin).json()["purchases"]
        assert [(item["id"], item["amount_kopecks"]) for item in purchases] == [
            (purchase_id, 11000)
        ]
        balance = client.post("/purchases/sync", headers=admin, json={"income_cursors": []}).json()
        assert balance["finances"]["current_kopecks"] == "39000"

        refused = client.post(
            f"/purchases/{purchase_id}/delete",
            headers=admin,
            json={
                "expected_version": paid["version"],
                "expected_generation": generation,
                "submission_id": issue(admin),
            },
        )
        assert refused.status_code == 403

        march = client.post(
            "/payments/plan", headers=second, json={"first": "2027-03", "last": "2027-03-31"}
        ).json()
        assert march["payments"][0]["purchased_on"] == "2027-01-01"
        undo = command | {
            "confirmation": None,
            "version": paid["version"],
            "submission_id": issue(second),
        }
        restored = client.post("/payments/transition", headers=second, json=undo).json()["payment"]
        assert (restored["purchase_id"], restored["purchased_on"], restored["amount_kopecks"]) == (
            purchase_id,
            None,
            11000,
        )
        balance = client.post("/purchases/sync", headers=admin, json={"income_cursors": []}).json()
        assert balance["finances"]["current_kopecks"] == "50000"

        assert (
            client.post("/payments/plan", headers=second, json=partial_month).json()["payments"]
            == []
        )
        repay = command | {"version": restored["version"], "submission_id": issue(admin)}
        paid_again = client.post("/payments/transition", headers=admin, json=repay).json()[
            "payment"
        ]
        edited = client.post(
            f"/purchases/{purchase_id}/edit",
            headers=admin,
            json={
                "submission_id": issue(admin),
                "expected_generation": generation,
                "expected_version": paid_again["version"],
                "name": "Связь, уточнённая сумма",
                "amount_kopecks": 12000,
                "purchased_on": "2027-01-01",
                "category_id": category,
                "recipient_id": recipient,
            },
        )
        assert edited.status_code == 200, edited.json()
        updated = client.post("/payments/plan", headers=second, json=partial_month).json()[
            "payments"
        ]
        assert [(item["purchase_id"], item["amount_kopecks"]) for item in updated] == [
            (purchase_id, 12000)
        ]
        refund = client.post(
            f"/finance/purchases/{purchase_id}/refunds",
            headers=second,
            json={
                "submission_id": issue(second),
                "generation": generation,
                "version": updated[0]["version"],
                "amount_kopecks": 2000,
                "received_on": "2027-01-01",
            },
        )
        assert refund.status_code == 201, refund.json()
        refunded = client.post("/payments/plan", headers=second, json=partial_month).json()[
            "payments"
        ][0]
        assert refunded["refund_id"] == refund.json()["id"]
        assert refunded["purchased_on"] == "2027-01-01"
        blocked = client.post(
            "/payments/transition",
            headers=admin,
            json=undo | {"version": refunded["version"], "submission_id": issue(admin)},
        )
        assert blocked.json()["code"] == "purchase_version_conflict"
        report = client.post(
            "/purchases/sync",
            headers=second,
            json={
                "income_cursors": [],
                "refund_cursors": [],
                "requested_range": {"first": "2027-01", "last": "2027-01"},
            },
        ).json()
        january = next(month for month in report["months"] if month["month"] == "2027-01")
        assert [(item["id"], item["amount_kopecks"]) for item in january["purchases"]] == [
            (purchase_id, 12000)
        ]
        january_refunds = next(
            month for month in report["finances"]["refund_months"] if month["month"] == "2027-01"
        )
        assert [
            (item["purchase_id"], item["purchase_kopecks"], item["amount_kopecks"])
            for item in january_refunds["refunds"]
        ] == [(purchase_id, 12000, 2000)]
        assert report["finances"]["current_kopecks"] == "40000"

        annual_input = create | {
            "name": "Страховка",
            "cadence": "yearly",
            "first_on": "2028-02-29",
            "ends_on": None,
            "amount_kopecks": 0,
            "submission_id": issue(admin),
        }
        annual = client.post("/payments/schedules", headers=admin, json=annual_input).json()["id"]
        calendar_2029 = client.post(
            "/payments/plan", headers=admin, json={"first": "2029-01", "last": "2029-12-31"}
        ).json()
        assert len(calendar_2029["payments"]) == 1
        free = calendar_2029["payments"][0]
        assert (free["schedule_id"], free["due_on"], free["amount_kopecks"]) == (
            annual,
            "2029-02-28",
            0,
        )
        assert (
            client.post(
                "/payments/plan", headers=second, json={"first": "2029-02", "last": "2029-02-15"}
            ).json()["payments"]
            == []
        )
        zero = command | {
            "submission_id": issue(admin),
            "schedule_id": annual,
            "month": "2029-02",
            "confirmation": {
                "amount_kopecks": 0,
                "purchased_on": "2027-01-01",
                "advance_due_on": "2029-02-28",
            },
        }
        assert (
            client.post("/payments/transition", headers=admin, json=zero).json()["payment"][
                "purchased_on"
            ]
            == "2027-01-01"
        )
        cross_year = client.post("/payments/plan", headers=second, json=partial_month).json()[
            "payments"
        ]
        assert any(
            item["schedule_id"] == annual and item["due_on"] == "2029-02-28" for item in cross_year
        )
        assert (
            client.post(
                "/payments/plan", headers=second, json={"first": "2029-02", "last": "2029-02-15"}
            ).json()["payments"]
            == []
        )
        assert (
            client.post("/purchases/sync", headers=admin, json={"income_cursors": []}).json()[
                "finances"
            ]["current_kopecks"]
            == "40000"
        )
