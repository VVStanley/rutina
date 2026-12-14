from typing import Annotated

from fastapi import APIRouter, Path, Query, Response, Security, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from rutina.errors import ErrorResponse
from rutina.features.purchases.schemas import (
    ChangePurchaseLinks,
    ChangePurchaseStatusRequest,
    ChangePurchaseStatusResponse,
    ConfirmPurchaseRequest,
    CreateLinkedPurchase,
    CreatePlanRequest,
    CreatePurchaseRequest,
    DeletePurchaseRequest,
    DeletePurchaseResponse,
    EditPlanRequest,
    EditPurchaseRequest,
    EditPurchaseResponse,
    LinkDigest,
    PurchaseChoicesResponse,
    PurchaseDetailsResponse,
    PurchaseFormResponse,
    PurchaseLinksResponse,
    PurchaseListResponse,
    PurchaseResponse,
    PurchaseSubmissionResponse,
    PurchaseSyncInput,
    PurchaseSyncResponse,
    TaskPurchasesResponse,
)
from rutina.features.purchases.service import PurchaseService
from rutina.features.purchases.types import MAX_AMOUNT_KOPECKS, PurchaseLinkCommand, PurchaseVersion
from rutina.observability import REQUEST_ID_HEADER

bearer = HTTPBearer(auto_error=False)
Credentials = Annotated[HTTPAuthorizationCredentials | None, Security(bearer)]
PurchaseId = Annotated[int, Path(gt=0, le=MAX_AMOUNT_KOPECKS)]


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

    @router.post("/sync")
    async def sync_purchases(
        payload: PurchaseSyncInput, credentials: Credentials, response: Response
    ) -> PurchaseSyncResponse:
        result = await service.sync(token_from(credentials, response), payload.request())
        return PurchaseSyncResponse.from_result(result)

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
        credentials: Credentials,
        response: Response,
        body: CreatePlanRequest | CreatePurchaseRequest,
        include_plans: bool = False,
    ) -> PurchaseResponse:
        item = await service.create(
            token_from(credentials, response),
            body.submission_id,
            body.draft(),
            category_generation=body.category_generation,
            include_plans=include_plans,
        )
        return PurchaseResponse.model_validate(item)

    @router.get("/by-task/{task_id}")
    async def task_purchases(
        task_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        select_free: bool = False,
        known_digest: LinkDigest | None = None,
    ) -> TaskPurchasesResponse:
        result = await service.task_purchases(
            token_from(credentials, response),
            task_id,
            select_free=select_free,
            known_digest=known_digest,
        )
        return TaskPurchasesResponse.model_validate(result)

    @router.get("/by-task/{task_id}/choices")
    async def task_purchase_choices(
        task_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        after: Annotated[int, Query(ge=0, le=MAX_AMOUNT_KOPECKS)] = 0,
    ) -> PurchaseChoicesResponse:
        result = await service.task_purchase_choices(
            token_from(credentials, response), task_id, after
        )
        return PurchaseChoicesResponse.model_validate(result)

    @router.post("/linked")
    async def create_linked_purchase(
        credentials: Credentials, response: Response, body: CreateLinkedPurchase
    ) -> PurchaseResponse:
        purchase = body.purchase
        item = await service.create(
            token_from(credentials, response),
            purchase.submission_id,
            purchase.draft(),
            category_generation=purchase.category_generation,
            include_plans=True,
            linked_task=(body.task_id, body.generation),
        )
        return PurchaseResponse.model_validate(item)

    @router.post("/task-links")
    async def change_task_links(
        credentials: Credentials, response: Response, body: ChangePurchaseLinks
    ) -> PurchaseLinksResponse:
        await service.set_task_links(
            token_from(credentials, response),
            PurchaseLinkCommand(
                body.task_id,
                body.submission_id,
                body.generation,
                tuple(PurchaseVersion(item.id, item.version) for item in body.purchases),
                body.attach,
            ),
        )
        return PurchaseLinksResponse()

    @router.get(
        "/{purchase_id}",
        responses={404: {"model": ErrorResponse, "description": "Purchase unavailable"}},
    )
    async def purchase_details(
        purchase_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        include_plans: bool = False,
    ) -> PurchaseDetailsResponse:
        details = await service.details(
            token_from(credentials, response), purchase_id, include_plans=include_plans
        )
        return PurchaseDetailsResponse.model_validate(details)

    @router.post(
        "/{purchase_id}/edit",
        responses={
            404: {"model": ErrorResponse, "description": "Purchase unavailable"},
            409: {"model": ErrorResponse, "description": "Conflict or submission unavailable"},
            422: {"model": ErrorResponse, "description": "Invalid purchase fields or date"},
        },
    )
    async def edit_purchase(
        purchase_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        body: EditPlanRequest | EditPurchaseRequest,
        include_plans: bool = False,
    ) -> EditPurchaseResponse:
        details = await service.edit(
            token_from(credentials, response),
            purchase_id,
            body.submission_id,
            body.expected_version,
            body.draft(),
            expected_generation=body.expected_generation,
            include_plans=include_plans,
        )
        return EditPurchaseResponse(
            details=PurchaseDetailsResponse.model_validate(details) if details is not None else None
        )

    @router.post(
        "/{purchase_id}/delete",
        responses={
            403: {"model": ErrorResponse, "description": "Deletion forbidden or home unavailable"},
            404: {"model": ErrorResponse, "description": "Purchase unavailable"},
            409: {"model": ErrorResponse, "description": "Conflict or submission unavailable"},
        },
    )
    async def delete_purchase(
        purchase_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        body: DeletePurchaseRequest,
        include_plans: bool = False,
    ) -> DeletePurchaseResponse:
        await service.delete(
            token_from(credentials, response),
            purchase_id,
            body.submission_id,
            body.expected_version,
            expected_generation=body.expected_generation,
            include_plans=include_plans,
        )
        return DeletePurchaseResponse()

    @router.post("/{purchase_id}/confirm")
    async def confirm_purchase(
        purchase_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        body: ConfirmPurchaseRequest,
    ) -> ChangePurchaseStatusResponse:
        result = await service.transition(
            token_from(credentials, response),
            purchase_id,
            body.submission_id,
            body.expected_version,
            body.expected_generation,
            confirmation=(body.amount_kopecks, body.purchased_on),
        )
        return ChangePurchaseStatusResponse.model_validate(result, from_attributes=True)

    @router.post("/{purchase_id}/unconfirm")
    async def unconfirm_purchase(
        purchase_id: PurchaseId,
        credentials: Credentials,
        response: Response,
        body: ChangePurchaseStatusRequest,
    ) -> ChangePurchaseStatusResponse:
        result = await service.transition(
            token_from(credentials, response),
            purchase_id,
            body.submission_id,
            body.expected_version,
            body.expected_generation,
            confirmation=None,
        )
        return ChangePurchaseStatusResponse.model_validate(result, from_attributes=True)

    return router
