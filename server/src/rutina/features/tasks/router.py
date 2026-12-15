from datetime import date, time
from typing import Annotated, Self
from uuid import UUID

from fastapi import APIRouter, Response
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from rutina.features.purchases.router import Credentials, PurchaseId, token_from
from rutina.features.purchases.schemas import (
    CalendarDate,
    LinkDigest,
    MonthValue,
    PositiveId,
    PurchaseComment,
    PurchaseName,
    SyncRevision,
)
from rutina.features.tasks.service import TaskConflictError, TaskNextRepeatChangedError, TaskService
from rutina.features.tasks.types import (
    PENDING_SCOPE,
    TaskCommand,
    TaskCursor,
    TaskDraft,
    TaskItem,
    TaskMark,
    TaskMutation,
    TaskPortion,
    TaskPriority,
    TaskRepeat,
    TaskSyncRequest,
)


class CursorInput(BaseModel):
    scope: str
    revision: SyncRevision

    @field_validator("scope")
    @classmethod
    def validate_scope(cls, value: str) -> str:
        if value != PENDING_SCOPE:
            month = date.fromisoformat(value)
            if month.day != 1 or month.isoformat() != value:
                raise ValueError("Expected first day of a calendar month")
        return value


class SyncInput(BaseModel):
    generation: UUID | None = None
    cursors: Annotated[list[CursorInput], Field(max_length=2400)] = Field(default_factory=list)
    archive_month: CalendarDate | None = None

    @model_validator(mode="after")
    def validate_months(self) -> Self:
        if self.archive_month is not None and self.archive_month.day != 1:
            raise ValueError("Expected first day of a calendar month")
        if len({cursor.scope for cursor in self.cursors}) != len(self.cursors):
            raise ValueError("Duplicate cursor scope")
        return self

    def request(self) -> TaskSyncRequest:
        return TaskSyncRequest(
            self.generation,
            [TaskCursor(cursor.scope, cursor.revision) for cursor in self.cursors],
            self.archive_month,
        )


