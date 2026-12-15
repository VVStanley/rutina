from datetime import date

from sqlalchemy import (
    BigInteger,
    CheckConstraint,
    Date,
    ForeignKey,
    ForeignKeyConstraint,
    Identity,
    Index,
    Text,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base


class Note(Base):
    __tablename__ = "notes"
    __table_args__ = (
        ForeignKeyConstraint(
            ("home_id", "author_id"),
            ("accounts.home_id", "accounts.id"),
            name="fk_notes_home_author",
        ),
        CheckConstraint("version > 0", name="ck_notes_version"),
        CheckConstraint("text ~ '[^[:space:]]'", name="ck_notes_text"),
        Index("ix_notes_home_revision", "home_id", "revision"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger)
    author_id: Mapped[int] = mapped_column(BigInteger)
    text: Mapped[str] = mapped_column(Text)
    dated_on: Mapped[date | None] = mapped_column(Date)
    version: Mapped[int] = mapped_column(BigInteger)
    revision: Mapped[int] = mapped_column(BigInteger)


class NoteDeletion(Base):
    __tablename__ = "note_deletions"
    __table_args__ = (Index("ix_note_deletions_home_revision", "home_id", "revision"),)

    home_id: Mapped[int] = mapped_column(
        BigInteger, ForeignKey("homes.id", name="fk_note_deletions_home"), primary_key=True
    )
    note_id: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger)
