from datetime import date, datetime
from uuid import UUID

from sqlalchemy import (
    BigInteger,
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
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_categories_home_id")
    )
    name: Mapped[str] = mapped_column(Text)


class FamilyCard(Base):
    __tablename__ = "family_cards"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_family_cards"),
        UniqueConstraint("home_id", "id", name="uq_family_cards_home_id_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_family_cards_home_id")
    )
    name: Mapped[str] = mapped_column(Text)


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
        CheckConstraint("amount_kopecks >= 0", name="ck_purchases_amount_kopecks"),
        CheckConstraint("version > 0", name="ck_purchases_version_positive"),
        Index("ix_purchases_home_date_id", "home_id", "purchased_on", "id"),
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
    amount_kopecks: Mapped[int] = mapped_column(BigInteger)
    purchased_on: Mapped[date] = mapped_column(Date)
    category_id: Mapped[int] = mapped_column(BigInteger)
    recipient_id: Mapped[int | None] = mapped_column(BigInteger)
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
