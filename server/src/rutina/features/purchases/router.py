from typing import Annotated

from fastapi import APIRouter, Response, Security, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from rutina.errors import ErrorResponse
from rutina.features.purchases.schemas import (
    CreatePurchaseRequest,
    PurchaseFormResponse,
    PurchaseListResponse,
    PurchaseResponse,
    PurchaseSubmissionResponse,
)
from rutina.features.purchases.service import PurchaseService
from rutina.observability import REQUEST_ID_HEADER

bearer = HTTPBearer(auto_error=False)
Credentials = Annotated[HTTPAuthorizationCredentials | None, Security(bearer)]


def token_from(credentials: HTTPAuthorizationCredentials | None, response: Response) -> str | None:
    response.headers["Cache-Control"] = "no-store"
    return credentials.credentials if credentials is not None else None


def build_purchase_router(service: PurchaseService) -> APIRouter:
    request_id = {REQUEST_ID_HEADER: {"schema": {"type": "string"}}}
    router = APIRouter(
        prefix="/purchases",
        tags=["purchases"],
        responses={
            200: {"headers": request_id},
            401: {"model": ErrorResponse, "description": "Invalid session", "headers": request_id},
            403: {
                "model": ErrorResponse,
                "description": "Inactive account or home not configured",
                "headers": request_id,
            },
            500: {"model": ErrorResponse, "description": "Internal error", "headers": request_id},
            503: {
                "model": ErrorResponse,
                "description": "Database unavailable",
                "headers": request_id,
            },
        },
    )

    @router.get("")
    async def list_purchases(credentials: Credentials, response: Response) -> PurchaseListResponse:
        items = await service.list(token_from(credentials, response))
        return PurchaseListResponse(
            purchases=[PurchaseResponse.model_validate(item) for item in items]
        )

    @router.get("/form")
    async def purchase_form(credentials: Credentials, response: Response) -> PurchaseFormResponse:
        form = await service.form(token_from(credentials, response))
        return PurchaseFormResponse.model_validate(form)

    @router.post(
        "/submissions",
        status_code=status.HTTP_201_CREATED,
        responses={201: {"headers": request_id}},
    )
    async def issue_submission(
        credentials: Credentials, response: Response
    ) -> PurchaseSubmissionResponse:
        return PurchaseSubmissionResponse(
            submission_id=await service.issue_submission(token_from(credentials, response))
        )

    @router.post(
        "",
        responses={
            409: {
                "model": ErrorResponse,
                "description": "Submission result, category or recipient unavailable",
                "headers": request_id,
            },
            422: {
                "model": ErrorResponse,
                "description": "Invalid fields or actual date outside accounting period",
                "headers": request_id,
            },
        },
    )
    async def create_purchase(
        credentials: Credentials, response: Response, body: CreatePurchaseRequest
    ) -> PurchaseResponse:
        item = await service.create(
            token_from(credentials, response), body.submission_id, body.draft()
        )
        return PurchaseResponse.model_validate(item)

    return router
