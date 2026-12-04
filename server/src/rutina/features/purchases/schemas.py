from datetime import date, datetime
from typing import Annotated, Literal
from uuid import UUID

from pydantic import (
    AfterValidator,
    BaseModel,
    ConfigDict,
    Field,
    StringConstraints,
    field_validator,
)

from rutina.features.purchases.types import (
    MAX_AMOUNT_KOPECKS,
    PurchaseDraft,
    PurchaseStatus,
    PurchaseSyncCursor,
    PurchaseSyncRequest,
    PurchaseSyncResult,
)

PositiveId = Annotated[int, Field(strict=True, gt=0, le=MAX_AMOUNT_KOPECKS)]
PurchaseName = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, pattern=r"^[^\x00]*$")
]
PurchaseComment = Annotated[str, StringConstraints(strip_whitespace=True, pattern=r"^[^\x00]*$")]


def validate_month(value: str) -> str:
    date.fromisoformat(f"{value}-01")
    return value


MonthValue = Annotated[
    str, StringConstraints(pattern=r"^[0-9]{4}-(0[1-9]|1[0-2])$"), AfterValidator(validate_month)
]
SyncRevision = Annotated[int, Field(strict=True, ge=0, le=MAX_AMOUNT_KOPECKS)]
MAX_CALENDAR_MONTHS = date.max.year * 12


class PurchaseWriteRequest(BaseModel):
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


class CreatePurchaseRequest(PurchaseWriteRequest):
    category_generation: UUID | None = None


class PurchaseOptionResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str


class EditPurchaseRequest(PurchaseWriteRequest):
    expected_version: PositiveId
    expected_generation: UUID | None = None


class DeletePurchaseRequest(BaseModel):
    submission_id: UUID
    expected_version: PositiveId
    expected_generation: UUID | None = None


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


class PurchaseSyncCursorInput(BaseModel):
    home_id: PositiveId
    month: MonthValue
    generation: UUID
    revision: SyncRevision

    def cursor(self) -> PurchaseSyncCursor:
        return PurchaseSyncCursor(
            self.home_id, date.fromisoformat(f"{self.month}-01"), self.generation, self.revision
        )


class PurchaseSyncInput(BaseModel):
    cursors: list[PurchaseSyncCursorInput] = Field(
        default_factory=list, max_length=MAX_CALENDAR_MONTHS
    )
    retained_months: list[MonthValue] = Field(default_factory=list, max_length=MAX_CALENDAR_MONTHS)
    requested_month: MonthValue | None = None

    def request(self) -> PurchaseSyncRequest:
        return PurchaseSyncRequest(
            [cursor.cursor() for cursor in self.cursors],
            [date.fromisoformat(f"{month}-01") for month in self.retained_months],
            date.fromisoformat(f"{self.requested_month}-01") if self.requested_month else None,
        )


class PurchaseSyncMonthResponse(BaseModel):
    month: MonthValue
    full: bool
    purchases: list[PurchaseResponse]
    removed_ids: list[int]


class PurchaseSyncResponse(BaseModel):
    home_id: int
    generation: UUID
    revision: SyncRevision
    refreshed_at: datetime
    current_month: MonthValue
    months: list[PurchaseSyncMonthResponse]

    @classmethod
    def from_result(cls, result: PurchaseSyncResult) -> "PurchaseSyncResponse":
        return cls(
            home_id=result.home_id,
            generation=result.generation,
            revision=result.revision,
            refreshed_at=result.refreshed_at,
            current_month=result.current_month.isoformat()[:7],
            months=[
                PurchaseSyncMonthResponse(
                    month=period.month.isoformat()[:7],
                    full=period.full,
                    purchases=[PurchaseResponse.model_validate(item) for item in period.purchases],
                    removed_ids=period.removed_ids,
                )
                for period in result.months
            ],
        )


class PurchaseDetailsResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    purchase: PurchaseResponse
    version: int
    can_delete: bool
    generation: UUID


class EditPurchaseResponse(BaseModel):
    details: PurchaseDetailsResponse | None


class DeletePurchaseResponse(BaseModel):
    deleted: Literal[True] = True
