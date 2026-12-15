from datetime import date, datetime, time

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
    Text,
    Time,
    UniqueConstraint,
    false,
)
from sqlalchemy.orm import Mapped, mapped_column

from rutina.features.auth.models import Base
from rutina.features.tasks.types import TaskPriority, TaskRepeat


class Task(Base):
    __tablename__ = "tasks"
    __table_args__ = (
        ForeignKeyConstraint(
            ("home_id", "author_id"),
            ("accounts.home_id", "accounts.id"),
            name="fk_tasks_home_author",
        ),
        ForeignKeyConstraint(
            ("home_id", "marked_by"),
            ("accounts.home_id", "accounts.id"),
            name="fk_tasks_home_marker",
        ),
        ForeignKeyConstraint(
            ("home_id", "recipient_id"),
            ("family_cards.home_id", "family_cards.id"),
            name="fk_tasks_home_recipient",
        ),
        CheckConstraint("version > 0", name="ck_tasks_version_positive"),
        CheckConstraint(
            "planned_at IS NULL OR planned_on IS NOT NULL", name="ck_tasks_planned_time"
        ),
        CheckConstraint(
            "(marked_by IS NULL) = (marked_at IS NULL) AND "
            "(completed_on IS NULL OR marked_at IS NOT NULL)",
            name="ck_tasks_mark",
        ),
        UniqueConstraint("home_id", "id", name="uq_tasks_home_id"),
        UniqueConstraint("home_id", "previous_task_id", name="uq_tasks_home_previous"),
        ForeignKeyConstraint(
            ("home_id", "previous_task_id"),
            ("tasks.home_id", "tasks.id"),
            name="fk_tasks_home_previous",
        ),
        CheckConstraint("repeat IS NULL OR planned_on IS NOT NULL", name="ck_tasks_repeat_date"),
        CheckConstraint("previous_task_id <> id", name="ck_tasks_previous_distinct"),
        Index("ix_tasks_home_completed", "home_id", "completed_on"),
        Index("ix_tasks_home_planned", "home_id", "planned_on"),
        Index("ix_tasks_home_recipient", "home_id", "recipient_id"),
    )

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    home_id: Mapped[int] = mapped_column(BigInteger)
    author_id: Mapped[int] = mapped_column(BigInteger)
    version: Mapped[int] = mapped_column(BigInteger)
    name: Mapped[str] = mapped_column(Text)
    comment: Mapped[str | None] = mapped_column(Text)
    planned_on: Mapped[date | None] = mapped_column(Date)
    planned_at: Mapped[time | None] = mapped_column(Time)
    recipient_id: Mapped[int | None] = mapped_column(BigInteger)
    priority: Mapped[TaskPriority] = mapped_column(
        Enum(
            TaskPriority,
            values_callable=lambda values: [value.value for value in values],
            native_enum=False,
            create_constraint=True,
            name="ck_tasks_priority",
        )
    )
    completed_on: Mapped[date | None] = mapped_column(Date)
    marked_by: Mapped[int | None] = mapped_column(BigInteger)
    marked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True))
    repeat: Mapped[TaskRepeat | None] = mapped_column(
        Enum(
            TaskRepeat,
            values_callable=lambda values: [value.value for value in values],
            native_enum=False,
            create_constraint=True,
            name="ck_tasks_repeat",
        )
    )
    previous_task_id: Mapped[int | None] = mapped_column(BigInteger)
    repeat_protected: Mapped[bool] = mapped_column(Boolean, server_default=false())
    completed_from_version: Mapped[int | None] = mapped_column(BigInteger)


class TaskSyncChange(Base):
    __tablename__ = "task_sync_changes"
    __table_args__ = (
        CheckConstraint("revision > 0", name="ck_task_sync_changes_revision"),
        Index("ix_task_sync_changes_scope_revision", "home_id", "scope", "revision"),
    )

    home_id: Mapped[int] = mapped_column(
        BigInteger,
        ForeignKey("purchase_sync_state.home_id", name="fk_task_sync_changes_home"),
        primary_key=True,
    )
    scope: Mapped[str] = mapped_column(Text, primary_key=True)
    task_id: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger)
    removed: Mapped[bool] = mapped_column(Boolean)
