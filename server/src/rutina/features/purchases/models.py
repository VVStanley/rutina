from datetime import date, datetime
from uuid import UUID

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    Date,
    DateTime,
    Enum,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    Index,
    LargeBinary,
    PrimaryKeyConstraint,
    Text,
    UniqueConstraint,
    Uuid,
    false,
    text,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base
from rutina.features.purchases.types import PurchaseStatus


class Category(Base):
    __tablename__ = "categories"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_categories"),
        UniqueConstraint("home_id", "id", name="uq_categories_home_id_id"),
        ForeignKeyConstraint(
            ("home_id", "parent_id"),
            ("categories.home_id", "categories.id"),
            name="fk_categories_home_parent",
        ),
        CheckConstraint("parent_id <> id", name="ck_categories_not_own_parent"),
        CheckConstraint("version > 0", name="ck_categories_version_positive"),
        Index("ix_categories_home_parent", "home_id", "parent_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_categories_home_id")
    )
    name: Mapped[str] = mapped_column(Text)
    parent_id: Mapped[int | None] = mapped_column(BigInteger)
    version: Mapped[int] = mapped_column(BigInteger, server_default=text("1"))


class CategorySyncChange(Base):
    __tablename__ = "category_sync_changes"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "category_id", name="pk_category_sync_changes"),
        CheckConstraint("revision > 0", name="ck_category_sync_changes_revision"),
        Index("ix_category_sync_changes_home_revision", "home_id", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger,
        ForeignKey("purchase_sync_state.home_id", name="fk_category_sync_changes_home_id"),
    )
    category_id: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)


class Purchase(Base):
    __tablename__ = "purchases"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_purchases"),
        UniqueConstraint("home_id", "id", name="uq_purchases_home_id_id"),
        ForeignKeyConstraint(
            ("home_id", "category_id"),
            ("categories.home_id", "categories.id"),
            name="fk_purchases_home_category",
        ),
        ForeignKeyConstraint(
            ("home_id", "recipient_id"),
            ("family_cards.home_id", "family_cards.id"),
            name="fk_purchases_home_recipient",
        ),
        ForeignKeyConstraint(
            ("home_id", "task_id"), ("tasks.home_id", "tasks.id"), name="fk_purchases_home_task"
        ),
        Index("ix_purchases_home_task", "home_id", "task_id"),
        ForeignKeyConstraint(
            ("home_id", "schedule_id"),
            ("payment_schedules.home_id", "payment_schedules.id"),
            name="fk_purchases_home_schedule",
        ),
        UniqueConstraint(
            "home_id", "schedule_id", "schedule_month", name="uq_purchases_schedule_occurrence"
        ),
        CheckConstraint(
            "(schedule_id IS NULL AND schedule_month IS NULL) OR "
            "(schedule_id IS NOT NULL AND schedule_month IS NOT NULL "
            "AND EXTRACT(DAY FROM schedule_month) = 1 AND due_on IS NOT NULL AND task_id IS NULL)",
            name="ck_purchases_schedule_fields",
        ),
        CheckConstraint("amount_kopecks >= 0", name="ck_purchases_amount_kopecks"),
        CheckConstraint("version > 0", name="ck_purchases_version_positive"),
        CheckConstraint(
            "(status = 'planned' AND purchased_on IS NULL) OR "
            "(status = 'purchased' AND purchased_on IS NOT NULL AND amount_kopecks IS NOT NULL)",
            name="ck_purchases_state_fields",
        ),
        Index("ix_purchases_home_date_id", "home_id", "purchased_on", "id"),
        Index("ix_purchases_home_category", "home_id", "category_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_purchases_home_id")
    )
    name: Mapped[str] = mapped_column(Text)
    status: Mapped[PurchaseStatus] = mapped_column(
        Enum(
            PurchaseStatus,
            values_callable=lambda statuses: [status.value for status in statuses],
            native_enum=False,
            create_constraint=True,
            name="ck_purchases_status",
        )
    )
    amount_kopecks: Mapped[int | None] = mapped_column(BigInteger)
    purchased_on: Mapped[date | None] = mapped_column(Date)
    due_on: Mapped[date | None] = mapped_column(Date)
    category_id: Mapped[int] = mapped_column(BigInteger)
    recipient_id: Mapped[int | None] = mapped_column(BigInteger)
    task_id: Mapped[int | None] = mapped_column(BigInteger)
    schedule_id: Mapped[int | None] = mapped_column(BigInteger)
    schedule_month: Mapped[date | None] = mapped_column(Date)
    comment: Mapped[str | None] = mapped_column(Text)
    version: Mapped[int] = mapped_column(BigInteger, server_default=text("1"))


