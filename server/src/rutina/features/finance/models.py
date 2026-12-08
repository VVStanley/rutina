from datetime import date

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    Date,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    Index,
    PrimaryKeyConstraint,
    Text,
    UniqueConstraint,
    text,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base


class Income(Base):
    __tablename__ = "incomes"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_incomes"),
        ForeignKeyConstraint(
            ("home_id", "category_id"),
            ("categories.home_id", "categories.id"),
            name="fk_incomes_home_category",
        ),
        CheckConstraint("amount_kopecks > 0", name="ck_incomes_amount_positive"),
        CheckConstraint("version > 0", name="ck_incomes_version_positive"),
        Index("ix_incomes_home_date_id", "home_id", "received_on", "id"),
        Index("ix_incomes_home_category", "home_id", "category_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger)
    category_id: Mapped[int] = mapped_column(BigInteger)
    amount_kopecks: Mapped[int] = mapped_column(BigInteger)
    received_on: Mapped[date] = mapped_column(Date)
    comment: Mapped[str | None] = mapped_column(Text)
    version: Mapped[int] = mapped_column(BigInteger, server_default=text("1"))


class IncomeSyncChange(Base):
    __tablename__ = "income_sync_changes"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "month", "income_id", name="pk_income_sync_changes"),
        CheckConstraint("revision > 0", name="ck_income_sync_changes_revision"),
        CheckConstraint("extract(day from month) = 1", name="ck_income_sync_changes_month"),
        Index("ix_income_sync_changes_home_month_revision", "home_id", "month", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("purchase_sync_state.home_id", name="fk_income_sync_changes_home_id")
    )
    month: Mapped[date] = mapped_column(Date)
    income_id: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)


class Refund(Base):
    __tablename__ = "refunds"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_refunds"),
        ForeignKeyConstraint(
            ("home_id", "purchase_id"),
            ("purchases.home_id", "purchases.id"),
            name="fk_refunds_home_purchase",
        ),
        UniqueConstraint("home_id", "purchase_id", name="uq_refunds_home_purchase"),
        CheckConstraint("amount_kopecks > 0", name="ck_refunds_amount_positive"),
        CheckConstraint("version > 0", name="ck_refunds_version_positive"),
        Index("ix_refunds_home_date_id", "home_id", "received_on", "id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger)
    purchase_id: Mapped[int] = mapped_column(BigInteger)
    amount_kopecks: Mapped[int] = mapped_column(BigInteger)
    received_on: Mapped[date] = mapped_column(Date)
    version: Mapped[int] = mapped_column(BigInteger, server_default=text("1"))


class RefundSyncChange(Base):
    __tablename__ = "refund_sync_changes"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "month", "refund_id", name="pk_refund_sync_changes"),
        CheckConstraint("revision > 0", name="ck_refund_sync_changes_revision"),
        CheckConstraint("extract(day from month) = 1", name="ck_refund_sync_changes_month"),
        Index("ix_refund_sync_changes_home_month_revision", "home_id", "month", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("purchase_sync_state.home_id", name="fk_refund_sync_changes_home_id")
    )
    month: Mapped[date] = mapped_column(Date)
    refund_id: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)
