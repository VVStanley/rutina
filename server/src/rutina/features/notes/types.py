from dataclasses import dataclass
from datetime import date
from uuid import UUID


@dataclass(frozen=True, slots=True)
class NoteDraft:
    text: str
    dated_on: date | None


@dataclass(frozen=True, slots=True)
class NoteCommand:
    submission_id: UUID
    generation: UUID
    note_id: int | None = None
    version: int | None = None


@dataclass(frozen=True, slots=True)
class NoteItem:
    id: int
    version: int
    text: str
    dated_on: date | None
    author_id: int
    author_name: str | None


@dataclass(frozen=True, slots=True)
class NoteExchange:
    home_id: int
    generation: UUID
    revision: int
    snapshot: bool
    notes: list[NoteItem]
    removed_ids: list[int]
