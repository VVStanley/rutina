from dataclasses import dataclass
from datetime import date, datetime
from enum import StrEnum
from hashlib import sha256
from json import dumps
from uuid import UUID

MAX_AMOUNT_KOPECKS = (1 << 63) - 1


class PurchaseStatus(StrEnum):
    PURCHASED = "purchased"


@dataclass(frozen=True, slots=True)
class PurchaseDraft:
    name: str
    amount_kopecks: int
    purchased_on: date
    category_id: int
    recipient_id: int | None
    comment: str | None

    def fingerprint(self) -> bytes:
        data = (
            self.name,
            self.amount_kopecks,
            self.purchased_on.isoformat(),
            self.category_id,
            self.recipient_id,
            self.comment,
        )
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
class PurchasedItem:
    id: int
    name: str
    status: PurchaseStatus
    amount_kopecks: int
    purchased_on: date
    category: PurchaseOption
    recipient: PurchaseOption | None
    comment: str | None


@dataclass(frozen=True, slots=True)
class PurchaseDetails:
    purchase: PurchasedItem
    version: int
    can_delete: bool
    generation: UUID


@dataclass(frozen=True, slots=True)
class PurchaseSyncCursor:
    home_id: int
    month: date
    generation: UUID
    revision: int


@dataclass(frozen=True, slots=True)
class PurchaseSyncRequest:
    cursors: list[PurchaseSyncCursor]
    retained_months: list[date]
    requested_month: date | None


@dataclass(frozen=True, slots=True)
class PurchaseSyncMonth:
    month: date
    full: bool
    purchases: list[PurchasedItem]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class PurchaseSyncResult:
    home_id: int
    generation: UUID
    revision: int
    refreshed_at: datetime
    current_month: date
    months: list[PurchaseSyncMonth]
