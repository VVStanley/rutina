from datetime import date, datetime
from typing import Annotated, Literal, Self
from uuid import UUID

from pydantic import (
    AfterValidator,
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    StringConstraints,
    model_validator,
)

from rutina.features.finance.types import FinanceSync
from rutina.features.purchases.types import (
    MAX_AMOUNT_KOPECKS,
    CategoryCursor,
    CategoryEntry,
    CategorySync,
    PurchaseDraft,
    PurchaseMonthRange,
    PurchasePlansCursor,
    PurchaseStatus,
    PurchaseSyncCursor,
    PurchaseSyncRequest,
    PurchaseSyncResult,
    TaskLinkCursor,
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


PurchaseAmount = Annotated[int, Field(strict=True, ge=0, le=MAX_AMOUNT_KOPECKS)]


def calendar_date(value: object) -> date:
    if type(value) is date:
        return value
    if isinstance(value, str):
        parsed = date.fromisoformat(value)
        if value == parsed.isoformat():
            return parsed
    raise ValueError("Expected a calendar date in YYYY-MM-DD format")


CalendarDate = Annotated[date, BeforeValidator(calendar_date)]


class PurchaseFields(BaseModel):
    submission_id: UUID
    name: PurchaseName
    category_id: PositiveId
    recipient_id: PositiveId | None = None
    comment: PurchaseComment | None = None


class PurchaseWriteRequest(PurchaseFields):
    status: Literal[PurchaseStatus.PURCHASED] = PurchaseStatus.PURCHASED
    amount_kopecks: PurchaseAmount
    purchased_on: CalendarDate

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


class PlanPurchaseRequest(PurchaseFields):
    model_config = ConfigDict(extra="forbid")

    status: Literal[PurchaseStatus.PLANNED]
    amount_kopecks: PurchaseAmount | None = None
    due_on: CalendarDate | None = None

    def draft(self) -> PurchaseDraft:
        return PurchaseDraft(
            self.name,
            self.amount_kopecks,
            None,
            self.category_id,
            self.recipient_id,
            self.comment or None,
            self.due_on,
        )


class CreatePlanRequest(PlanPurchaseRequest):
    category_generation: UUID | None = None


class EditPlanRequest(PlanPurchaseRequest):
    expected_version: PositiveId
    expected_generation: UUID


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


class ChangePurchaseStatusRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    submission_id: UUID
    expected_version: PositiveId
    expected_generation: UUID


class ConfirmPurchaseRequest(ChangePurchaseStatusRequest):
    amount_kopecks: PurchaseAmount
    purchased_on: CalendarDate


class PurchaseFormResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    accounting_starts_on: date
    today: date
    categories: list[PurchaseOptionResponse]
    recipients: list[PurchaseOptionResponse]


class PurchaseSubmissionResponse(BaseModel):
    submission_id: UUID


class LinkedPurchaseTarget(BaseModel):
    task_id: PositiveId
    generation: UUID


class CreateLinkedPurchase(LinkedPurchaseTarget):
    purchase: CreatePlanRequest | CreatePurchaseRequest


class PurchaseVersionInput(BaseModel):
    id: PositiveId
    version: PositiveId


class ChangePurchaseLinks(LinkedPurchaseTarget):
    submission_id: UUID
    purchases: Annotated[list[PurchaseVersionInput], Field(min_length=1)]
    attach: Annotated[bool, Field(strict=True)]

    @model_validator(mode="after")
    def unique_purchases(self) -> Self:
        if len({item.id for item in self.purchases}) != len(self.purchases):
            raise ValueError("Repeated purchase IDs")
        return self


class PurchaseResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    name: str
    status: PurchaseStatus
    amount_kopecks: int | None
    purchased_on: date | None
    due_on: date | None = Field(default=None, exclude_if=lambda value: value is None)
    category: PurchaseOptionResponse
    recipient: PurchaseOptionResponse | None
    comment: str | None
    refund_id: int | None = Field(default=None, exclude_if=lambda value: value is None)
    task_id: int | None = Field(default=None, exclude_if=lambda value: value is None)
    schedule_id: int | None = Field(default=None, exclude_if=lambda value: value is None)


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


class PurchasePlansCursorInput(BaseModel):
    home_id: PositiveId
    generation: UUID
    revision: SyncRevision

    def cursor(self) -> PurchasePlansCursor:
        return PurchasePlansCursor(self.home_id, self.generation, self.revision)


class PurchaseMonthRangeInput(BaseModel):
    first: MonthValue
    last: MonthValue

    @model_validator(mode="after")
    def ordered(self) -> "PurchaseMonthRangeInput":
        if self.last < self.first:
            raise ValueError("last month precedes first month")
        return self

    def months(self) -> PurchaseMonthRange:
        return PurchaseMonthRange(
            date.fromisoformat(f"{self.first}-01"), date.fromisoformat(f"{self.last}-01")
        )


class CategoryCursorInput(BaseModel):
    home_id: PositiveId
    generation: UUID
    revision: SyncRevision

    def to_cursor(self) -> CategoryCursor:
        return CategoryCursor(self.home_id, self.generation, self.revision)


class CategorySyncInput(BaseModel):
    cursor: CategoryCursorInput | None = None


class CategorySyncResponse(BaseModel):
    cursor: CategoryCursorInput
    full: bool
    categories: list[CategoryEntry]
    removed_ids: list[int]

    @classmethod
    def from_sync(cls, sync: CategorySync) -> "CategorySyncResponse":
        return cls(
            cursor=CategoryCursorInput(
                home_id=sync.cursor.home_id,
                generation=sync.cursor.generation,
                revision=sync.cursor.revision,
            ),
            full=sync.full,
            categories=sync.categories,
            removed_ids=sync.removed_ids,
        )


LinkDigest = Annotated[str, StringConstraints(pattern=r"^[a-f0-9]{64}$")]


class TaskLinkCursorInput(BaseModel):
    task_id: PositiveId
    digest: LinkDigest | None = None


class PurchaseSyncInput(BaseModel):
    cursors: list[PurchaseSyncCursorInput] = Field(
        default_factory=list, max_length=MAX_CALENDAR_MONTHS
    )
    retained_months: list[MonthValue] = Field(default_factory=list, max_length=MAX_CALENDAR_MONTHS)
    requested_month: MonthValue | None = None
    requested_range: PurchaseMonthRangeInput | None = None
    include_plans: bool = False
    plans_cursor: PurchasePlansCursorInput | None = None
    income_cursors: list[PurchaseSyncCursorInput] | None = Field(
        default=None, max_length=MAX_CALENDAR_MONTHS
    )

    refund_cursors: list[PurchaseSyncCursorInput] | None = Field(
        default=None, max_length=MAX_CALENDAR_MONTHS
    )

    categories: CategorySyncInput | None = None
    task_links: list[TaskLinkCursorInput] | None = None

    def request(self) -> PurchaseSyncRequest:
        category_cursor = self.categories.cursor if self.categories is not None else None
        return PurchaseSyncRequest(
            [cursor.cursor() for cursor in self.cursors],
            [date.fromisoformat(f"{month}-01") for month in self.retained_months],
            date.fromisoformat(f"{self.requested_month}-01") if self.requested_month else None,
            self.include_plans,
            self.plans_cursor.cursor() if self.plans_cursor else None,
            [cursor.cursor() for cursor in self.income_cursors]
            if self.income_cursors is not None
            else None,
            [cursor.cursor() for cursor in self.refund_cursors]
            if self.refund_cursors is not None
            else None,
            self.requested_range.months() if self.requested_range else None,
            include_categories=self.categories is not None,
            category_cursor=category_cursor.to_cursor() if category_cursor else None,
            task_links=[TaskLinkCursor(item.task_id, item.digest) for item in self.task_links]
            if self.task_links is not None
            else None,
        )


class PurchaseSyncMonthResponse(BaseModel):
    month: MonthValue
    full: bool
    purchases: list[PurchaseResponse]
    removed_ids: list[int]


class PurchaseSyncPlansResponse(BaseModel):
    full: bool
    purchases: list[PurchaseResponse]
    removed_ids: list[int]


class IncomeResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    amount_kopecks: int
    received_on: date
    category_id: int
    comment: str | None
    version: int


class IncomeMonthResponse(BaseModel):
    month: MonthValue
    full: bool
    incomes: list[IncomeResponse]
    removed_ids: list[int]


class RefundResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    purchase_id: int
    purchase_name: str
    purchase_kopecks: int
    purchased_on: date
    category_id: int
    recipient_id: int | None
    recipient_name: str | None
    amount_kopecks: int
    received_on: date
    version: int


class RefundMonthResponse(BaseModel):
    month: MonthValue
    full: bool
    refunds: list[RefundResponse]
    removed_ids: list[int]


class FinanceSyncResponse(BaseModel):
    opening_kopecks: int
    opening_version: int
    current_kopecks: str
    accounting_starts_on: date
    today: date
    can_manage: bool
    months: list[IncomeMonthResponse]
    refund_months: list[RefundMonthResponse] | None = Field(
        default=None, exclude_if=lambda value: value is None
    )

    @classmethod
    def from_finances(cls, finances: FinanceSync) -> "FinanceSyncResponse":
        balance = finances.balance
        return cls(
            opening_kopecks=balance.opening_kopecks,
            opening_version=balance.opening_version,
            current_kopecks=str(balance.current_kopecks),
            accounting_starts_on=balance.accounting_starts_on,
            today=balance.today,
            can_manage=balance.can_manage,
            months=[
                IncomeMonthResponse(
                    month=period.month.isoformat()[:7],
                    full=period.full,
                    incomes=[IncomeResponse.model_validate(item) for item in period.incomes],
                    removed_ids=period.removed_ids,
                )
                for period in finances.months
            ],
            refund_months=[
                RefundMonthResponse(
                    month=period.month.isoformat()[:7],
                    full=period.full,
                    refunds=[RefundResponse.model_validate(item) for item in period.refunds],
                    removed_ids=period.removed_ids,
                )
                for period in finances.refund_months
            ]
            if finances.refund_months is not None
            else None,
        )


class TaskLinkSnapshotResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    task_id: int
    task_name: str | None
    digest: LinkDigest | None
    purchases: list[PurchaseResponse]


class PurchaseSyncResponse(BaseModel):
    home_id: int
    generation: UUID
    revision: SyncRevision
    refreshed_at: datetime
    current_month: MonthValue
    months: list[PurchaseSyncMonthResponse]
    time_zone: str | None = Field(default=None, exclude_if=lambda value: value is None)
    plans: PurchaseSyncPlansResponse | None = Field(
        default=None, exclude_if=lambda value: value is None
    )

    finances: FinanceSyncResponse | None = Field(
        default=None, exclude_if=lambda value: value is None
    )

    categories: CategorySyncResponse | None = Field(
        default=None, exclude_if=lambda value: value is None
    )

    task_links: list[TaskLinkSnapshotResponse] | None = Field(
        default=None, exclude_if=lambda value: value is None
    )

    @classmethod
    def from_result(cls, result: PurchaseSyncResult) -> "PurchaseSyncResponse":
        return cls(
            task_links=[TaskLinkSnapshotResponse.model_validate(item) for item in result.task_links]
            if result.task_links is not None
            else None,
            home_id=result.home_id,
            generation=result.generation,
            revision=result.revision,
            refreshed_at=result.refreshed_at,
            time_zone=result.time_zone,
            categories=CategorySyncResponse.from_sync(result.categories)
            if result.categories is not None
            else None,
            finances=FinanceSyncResponse.from_finances(result.finances)
            if result.finances is not None
            else None,
            current_month=result.current_month.isoformat()[:7],
            plans=(
                PurchaseSyncPlansResponse(
                    full=result.plans.full,
                    purchases=[
                        PurchaseResponse.model_validate(item) for item in result.plans.purchases
                    ],
                    removed_ids=result.plans.removed_ids,
                )
                if result.plans is not None
                else None
            ),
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
    task_name: str | None = Field(default=None, exclude_if=lambda value: value is None)


class TaskPurchasesResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    task: PurchaseOptionResponse
    generation: UUID
    purchases: list[PurchaseResponse]
    choices: list[PurchaseDetailsResponse]
    digest: LinkDigest
    unchanged: bool = False


class PurchaseChoicesResponse(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    generation: UUID
    choices: list[PurchaseDetailsResponse]
    next_after: int | None


class EditPurchaseResponse(BaseModel):
    details: PurchaseDetailsResponse | None


class ChangePurchaseStatusResponse(EditPurchaseResponse):
    already_purchased: bool


class DeletePurchaseResponse(BaseModel):
    deleted: Literal[True] = True


class PurchaseLinksResponse(BaseModel):
    applied: Literal[True] = True
