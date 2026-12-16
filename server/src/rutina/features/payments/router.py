from datetime import date
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Response
from pydantic import BaseModel, Field, model_validator

from rutina.features.payments.service import PaymentService
from rutina.features.payments.types import (
    PaymentCadence,
    PaymentCommand,
    PaymentPlan,
    PaymentResult,
    ScheduleDraft,
    ScheduleItem,
)
from rutina.features.purchases.router import Credentials, token_from
from rutina.features.purchases.schemas import (
    CalendarDate,
    MonthValue,
    PositiveId,
    PurchaseAmount,
    PurchaseName,
    SyncRevision,
)


class PlanInput(BaseModel):
    first: MonthValue
    last: CalendarDate
    generation: UUID | None = None
    digest: Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")] | None = None

    @model_validator(mode="after")
    def validate_range(self) -> "PlanInput":
        first = date.fromisoformat(f"{self.first}-01")
        if first > self.last or first.year != self.last.year:
            raise ValueError("The plan must be within one calendar year.")
        return self


class ScheduleInput(BaseModel):
    submission_id: UUID
    generation: UUID
    name: PurchaseName
    cadence: PaymentCadence
    first_on: CalendarDate
    ends_on: CalendarDate | None = None
    amount_kopecks: PurchaseAmount | None = None
    category_id: PositiveId
    recipient_id: PositiveId | None = None


class PaymentConfirmation(BaseModel):
    amount_kopecks: PurchaseAmount
    purchased_on: CalendarDate
    advance_due_on: CalendarDate | None = None


class PaymentInput(BaseModel):
    submission_id: UUID
    generation: UUID
    version: SyncRevision
    schedule_id: PositiveId
    month: MonthValue
    confirmation: PaymentConfirmation | None = None


def build_payment_router(service: PaymentService) -> APIRouter:
    router = APIRouter(prefix="/payments", tags=["payments"])

    @router.post("/plan")
    async def plan(body: PlanInput, credentials: Credentials, response: Response) -> PaymentPlan:
        return await service.read(
            token_from(credentials, response),
            date.fromisoformat(f"{body.first}-01"),
            body.last,
            body.generation,
            body.digest,
        )

    @router.post("/schedules", status_code=201)
    async def create(
        body: ScheduleInput, credentials: Credentials, response: Response
    ) -> ScheduleItem:
        return await service.create(
            token_from(credentials, response),
            body.submission_id,
            body.generation,
            ScheduleDraft(
                body.name,
                body.cadence,
                body.first_on,
                body.ends_on,
                body.amount_kopecks,
                body.category_id,
                body.recipient_id,
            ),
        )

    @router.post("/transition")
    async def transition(
        body: PaymentInput, credentials: Credentials, response: Response
    ) -> PaymentResult:
        value = body.confirmation
        return await service.transition(
            token_from(credentials, response),
            PaymentCommand(
                body.submission_id,
                body.generation,
                body.version,
                body.schedule_id,
                date.fromisoformat(f"{body.month}-01"),
                (value.amount_kopecks, value.purchased_on) if value is not None else None,
                value.advance_due_on if value is not None else None,
            ),
        )

    return router
