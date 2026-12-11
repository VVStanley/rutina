from dataclasses import dataclass
from datetime import date, datetime, time
from enum import StrEnum
from uuid import UUID

PENDING_SCOPE = "pending"


class TaskPriority(StrEnum):
    MINIMAL = "minimal"
    MEDIUM = "medium"
    HIGH = "high"


@dataclass(frozen=True, slots=True)
class TaskDraft:
    name: str
    comment: str | None
    planned_on: date | None
    planned_at: time | None
    recipient_id: int | None
    priority: TaskPriority


@dataclass(frozen=True, slots=True)
class TaskItem:
    id: int
    version: int
    author_id: int
    name: str
    comment: str | None
    planned_on: date | None
    planned_at: time | None
    recipient_id: int | None
    recipient_name: str | None
    priority: TaskPriority
    completed_on: date | None
    marked_by: int | None
    marked_at: datetime | None


@dataclass(frozen=True, slots=True)
class TaskCommand:
    submission_id: UUID
    generation: UUID
    id: int | None = None
    version: int | None = None


@dataclass(frozen=True, slots=True)
class TaskMark:
    completed: bool
    date: date | None


@dataclass(frozen=True, slots=True)
class TaskCursor:
    scope: str
    revision: int


@dataclass(frozen=True, slots=True)
class TaskSyncRequest:
    generation: UUID | None
    cursors: list[TaskCursor]
    archive_month: date | None


@dataclass(frozen=True, slots=True)
class TaskPortion:
    scope: str
    snapshot: bool
    tasks: list[TaskItem]
    removed_ids: list[int]


@dataclass(frozen=True, slots=True)
class TaskSync:
    home_id: int
    generation: UUID
    revision: int
    today: date
    home_time_zone: str
    portions: list[TaskPortion]
