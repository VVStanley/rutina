from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, Response, Security
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from rutina.errors import ErrorResponse
from rutina.features.purchases.categories import (
    CategoryCursor,
    CategoryEntry,
    CategoryService,
    ChangeCategory,
    CreateCategory,
)

PositiveID = Annotated[int, Field(strict=True, gt=0, le=2**63 - 1)]
CategoryName = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, pattern=r"^[^\x00]+$")
]


class CursorBody(BaseModel):
    home_id: PositiveID
    generation: UUID
    revision: int = Field(strict=True, ge=0, le=2**63 - 1)


class SyncBody(BaseModel):
    cursor: CursorBody | None = None


class SyncResponse(BaseModel):
    cursor: CursorBody
    full: bool
    categories: list[CategoryEntry]
    removed_ids: list[int]


class CreateBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    action: Literal["create"]
    submission_id: UUID
    name: CategoryName
    parent_id: PositiveID | None = None
    generation: UUID | None = None


class ExistingBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    submission_id: UUID
    id: PositiveID
    version: PositiveID
    generation: UUID


class RenameBody(ExistingBody):
    action: Literal["rename"]
    name: CategoryName


class DeleteBody(ExistingBody):
    action: Literal["delete"]


class MutationResponse(BaseModel):
    id: int


def build_category_router(service: CategoryService) -> APIRouter:
    router = APIRouter(
        prefix="/categories",
        tags=["categories"],
        responses={code: {"model": ErrorResponse} for code in (401, 403, 404, 409, 422, 500, 503)},
    )
    bearer = HTTPBearer(auto_error=False)

    @router.post("/sync")
    async def sync(
        body: SyncBody,
        response: Response,
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
    ) -> SyncResponse:
        token = credentials.credentials if credentials is not None else None
        cursor = body.cursor
        current = await service.sync(
            token,
            CategoryCursor(cursor.home_id, cursor.generation, cursor.revision) if cursor else None,
        )
        response.headers["Cache-Control"] = "no-store"
        return SyncResponse(
            cursor=CursorBody(
                home_id=current.cursor.home_id,
                generation=current.cursor.generation,
                revision=current.cursor.revision,
            ),
            full=current.full,
            categories=current.categories,
            removed_ids=current.removed_ids,
        )

    @router.post("/mutations")
    async def mutate(
        body: Annotated[CreateBody | RenameBody | DeleteBody, Field(discriminator="action")],
        response: Response,
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
    ) -> MutationResponse:
        token = credentials.credentials if credentials is not None else None
        command = (
            CreateCategory(body.name, body.parent_id, body.generation)
            if isinstance(body, CreateBody)
            else ChangeCategory(
                body.id,
                body.version,
                body.generation,
                body.name if isinstance(body, RenameBody) else None,
            )
        )
        category_id = await service.apply(token, body.submission_id, command)
        response.headers["Cache-Control"] = "no-store"
        return MutationResponse(id=category_id)

    return router
