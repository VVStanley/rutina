from datetime import datetime

from pydantic import BaseModel, Field, SecretStr

from rutina.features.auth.credentials import MAX_LOGIN_EMAIL_LENGTH, MAX_PASSWORD_LENGTH
from rutina.features.auth.types import AccountRole


class LoginRequest(BaseModel):
    email: str = Field(min_length=1, max_length=MAX_LOGIN_EMAIL_LENGTH, pattern=r"^[^\x00]+$")
    password: SecretStr = Field(min_length=1, max_length=MAX_PASSWORD_LENGTH)


class LoginResponse(BaseModel):
    account_id: int
    token: str = Field(pattern=r"^[A-Za-z0-9_-]{43}$")


class SessionResponse(BaseModel):
    account_id: int
    home_id: int
    role: AccountRole
    expires_at: datetime
