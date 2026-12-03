from datetime import date
from typing import Annotated
from uuid import UUID

from fastapi import APIRouter, Response, Security
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer
from pydantic import BaseModel, Field, StringConstraints

from rutina.errors import ErrorResponse
from rutina.features.homes.service import FamilyMember, HomeService, HomeState
from rutina.features.homes.types import FamilyCardKind


class HomeSetupRequest(BaseModel):
    opening_balance_kopecks: int = Field(strict=True, ge=-(2**63), le=2**63 - 1)


class HomeStateResponse(BaseModel):
    time_zone: str | None
    opening_balance_kopecks: int | None
    accounting_starts_on: date | None
    can_manage: bool

    @classmethod
    def from_state(cls, state: HomeState) -> "HomeStateResponse":
        return cls(
            time_zone=state.time_zone,
            opening_balance_kopecks=state.opening_balance_kopecks,
            accounting_starts_on=state.accounting_starts_on,
            can_manage=state.can_manage,
        )


class FamilyCardRequest(BaseModel):
    request_id: UUID
    name: Annotated[
        str, StringConstraints(strip_whitespace=True, min_length=1, pattern=r"^[^\x00]+$")
    ]
    kind: FamilyCardKind


class FamilyCardResponse(BaseModel):
    id: int
    name: str
    kind: FamilyCardKind | None
    has_account: bool

    @classmethod
    def from_member(cls, member: FamilyMember) -> "FamilyCardResponse":
        return cls(id=member.id, name=member.name, kind=member.kind, has_account=member.has_account)


class FamilyCardsResponse(BaseModel):
    cards: list[FamilyCardResponse]


def build_home_router(service: HomeService) -> APIRouter:
    router = APIRouter(
        prefix="/home",
        tags=["home"],
        responses={
            401: {"model": ErrorResponse, "description": "Invalid session"},
            403: {"model": ErrorResponse, "description": "Access denied"},
            500: {"model": ErrorResponse, "description": "Internal error"},
            503: {"model": ErrorResponse, "description": "Database unavailable"},
        },
    )
    bearer = HTTPBearer(auto_error=False)

    @router.get("")
    async def state(
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
        response: Response,
    ) -> HomeStateResponse:
        token = credentials.credentials if credentials is not None else None
        current = await service.state(token)
        response.headers["Cache-Control"] = "no-store"
        return HomeStateResponse.from_state(current)

    @router.put(
        "/setup",
        description="Save the first opening balance and return the stored home state on retries.",
        responses={
            409: {"model": ErrorResponse, "description": "Home time zone is missing"},
            422: {"model": ErrorResponse, "description": "Invalid request"},
        },
    )
    async def setup(
        body: HomeSetupRequest,
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
        response: Response,
    ) -> HomeStateResponse:
        token = credentials.credentials if credentials is not None else None
        current = await service.setup(token, body.opening_balance_kopecks)
        response.headers["Cache-Control"] = "no-store"
        return HomeStateResponse.from_state(current)

    @router.get("/family")
    async def cards(
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
        response: Response,
    ) -> FamilyCardsResponse:
        token = credentials.credentials if credentials is not None else None
        members = await service.cards(token)
        response.headers["Cache-Control"] = "no-store"
        return FamilyCardsResponse(
            cards=[FamilyCardResponse.from_member(member) for member in members]
        )

    @router.post(
        "/family", responses={409: {"model": ErrorResponse}, 422: {"model": ErrorResponse}}
    )
    async def add_card(
        body: FamilyCardRequest,
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
        response: Response,
    ) -> FamilyCardResponse:
        token = credentials.credentials if credentials is not None else None
        member = await service.add_card(token, body.request_id, body.name, body.kind)
        response.headers["Cache-Control"] = "no-store"
        return FamilyCardResponse.from_member(member)

    @router.delete(
        "/family/{card_id}",
        status_code=204,
        responses={
            404: {"model": ErrorResponse},
            409: {"model": ErrorResponse},
            422: {"model": ErrorResponse},
        },
    )
    async def remove_card(
        card_id: Annotated[int, Field(gt=0, le=2**63 - 1)],
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
    ) -> Response:
        token = credentials.credentials if credentials is not None else None
        await service.remove_card(token, card_id)
        return Response(status_code=204, headers={"Cache-Control": "no-store"})

    return router
