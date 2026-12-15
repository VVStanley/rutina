import logging
from collections.abc import Awaitable, Callable
from uuid import uuid4

from fastapi import Request, Response, status
from fastapi.responses import JSONResponse

from rutina.errors import AppError, ErrorCode, ErrorResponse

REQUEST_ID_HEADER = "X-Request-ID"
logger = logging.getLogger(__name__)

APP_ERROR_STATUS = {
    ErrorCode.INVALID_REQUEST: status.HTTP_422_UNPROCESSABLE_CONTENT,
    ErrorCode.DATABASE_UNAVAILABLE: status.HTTP_503_SERVICE_UNAVAILABLE,
    ErrorCode.AUTH_INVALID_CREDENTIALS: status.HTTP_401_UNAUTHORIZED,
    ErrorCode.AUTH_INVALID_SESSION: status.HTTP_401_UNAUTHORIZED,
    ErrorCode.AUTH_INACTIVE_ACCOUNT: status.HTTP_403_FORBIDDEN,
    ErrorCode.AUTH_HOME_FORBIDDEN: status.HTTP_403_FORBIDDEN,
    ErrorCode.AUTH_RATE_LIMITED: status.HTTP_429_TOO_MANY_REQUESTS,
    ErrorCode.HOME_TIME_ZONE_MISSING: status.HTTP_409_CONFLICT,
    ErrorCode.FAMILY_CARD_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.FAMILY_CARD_IN_USE: status.HTTP_409_CONFLICT,
    ErrorCode.FAMILY_CARD_SUBMISSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.CATEGORY_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.CATEGORY_PARENT_INVALID: status.HTTP_409_CONFLICT,
    ErrorCode.CATEGORY_HAS_CHILDREN: status.HTTP_409_CONFLICT,
    ErrorCode.CATEGORY_IN_USE: status.HTTP_409_CONFLICT,
    ErrorCode.CATEGORY_VERSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_HOME_NOT_CONFIGURED: status.HTTP_403_FORBIDDEN,
    ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_DATE_OUT_OF_RANGE: status.HTTP_422_UNPROCESSABLE_CONTENT,
    ErrorCode.PURCHASE_RESULT_UNAVAILABLE: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.INCOME_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.FINANCE_VERSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_VERSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.PURCHASE_DELETE_FORBIDDEN: status.HTTP_403_FORBIDDEN,
    ErrorCode.NOTE_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.NOTE_VERSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.TASK_NOT_FOUND: status.HTTP_404_NOT_FOUND,
    ErrorCode.TASK_VERSION_CONFLICT: status.HTTP_409_CONFLICT,
    ErrorCode.TASK_RECIPIENT_UNAVAILABLE: status.HTTP_409_CONFLICT,
    ErrorCode.TASK_DATE_OUT_OF_RANGE: status.HTTP_422_UNPROCESSABLE_CONTENT,
    ErrorCode.TASK_NEXT_REPEAT_CHANGED: status.HTTP_409_CONFLICT,
}


def configure_logging() -> None:
    logging.basicConfig(level=logging.INFO, format="level=%(levelname)s %(message)s")


async def invalid_request(_request: Request, _error: Exception) -> JSONResponse:
    return JSONResponse(
        status_code=status.HTTP_422_UNPROCESSABLE_CONTENT,
        content=ErrorResponse(code=ErrorCode.INVALID_REQUEST).model_dump(mode="json"),
    )


async def observe_request(
    request: Request, call_next: Callable[[Request], Awaitable[Response]]
) -> Response:
    request_id = uuid4().hex
    request.state.request_id = request_id

    try:
        response = await call_next(request)
    except AppError as error:
        response = JSONResponse(
            status_code=APP_ERROR_STATUS[error.code],
            content=ErrorResponse(code=error.code).model_dump(mode="json"),
        )
        if error.code == ErrorCode.AUTH_INVALID_SESSION:
            response.headers["WWW-Authenticate"] = "Bearer"
        logger.warning(
            "event=request_finished request_id=%s status=%d code=%s",
            request_id,
            response.status_code,
            error.code,
        )
    except Exception as error:
        response = JSONResponse(
            status_code=status.HTTP_500_INTERNAL_SERVER_ERROR,
            content=ErrorResponse(code=ErrorCode.INTERNAL_ERROR).model_dump(mode="json"),
        )
        logger.error(
            "event=request_finished request_id=%s status=%d code=%s exception_type=%s",
            request_id,
            response.status_code,
            ErrorCode.INTERNAL_ERROR,
            type(error).__name__,
        )
    else:
        logger.info(
            "event=request_finished request_id=%s status=%d", request_id, response.status_code
        )

    response.headers[REQUEST_ID_HEADER] = request_id
    return response
