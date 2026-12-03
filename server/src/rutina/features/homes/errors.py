from rutina.errors import AppError, ErrorCode


class HomeTimeZoneMissingError(AppError):
    code = ErrorCode.HOME_TIME_ZONE_MISSING


class FamilyCardNotFoundError(AppError):
    code = ErrorCode.FAMILY_CARD_NOT_FOUND


class FamilyCardInUseError(AppError):
    code = ErrorCode.FAMILY_CARD_IN_USE


class FamilyCardSubmissionConflictError(AppError):
    code = ErrorCode.FAMILY_CARD_SUBMISSION_CONFLICT


class HomeCreationError(AppError):
    code = ErrorCode.INVALID_REQUEST
