from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Path, Response
from pydantic import BaseModel, Field

from rutina.features.finance.service import FinanceService
from rutina.features.finance.types import FinanceMutation, IncomeDraft, RefundDraft
from rutina.features.purchases.router import Credentials, token_from
from rutina.features.purchases.schemas import (
    CalendarDate,
    IncomeResponse,
    PositiveId,
    PurchaseComment,
    RefundResponse,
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


class RefundCommand(IncomeCommand):
    version: PositiveId


class SaveRefund(RefundCommand):
    amount_kopecks: PositiveId
    received_on: CalendarDate

    def draft(self) -> RefundDraft:
        return RefundDraft(self.amount_kopecks, self.received_on)


class RefundResult(BaseModel):
    id: int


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

    @router.get("/purchases/{purchase_id}/refunds/{refund_id}")
    async def get_refund(
        purchase_id: IncomeId,
        refund_id: IncomeId,
        credentials: Credentials,
        response: Response,
        generation: UUID,
    ) -> RefundResponse:
        return RefundResponse.model_validate(
            await service.refund_details(
                token_from(credentials, response), purchase_id, refund_id, generation
            )
        )

    @router.post("/purchases/{purchase_id}/refunds", status_code=201)
    async def create_refund(
        purchase_id: IncomeId,
        body: SaveRefund,
        credentials: Credentials,
        response: Response,
    ) -> RefundResult:
        return RefundResult(
            id=await service.save_refund(
                token_from(credentials, response),
                body.command(),
                purchase_id,
                body.version,
                body.draft(),
            )
        )

    @router.post("/purchases/{purchase_id}/refunds/{refund_id}/edit")
    async def edit_refund(
        purchase_id: IncomeId,
        refund_id: IncomeId,
        body: SaveRefund,
        credentials: Credentials,
        response: Response,
    ) -> RefundResult:
        return RefundResult(
            id=await service.save_refund(
                token_from(credentials, response),
                body.command(),
                purchase_id,
                body.version,
                body.draft(),
                refund_id=refund_id,
            )
        )

    @router.post("/purchases/{purchase_id}/refunds/{refund_id}/delete")
    async def delete_refund(
        purchase_id: IncomeId,
        refund_id: IncomeId,
        body: RefundCommand,
        credentials: Credentials,
        response: Response,
    ) -> RefundResult:
        return RefundResult(
            id=await service.save_refund(
                token_from(credentials, response),
                body.command(),
                purchase_id,
                body.version,
                None,
                refund_id=refund_id,
            )
        )

    return router