class PurchaseSubmission(Base):
    __tablename__ = "purchase_submissions"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_purchase_submissions"),
        ForeignKeyConstraint(
            ("home_id", "account_id"),
            ("accounts.home_id", "accounts.id"),
            name="fk_purchase_submissions_home_account",
        ),
        ForeignKeyConstraint(
            ("home_id", "purchase_id"),
            ("purchases.home_id", "purchases.id"),
            name="fk_purchase_submissions_home_purchase",
            ondelete="CASCADE",
        ),
        CheckConstraint(
            "(purchase_id IS NOT NULL OR mutation_target_id IS NOT NULL) = "
            "(fingerprint IS NOT NULL) AND (purchase_id IS NULL OR mutation_target_id IS NULL)",
            name="ck_purchase_submissions_result",
        ),
        Index("ix_purchase_submissions_expires_at", "expires_at"),
        Index("ix_purchase_submissions_home_purchase", "home_id", "purchase_id"),
    )

    id: Mapped[UUID] = mapped_column(Uuid, primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger)
    account_id: Mapped[int] = mapped_column(BigInteger)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True))
    purchase_id: Mapped[int | None] = mapped_column(BigInteger)
    # An accepted edit or deletion stays verifiable after the purchase has been deleted.
    mutation_target_id: Mapped[int | None] = mapped_column(BigInteger)
    fingerprint: Mapped[bytes | None] = mapped_column(LargeBinary)
    task_already_completed: Mapped[bool] = mapped_column(Boolean, server_default=false())


class PurchaseSyncState(Base):
    __tablename__ = "purchase_sync_state"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", name="pk_purchase_sync_state"),
        CheckConstraint("revision >= 0", name="ck_purchase_sync_state_revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_purchase_sync_state_home_id")
    )
    generation: Mapped[UUID] = mapped_column(Uuid, server_default=text("gen_random_uuid()"))
    revision: Mapped[int] = mapped_column(BigInteger, server_default=text("0"))


class PurchaseSyncChange(Base):
    __tablename__ = "purchase_sync_changes"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "month", "purchase_id", name="pk_purchase_sync_changes"),
        CheckConstraint("revision > 0", name="ck_purchase_sync_changes_revision"),
        CheckConstraint("extract(day from month) = 1", name="ck_purchase_sync_changes_month"),
        Index("ix_purchase_sync_changes_home_month_revision", "home_id", "month", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger,
        ForeignKey("purchase_sync_state.home_id", name="fk_purchase_sync_changes_home_id"),
    )
    month: Mapped[date] = mapped_column(Date)
    # A removal must remain available after the purchase itself has been deleted.
    purchase_id: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)


class PurchasePlanSyncChange(Base):
    __tablename__ = "purchase_plan_sync_changes"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "purchase_id", name="pk_purchase_plan_sync_changes"),
        CheckConstraint("revision > 0", name="ck_purchase_plan_sync_changes_revision"),
        Index("ix_purchase_plan_sync_changes_home_revision", "home_id", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger,
        ForeignKey("purchase_sync_state.home_id", name="fk_purchase_plan_sync_changes_home_id"),
    )
    purchase_id: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)
