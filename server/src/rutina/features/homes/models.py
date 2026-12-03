from uuid import UUID

from sqlalchemy import (
    BigInteger,
    CheckConstraint,
    Enum,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    PrimaryKeyConstraint,
    Text,
    UniqueConstraint,
    Uuid,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base
from rutina.features.homes.types import FamilyCardKind


class FamilyCard(Base):
    __tablename__ = "family_cards"
    __table_args__ = (
        PrimaryKeyConstraint("id", name="pk_family_cards"),
        UniqueConstraint("home_id", "id", name="uq_family_cards_home_id_id"),
        UniqueConstraint("account_id", name="uq_family_cards_account_id"),
        ForeignKeyConstraint(
            ("home_id", "account_id"),
            ("accounts.home_id", "accounts.id"),
            name="fk_family_cards_home_account",
        ),
        CheckConstraint(
            "account_id IS NULL OR kind IS NOT DISTINCT FROM 'person'",
            name="ck_family_cards_account_person",
        ),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_family_cards_home_id")
    )
    name: Mapped[str] = mapped_column(Text)
    kind: Mapped[FamilyCardKind | None] = mapped_column(
        Enum(
            FamilyCardKind,
            native_enum=False,
            create_constraint=True,
            values_callable=lambda kinds: [kind.value for kind in kinds],
            name="ck_family_cards_kind",
        )
    )
    account_id: Mapped[int | None] = mapped_column(BigInteger)


class FamilyCardSubmission(Base):
    __tablename__ = "family_card_submissions"
    __table_args__ = (
        PrimaryKeyConstraint("home_id", "request_id", name="pk_family_card_submissions"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_family_card_submissions_home_id")
    )
    request_id: Mapped[UUID] = mapped_column(Uuid)
    # Keep the receipt when the card is deleted, so a delayed retry cannot recreate it.
    card_id: Mapped[int] = mapped_column(BigInteger)
