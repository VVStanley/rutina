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
    HOME_TIME_ZONE_MISSING = "home_time_zone_missing"
    FAMILY_CARD_NOT_FOUND = "family_card_not_found"
    FAMILY_CARD_IN_USE = "family_card_in_use"
    FAMILY_CARD_SUBMISSION_CONFLICT = "family_card_submission_conflict"
    CATEGORY_NOT_FOUND = "category_not_found"
    CATEGORY_PARENT_INVALID = "category_parent_invalid"
    CATEGORY_HAS_CHILDREN = "category_has_children"
    CATEGORY_IN_USE = "category_in_use"
    CATEGORY_VERSION_CONFLICT = "category_version_conflict"
    PURCHASE_HOME_NOT_CONFIGURED = "purchase_home_not_configured"
    PURCHASE_CATEGORY_UNAVAILABLE = "purchase_category_unavailable"
    PURCHASE_RECIPIENT_UNAVAILABLE = "purchase_recipient_unavailable"
    PURCHASE_DATE_OUT_OF_RANGE = "purchase_date_out_of_range"
    PURCHASE_RESULT_UNAVAILABLE = "purchase_result_unavailable"
    PURCHASE_NOT_FOUND = "purchase_not_found"
    PURCHASE_VERSION_CONFLICT = "purchase_version_conflict"
    PURCHASE_DELETE_FORBIDDEN = "purchase_delete_forbidden"
    INCOME_NOT_FOUND = "income_not_found"
    FINANCE_VERSION_CONFLICT = "finance_version_conflict"
    NOTE_NOT_FOUND = "note_not_found"
    NOTE_VERSION_CONFLICT = "note_version_conflict"
    TASK_NOT_FOUND = "task_not_found"
    TASK_VERSION_CONFLICT = "task_version_conflict"
    TASK_RECIPIENT_UNAVAILABLE = "task_recipient_unavailable"
    TASK_DATE_OUT_OF_RANGE = "task_date_out_of_range"
    TASK_NEXT_REPEAT_CHANGED = "task_next_repeat_changed"


class AppError(Exception):
    code: ClassVar[ErrorCode]


class ErrorResponse(BaseModel):
    code: ErrorCode
