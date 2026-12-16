from datetime import date

from sqlalchemy import (
    BigInteger,
    CheckConstraint,
    Date,
    Enum,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    Index,
    Text,
    UniqueConstraint,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base
from rutina.features.payments.types import PaymentCadence


class PaymentSchedule(Base):
    __tablename__ = "payment_schedules"
    __table_args__ = (
        UniqueConstraint("home_id", "id", name="uq_payment_schedules_home_id_id"),
        ForeignKeyConstraint(
            ("home_id", "category_id"),
            ("categories.home_id", "categories.id"),
            name="fk_payment_schedules_category",
        ),
        ForeignKeyConstraint(
            ("home_id", "recipient_id"),
            ("family_cards.home_id", "family_cards.id"),
            name="fk_payment_schedules_recipient",
        ),
        CheckConstraint("ends_on >= first_on", name="ck_payment_schedules_end"),
        CheckConstraint("amount_kopecks >= 0", name="ck_payment_schedules_amount"),
        Index("ix_payment_schedules_category", "home_id", "category_id"),
        Index("ix_payment_schedules_recipient", "home_id", "recipient_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger, ForeignKey("homes.id"))
    name: Mapped[str] = mapped_column(Text)
    cadence: Mapped[PaymentCadence] = mapped_column(
        Enum(
            PaymentCadence,
            values_callable=lambda values: [value.value for value in values],
            native_enum=False,
            create_constraint=True,
            name="ck_payment_schedules_cadence",
        )
    )
    first_on: Mapped[date] = mapped_column(Date)
    ends_on: Mapped[date | None] = mapped_column(Date)
    amount_kopecks: Mapped[int | None] = mapped_column(BigInteger)
    category_id: Mapped[int] = mapped_column(BigInteger)
    recipient_id: Mapped[int | None] = mapped_column(BigInteger)
