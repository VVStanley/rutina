from dataclasses import dataclass
from datetime import date
from enum import StrEnum
from hashlib import sha256
from json import dumps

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
