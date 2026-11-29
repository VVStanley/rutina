from typing import Annotated

from fastapi import APIRouter, Request, Response, Security
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

from rutina.errors import ErrorResponse
from rutina.features.auth.schemas import LoginRequest, LoginResponse, SessionResponse
from rutina.features.auth.service import AuthService
from rutina.observability import REQUEST_ID_HEADER

NO_CACHE = "no-store"


def build_auth_router(service: AuthService) -> APIRouter:
    request_id = {REQUEST_ID_HEADER: {"schema": {"type": "string"}}}
    router = APIRouter(
        prefix="/auth",
        tags=["auth"],
        responses={
            200: {"headers": request_id},
            401: {
                "model": ErrorResponse,
                "description": "Invalid credentials or session",
                "headers": request_id,
            },
            403: {"model": ErrorResponse, "description": "Access denied", "headers": request_id},
            500: {"model": ErrorResponse, "description": "Internal error", "headers": request_id},
            503: {
                "model": ErrorResponse,
                "description": "Database unavailable",
                "headers": request_id,
            },
        },
    )
    bearer = HTTPBearer(auto_error=False)

    @router.post(
        "/login",
        responses={
            422: {"model": ErrorResponse, "description": "Invalid request", "headers": request_id},
            429: {
                "model": ErrorResponse,
                "description": "Too many attempts",
                "headers": request_id,
            },
        },
    )
    async def login(body: LoginRequest, request: Request, response: Response) -> LoginResponse:
        source_ip = request.client.host if request.client is not None else "unknown"
        issued = await service.login(body.email, body.password.get_secret_value(), source_ip)
        response.headers["Cache-Control"] = NO_CACHE
        return LoginResponse(account_id=issued.account_id, token=issued.token)

    @router.get("/session")
    async def session(
        credentials: Annotated[HTTPAuthorizationCredentials | None, Security(bearer)],
        response: Response,
    ) -> SessionResponse:
        token = credentials.credentials if credentials is not None else None
        current = await service.session_context(token)
        response.headers["Cache-Control"] = NO_CACHE
        return SessionResponse(
            account_id=current.account_id,
            home_id=current.home_id,
            role=current.role,
            expires_at=current.expires_at,
        )

    return router
