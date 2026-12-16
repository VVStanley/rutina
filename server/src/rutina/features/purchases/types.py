from dataclasses import dataclass
from datetime import date, datetime
from enum import StrEnum
from hashlib import sha256
from json import dumps
from uuid import UUID

from rutina.features.finance.types import FinanceSync

MAX_AMOUNT_KOPECKS = (1 << 63) - 1


class PurchaseStatus(StrEnum):
    PLANNED = "planned"
    PURCHASED = "purchased"


@dataclass(frozen=True, slots=True)
class PurchaseDraft:
    name: str
    amount_kopecks: int | None
    purchased_on: date | None
    category_id: int
    recipient_id: int | None
    comment: str | None

    due_on: date | None = None

    @property
    def status(self) -> PurchaseStatus:
        return PurchaseStatus.PLANNED if self.purchased_on is None else PurchaseStatus.PURCHASED

    def fingerprint(self) -> bytes:
        data: tuple[str | int | None, ...] = (
            self.name,
            self.amount_kopecks,
            self.purchased_on.isoformat() if self.purchased_on is not None else None,
            self.category_id,
            self.recipient_id,
            self.comment,
        )
        if self.status == PurchaseStatus.PLANNED:
            data += (self.status.value, self.due_on.isoformat() if self.due_on else None)
        return sha256(dumps(data, ensure_ascii=False).encode()).digest()


@dataclass(frozen=True, slots=True)
class PurchaseOption:
    id: int
    name: str


@dataclass(frozen=True, slots=True)
class PurchaseForm:
    accounting_starts_on: date
    today: date
    categories: list[PurchaseOption]
    recipients: list[PurchaseOption]


@dataclass(frozen=True, slots=True)
class PurchaseItem:
    id: int
    name: str
    status: PurchaseStatus
    amount_kopecks: int | None
    purchased_on: date | None
    category: PurchaseOption
    recipient: PurchaseOption | None
    comment: str | None
    due_on: date | None
    refund_id: int | None = None
    task_id: int | None = None
    schedule_id: int | None = None


@dataclass(frozen=True, slots=True)
class PurchaseVersion:
    id: int
    version: int


@dataclass(frozen=True, slots=True)
class PurchaseLinkCommand:
    task_id: int
    submission_id: UUID
    generation: UUID
    purchases: tuple[PurchaseVersion, ...]
    attach: bool


@dataclass(frozen=True, slots=True)
class PurchaseDetails:
    purchase: PurchaseItem
    version: int
    can_delete: bool
    generation: UUID
    task_name: str | None = None


@dataclass(frozen=True, slots=True)
class TaskPurchases:
    task: PurchaseOption
    generation: UUID
    purchases: list[PurchaseItem]
    choices: list[PurchaseDetails]
    digest: str
    unchanged: bool = False


@dataclass(frozen=True, slots=True)
class PurchaseChoices:
    generation: UUID
    choices: list[PurchaseDetails]
    next_after: int | None


@dataclass(frozen=True, slots=True)
class TaskLinkCursor:
    task_id: int
    digest: str | None


@dataclass(frozen=True, slots=True)
class TaskLinkSnapshot:
    task_id: int
    task_name: str | None
    digest: str | None
    purchases: list[PurchaseItem]


@dataclass(frozen=True, slots=True)
class PurchaseTransition:
    details: PurchaseDetails | None
    already_purchased: bool = False


@dataclass(frozen=True, slots=True)
class PurchasePlansCursor:
    home_id: int
    generation: UUID
    revision: int


@dataclass(frozen=True, slots=True)
class PurchaseSyncCursor:
    home_id: int
    month: date
    generation: UUID
    revision: int


@dataclass(frozen=True, slots=True)
class PurchaseMonthRange:
    first: date
    last: date


@dataclass(frozen=True, slots=True)
class CategoryCursor:
    home_id: int
    generation: UUID
    revision: int


@dataclass(frozen=True, slots=True)
class CategoryEntry:
    id: int
    parent_id: int | None
    name: str
    version: int


@dataclass(frozen=True, slots=True)
class CategorySync:
    cursor: CategoryCursor
    full: bool
    categories: list[CategoryEntry]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class PurchaseSyncRequest:
    cursors: list[PurchaseSyncCursor]
    retained_months: list[date]
    requested_month: date | None
    include_plans: bool = False
    plans_cursor: PurchasePlansCursor | None = None
    income_cursors: list[PurchaseSyncCursor] | None = None
    refund_cursors: list[PurchaseSyncCursor] | None = None
    requested_range: PurchaseMonthRange | None = None
    include_categories: bool = False
    category_cursor: CategoryCursor | None = None
    task_links: list[TaskLinkCursor] | None = None


@dataclass(frozen=True, slots=True)
class PurchaseSyncMonth:
    month: date
    full: bool
    purchases: list[PurchaseItem]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class PurchaseSyncPlans:
    full: bool
    purchases: list[PurchaseItem]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class PurchaseSyncResult:
    home_id: int
    generation: UUID
    revision: int
    refreshed_at: datetime
    current_month: date
    months: list[PurchaseSyncMonth]
    plans: PurchaseSyncPlans | None = None
    finances: FinanceSync | None = None
    time_zone: str | None = None
    categories: CategorySync | None = None
    task_links: list[TaskLinkSnapshot] | None = None