class TaskView(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    version: int
    name: str
    comment: str | None
    planned_on: date | None
    planned_at: time | None
    recipient_id: int | None
    recipient_name: str | None
    priority: TaskPriority
    completed_on: date | None
    repeat: TaskRepeat | None

    @classmethod
    def from_item(cls, item: TaskItem) -> Self:
        return cls.model_validate(item)


class PortionView(BaseModel):
    scope: str
    snapshot: bool
    tasks: list[TaskView]
    removed_ids: list[int]

    @classmethod
    def from_portion(cls, portion: TaskPortion) -> Self:
        return cls(
            scope=portion.scope,
            snapshot=portion.snapshot,
            tasks=[TaskView.from_item(task) for task in portion.tasks],
            removed_ids=portion.removed_ids,
        )


class SyncView(BaseModel):
    home_id: int
    generation: UUID
    revision: int
    today: date
    home_time_zone: str
    portions: list[PortionView]


class CalendarView(BaseModel):
    home_id: int
    generation: UUID
    revision: int
    home_time_zone: str
    tasks: list[TaskView] | None
    digest: str | None


class MutationInput(BaseModel):
    submission_id: UUID
    generation: UUID

    def command(self, task_id: int | None = None, version: int | None = None) -> TaskCommand:
        return TaskCommand(self.submission_id, self.generation, task_id, version)


class SaveInput(MutationInput):
    name: PurchaseName
    comment: PurchaseComment | None = None
    planned_on: CalendarDate | None = None
    planned_at: time | None = None
    recipient_id: PositiveId | None = None
    priority: TaskPriority = TaskPriority.MINIMAL
    repeat: TaskRepeat | None = None

    @model_validator(mode="after")
    def validate_time(self) -> Self:
        if self.planned_at is not None and (
            self.planned_on is None or self.planned_at.tzinfo is not None
        ):
            raise ValueError("Local planned time requires a date")
        return self

    def draft(self) -> TaskDraft:
        return TaskDraft(
            self.name,
            self.comment or None,
            self.planned_on,
            self.planned_at,
            self.recipient_id,
            self.priority,
            self.repeat,
            "repeat" in self.model_fields_set,
        )


class EditInput(SaveInput):
    version: PositiveId


class ExistingInput(MutationInput):
    version: PositiveId


class MarkInput(ExistingInput):
    completed: Annotated[bool, Field(strict=True)]
    date: CalendarDate | None = None
    supports_repeat_conflict: bool = False

    @model_validator(mode="after")
    def validate_mark(self) -> Self:
        if not self.completed and self.date is not None:
            raise ValueError("Removing a mark takes no completion date")
        return self


class TaskResult(BaseModel):
    model_config = ConfigDict(from_attributes=True)

    id: int
    already_completed: bool = Field(default=False, exclude_if=lambda value: not value)

    @classmethod
    def from_mutation(cls, result: TaskMutation) -> Self:
        return cls.model_validate(result)


def build_task_router(service: TaskService) -> APIRouter:
    router = APIRouter(prefix="/tasks", tags=["tasks"])

    @router.post("/sync")
    async def sync(body: SyncInput, credentials: Credentials, response: Response) -> SyncView:
        result = await service.sync(token_from(credentials, response), body.request())
        return SyncView(
            home_id=result.home_id,
            generation=result.generation,
            revision=result.revision,
            today=result.today,
            home_time_zone=result.home_time_zone,
            portions=[PortionView.from_portion(portion) for portion in result.portions],
        )

    @router.get("/calendar/{month}")
    async def calendar(
        month: MonthValue,
        credentials: Credentials,
        response: Response,
        generation: UUID | None = None,
        revision: Annotated[int | None, Field(ge=0)] = None,
        digest: LinkDigest | None = None,
    ) -> CalendarView:
        result = await service.calendar(
            token_from(credentials, response),
            date.fromisoformat(f"{month}-01"),
            generation,
            revision,
            digest,
        )
        return CalendarView(
            home_id=result.home_id,
            generation=result.generation,
            revision=result.revision,
            home_time_zone=result.home_time_zone,
            digest=result.digest,
            tasks=[TaskView.from_item(task) for task in result.tasks]
            if result.tasks is not None
            else None,
        )

    @router.get("/{task_id}")
    async def details(
        task_id: PurchaseId, generation: UUID, credentials: Credentials, response: Response
    ) -> TaskView:
        return TaskView.from_item(
            await service.details(token_from(credentials, response), task_id, generation)
        )

    @router.post("", status_code=201)
    @router.post("/recurring/create", status_code=201)
    async def create(body: SaveInput, credentials: Credentials, response: Response) -> TaskResult:
        return TaskResult.from_mutation(
            await service.mutate(token_from(credentials, response), body.command(), body.draft())
        )

    @router.post("/{task_id}/edit")
    @router.post("/{task_id}/recurring/edit")
    async def edit(
        task_id: PurchaseId, body: EditInput, credentials: Credentials, response: Response
    ) -> TaskResult:
        return TaskResult.from_mutation(
            await service.mutate(
                token_from(credentials, response),
                body.command(task_id, body.version),
                body.draft(),
            )
        )

    @router.post("/{task_id}/mark")
    @router.post("/{task_id}/recurring/mark")
    async def mark(
        task_id: PurchaseId, body: MarkInput, credentials: Credentials, response: Response
    ) -> TaskResult:
        try:
            result = await service.mutate(
                token_from(credentials, response),
                body.command(task_id, body.version),
                TaskMark(body.completed, body.date),
            )
        except TaskNextRepeatChangedError as error:
            if body.supports_repeat_conflict:
                raise
            raise TaskConflictError from error
        return TaskResult.from_mutation(result)

    @router.post("/{task_id}/delete")
    async def remove(
        task_id: PurchaseId, body: ExistingInput, credentials: Credentials, response: Response
    ) -> TaskResult:
        return TaskResult.from_mutation(
            await service.mutate(
                token_from(credentials, response),
                body.command(task_id, body.version),
                None,
            )
        )

    return router
