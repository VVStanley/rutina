from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Path, Response
from pydantic import BaseModel, Field

from rutina.features.finance.service import FinanceService
from rutina.features.finance.types import FinanceMutation, IncomeDraft
from rutina.features.purchases.router import Credentials, token_from
from rutina.features.purchases.schemas import (
    CalendarDate,
    IncomeResponse,
    PositiveId,
    PurchaseComment,
)
from rutina.features.purchases.types import MAX_AMOUNT_KOPECKS

IncomeId = Annotated[int, Path(gt=0, le=MAX_AMOUNT_KOPECKS)]


class IncomeCommand(BaseModel):
    submission_id: UUID
    generation: UUID

    def command(self) -> FinanceMutation:
        return FinanceMutation(self.submission_id, self.generation)


class SaveIncome(IncomeCommand):
    amount_kopecks: PositiveId
    received_on: CalendarDate
    category_id: PositiveId
    comment: PurchaseComment | None = None

    def draft(self) -> IncomeDraft:
        return IncomeDraft(
            self.amount_kopecks, self.received_on, self.category_id, self.comment or None
        )


class EditIncome(SaveIncome):
    version: PositiveId


class DeleteIncome(IncomeCommand):
    version: PositiveId


class CorrectOpening(IncomeCommand):
    version: PositiveId
    amount_kopecks: int = Field(strict=True, ge=-MAX_AMOUNT_KOPECKS - 1, le=MAX_AMOUNT_KOPECKS)


class IncomeResult(BaseModel):
    id: int


class OpeningResult(BaseModel):
    version: int


def build_finance_router(service: FinanceService) -> APIRouter:
    router = APIRouter(prefix="/finance", tags=["finance"])

    @router.get("/incomes/{income_id}")
    async def get_income(
        income_id: IncomeId,
        credentials: Credentials,
        response: Response,
        generation: UUID | None = None,
    ) -> IncomeResponse:
        return IncomeResponse.model_validate(
            await service.details(token_from(credentials, response), income_id, generation)
        )

    @router.post("/incomes", status_code=201)
    async def create_income(
        body: SaveIncome, credentials: Credentials, response: Response
    ) -> IncomeResult:
        return IncomeResult(
            id=await service.save_income(
                token_from(credentials, response), body.command(), body.draft()
            )
        )

    @router.post("/incomes/{income_id}/edit")
    async def edit_income(
        income_id: IncomeId, body: EditIncome, credentials: Credentials, response: Response
    ) -> IncomeResult:
        return IncomeResult(
            id=await service.save_income(
                token_from(credentials, response),
                body.command(),
                body.draft(),
                income_id=income_id,
                version=body.version,
            )
        )

    @router.post("/incomes/{income_id}/delete")
    async def delete_income(
        income_id: IncomeId, body: DeleteIncome, credentials: Credentials, response: Response
    ) -> IncomeResult:
        return IncomeResult(
            id=await service.save_income(
                token_from(credentials, response),
                body.command(),
                None,
                income_id=income_id,
                version=body.version,
            )
        )

    @router.post("/opening-balance")
    async def correct_opening(
        body: CorrectOpening, credentials: Credentials, response: Response
    ) -> OpeningResult:
        return OpeningResult(
            version=await service.correct_opening(
                token_from(credentials, response),
                body.command(),
                body.version,
                body.amount_kopecks,
            )
        )

    return router
