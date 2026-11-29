from rutina.errors import AppError, ErrorCode


class InvalidCredentialsError(AppError):
    code = ErrorCode.AUTH_INVALID_CREDENTIALS


class InvalidSessionError(AppError):
    code = ErrorCode.AUTH_INVALID_SESSION


class InactiveAccountError(AppError):
    code = ErrorCode.AUTH_INACTIVE_ACCOUNT


class HomeForbiddenError(AppError):
    code = ErrorCode.AUTH_HOME_FORBIDDEN


class LoginRateLimitedError(AppError):
    code = ErrorCode.AUTH_RATE_LIMITED
