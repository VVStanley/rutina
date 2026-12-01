from datetime import date
from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator

from rutina.features.purchases.types import MAX_AMOUNT_KOPECKS, PurchaseDraft, PurchaseStatus

PositiveId = Annotated[int, Field(strict=True, gt=0, le=MAX_AMOUNT_KOPECKS)]
PurchaseName = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, pattern=r"^[^\x00]*$")
]
PurchaseComment = Annotated[str, StringConstraints(strip_whitespace=True, pattern=r"^[^\x00]*$")]


class CreatePurchaseRequest(BaseModel):
    submission_id: UUID
    name: PurchaseName
    amount_kopecks: Annotated[int, Field(strict=True, ge=0, le=MAX_AMOUNT_KOPECKS)]
    purchased_on: date
    category_id: PositiveId
    recipient_id: PositiveId | None = None
    comment: PurchaseComment | None = None

    @field_validator("purchased_on", mode="before")
    @classmethod
    def parse_calendar_date(cls, value: object) -> date:
        if type(value) is date:
            return value
        if isinstance(value, str):
            parsed = date.fromisoformat(value)
            if value == parsed.isoformat():
                return parsed
        raise ValueError("Expected a calendar date in YYYY-MM-DD format")

    def draft(self) -> PurchaseDraft:
        return PurchaseDraft(
            self.name,
            self.amount_kopecks,
            self.purchased_on,
            self.category_id,
            self.recipient_id,
            self.comment or None,
        )


class PurchaseOptionResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str


class EditPurchaseRequest(CreatePurchaseRequest):
    expected_version: PositiveId


class DeletePurchaseRequest(BaseModel):
    submission_id: UUID
    expected_version: PositiveId


class PurchaseFormResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    accounting_starts_on: date
    today: date
    categories: list[PurchaseOptionResponse]
    recipients: list[PurchaseOptionResponse]


class PurchaseSubmissionResponse(BaseModel):
    submission_id: UUID


class PurchaseResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str
    status: PurchaseStatus
    amount_kopecks: int
    purchased_on: date
    category: PurchaseOptionResponse
    recipient: PurchaseOptionResponse | None
    comment: str | None


class PurchaseListResponse(BaseModel):
    purchases: list[PurchaseResponse]


class PurchaseDetailsResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    purchase: PurchaseResponse
    version: int
    can_delete: bool


class EditPurchaseResponse(BaseModel):
    details: PurchaseDetailsResponse | None


class DeletePurchaseResponse(BaseModel):
    deleted: Literal[True] = True
