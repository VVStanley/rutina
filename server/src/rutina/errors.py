from enum import StrEnum
from typing import ClassVar

from pydantic import BaseModel


class ErrorCode(StrEnum):
    DATABASE_UNAVAILABLE = "database_unavailable"
    INTERNAL_ERROR = "internal_error"
    INVALID_REQUEST = "invalid_request"
    AUTH_INVALID_CREDENTIALS = "auth_invalid_credentials"
    AUTH_INVALID_SESSION = "auth_invalid_session"
    AUTH_INACTIVE_ACCOUNT = "auth_inactive_account"
    AUTH_HOME_FORBIDDEN = "auth_home_forbidden"
    AUTH_RATE_LIMITED = "auth_rate_limited"


class AppError(Exception):
    code: ClassVar[ErrorCode]


class ErrorResponse(BaseModel):
    code: ErrorCode
