from rutina.errors import AppError, ErrorCode


class HomeNotConfiguredError(AppError):
    code = ErrorCode.PURCHASE_HOME_NOT_CONFIGURED


class CategoryUnavailableError(AppError):
    code = ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE


class RecipientUnavailableError(AppError):
    code = ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE


class DateOutOfRangeError(AppError):
    code = ErrorCode.PURCHASE_DATE_OUT_OF_RANGE


class ResultUnavailableError(AppError):
    code = ErrorCode.PURCHASE_RESULT_UNAVAILABLE


class PurchaseNotFoundError(AppError):
    code = ErrorCode.PURCHASE_NOT_FOUND


class PurchaseVersionConflictError(AppError):
    code = ErrorCode.PURCHASE_VERSION_CONFLICT


class PurchaseDeleteForbiddenError(AppError):
    code = ErrorCode.PURCHASE_DELETE_FORBIDDEN


class CategoryNotFoundError(AppError):
    code = ErrorCode.CATEGORY_NOT_FOUND


class CategoryParentInvalidError(AppError):
    code = ErrorCode.CATEGORY_PARENT_INVALID


class CategoryHasChildrenError(AppError):
    code = ErrorCode.CATEGORY_HAS_CHILDREN


class CategoryInUseError(AppError):
    code = ErrorCode.CATEGORY_IN_USE


class CategoryVersionConflictError(AppError):
    code = ErrorCode.CATEGORY_VERSION_CONFLICT
