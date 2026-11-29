from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum


class AccountRole(StrEnum):
    ADMINISTRATOR = "administrator"
    MEMBER = "member"


class AttemptKey(StrEnum):
    EMAIL = "email"
    IP = "ip"


@dataclass(frozen=True, slots=True)
class SessionContext:
    account_id: int
    home_id: int
    role: AccountRole
    expires_at: datetime


@dataclass(frozen=True, slots=True)
class IssuedSession:
    account_id: int
    token: str
