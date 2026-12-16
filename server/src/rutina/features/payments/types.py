from dataclasses import dataclass
from datetime import date
from enum import StrEnum
from uuid import UUID


class PaymentCadence(StrEnum):
    MONTHLY = "monthly"
    YEARLY = "yearly"


@dataclass(frozen=True)
class ScheduleDraft:
    name: str
    cadence: PaymentCadence
    first_on: date
    ends_on: date | None
    amount_kopecks: int | None
    category_id: int
    recipient_id: int | None


@dataclass(frozen=True)
class ScheduleItem:
    id: int
    name: str
    cadence: PaymentCadence
    first_on: date
    ends_on: date | None
    amount_kopecks: int | None
    category: str
    recipient: str | None


@dataclass(frozen=True)
class PaymentItem:
    schedule_id: int
    month: date
    due_on: date
    name: str
    amount_kopecks: int | None
    category: str
    recipient: str | None
    purchased_on: date | None = None
    purchase_id: int | None = None
    version: int = 0
    refund_id: int | None = None


@dataclass(frozen=True)
class PaymentCommand:
    submission_id: UUID
    generation: UUID
    version: int
    schedule_id: int
    month: date
    confirmation: tuple[int, date] | None
    advance_due_on: date | None


@dataclass(frozen=True)
class PaymentResult:
    payment: PaymentItem
    generation: UUID
    confirm_advance: bool = False
    already_paid: bool = False


@dataclass(frozen=True)
class PaymentPlan:
    generation: UUID
    home_id: int
    revision: int
    digest: str
    today: date
    schedules: list[ScheduleItem] | None
    payments: list[PaymentItem] | None
