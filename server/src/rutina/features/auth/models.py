from datetime import date, datetime

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    Date,
    DateTime,
    Enum,
    ForeignKey,
    Identity,
    Index,
    LargeBinary,
    PrimaryKeyConstraint,
    Text,
    UniqueConstraint,
)
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, relationship

from rutina.features.auth.types import AccountRole, AttemptKey


class Base(DeclarativeBase):
    pass


class Home(Base):
    __tablename__ = "homes"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_homes"),
        CheckConstraint("opening_balance_version > 0", name="ck_homes_opening_balance_version"),
        CheckConstraint(
            "(opening_balance_kopecks IS NULL) = (accounting_starts_on IS NULL)",
            name="ck_homes_accounting_pair",
        ),
        CheckConstraint(
            "accounting_starts_on IS NULL OR time_zone IS NOT NULL",
            name="ck_homes_accounting_time_zone",
        ),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    time_zone: Mapped[str | None] = mapped_column(Text)
    opening_balance_kopecks: Mapped[int | None] = mapped_column(BigInteger)
    opening_balance_version: Mapped[int] = mapped_column(BigInteger, server_default="1")
    accounting_starts_on: Mapped[date | None] = mapped_column(Date)


class Account(Base):
    __tablename__ = "accounts"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_accounts"),
        UniqueConstraint("normalized_email", name="uq_accounts_normalized_email"),
        UniqueConstraint("home_id", "id", name="uq_accounts_home_id_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_accounts_home_id")
    )
    normalized_email: Mapped[str] = mapped_column(Text)
    password_hash: Mapped[str] = mapped_column(Text)
    role: Mapped[AccountRole] = mapped_column(
        Enum(
            AccountRole,
            values_callable=lambda roles: [role.value for role in roles],
            native_enum=False,
            create_constraint=True,
            name="ck_accounts_role",
        )
    )
    is_active: Mapped[bool] = mapped_column(Boolean)


Index(
    "uq_accounts_administrator_home_id",
    Account.home_id,
    unique=True,
    postgresql_where=Account.role == AccountRole.ADMINISTRATOR,
)


class AuthSession(Base):
    __tablename__ = "sessions"
    __table_args__ = (PrimaryKeyConstraint("token_hash", name="pk_sessions"),)

    token_hash: Mapped[bytes] = mapped_column(LargeBinary, primary_key=True)
    account_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("accounts.id", name="fk_sessions_account_id")
    )
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    account: Mapped[Account] = relationship(lazy="raise")


class LoginAttemptCounter(Base):
    __tablename__ = "login_attempt_counters"
    __table_args__ = (
        PrimaryKeyConstraint("key_type", "key_value", name="pk_login_attempt_counters"),
        CheckConstraint("attempts >= 0", name="ck_login_attempt_counters_attempts"),
        Index("ix_login_attempt_counters_window_ends_at", "window_ends_at"),
    )

    key_type: Mapped[AttemptKey] = mapped_column(
        Enum(
            AttemptKey,
            values_callable=lambda keys: [key.value for key in keys],
            native_enum=False,
            create_constraint=True,
            name="ck_login_attempt_counters_key_type",
        ),
        primary_key=True,
    )
    key_value: Mapped[str] = mapped_column(Text, primary_key=True)
    attempts: Mapped[int]
    window_ends_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
