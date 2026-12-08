from dataclasses import dataclass
from datetime import date
from uuid import UUID


@dataclass(frozen=True, slots=True)
class IncomeDraft:
    amount_kopecks: int
    received_on: date
    category_id: int
    comment: str | None


@dataclass(frozen=True, slots=True)
class IncomeItem:
    id: int
    amount_kopecks: int
    received_on: date
    category_id: int
    comment: str | None
    version: int


@dataclass(frozen=True, slots=True)
class IncomeMonth:
    month: date
    full: bool
    incomes: list[IncomeItem]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class FinanceBalance:
    opening_kopecks: int
    opening_version: int
    current_kopecks: int
    accounting_starts_on: date
    today: date
    can_manage: bool


@dataclass(frozen=True, slots=True)
class FinanceSync:
    balance: FinanceBalance
    months: list[IncomeMonth]


@dataclass(frozen=True, slots=True)
class FinanceMutation:
    submission_id: UUID
    generation: UUID
