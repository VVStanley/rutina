from uuid import UUID

from fastapi import APIRouter, Response
from pydantic import BaseModel

from rutina.features.notes.service import NoteService
from rutina.features.notes.types import NoteCommand, NoteDraft, NoteExchange, NoteItem
from rutina.features.purchases.router import Credentials, PurchaseId, token_from
from rutina.features.purchases.schemas import CalendarDate, PositiveId, PurchaseName, SyncRevision


class SyncInput(BaseModel):
    generation: UUID | None = None
    after: SyncRevision | None = None


class MutationInput(BaseModel):
    submission_id: UUID
    generation: UUID


class SaveInput(MutationInput):
    text: PurchaseName
    dated_on: CalendarDate | None = None

    def draft(self) -> NoteDraft:
        return NoteDraft(self.text, self.dated_on)


class EditInput(SaveInput):
    version: PositiveId


class DeleteInput(MutationInput):
    version: PositiveId


class MutationResult(BaseModel):
    id: int


def build_note_router(service: NoteService) -> APIRouter:
    router = APIRouter(prefix="/notes", tags=["notes"])

    @router.post("/sync")
    async def sync(body: SyncInput, credentials: Credentials, response: Response) -> NoteExchange:
        return await service.sync(token_from(credentials, response), body.generation, body.after)

    @router.get("/{note_id}")
    async def details(
        note_id: PurchaseId, generation: UUID, credentials: Credentials, response: Response
    ) -> NoteItem:
        return await service.details(token_from(credentials, response), note_id, generation)

    @router.post("", status_code=201)
    async def create(
        body: SaveInput, credentials: Credentials, response: Response
    ) -> MutationResult:
        return MutationResult(
            id=await service.mutate(
                token_from(credentials, response),
                NoteCommand(body.submission_id, body.generation),
                body.draft(),
            )
        )

    @router.post("/{note_id}/edit")
    async def edit(
        note_id: PurchaseId, body: EditInput, credentials: Credentials, response: Response
    ) -> MutationResult:
        return MutationResult(
            id=await service.mutate(
                token_from(credentials, response),
                NoteCommand(body.submission_id, body.generation, note_id, body.version),
                body.draft(),
            )
        )

    @router.post("/{note_id}/delete")
    async def delete(
        note_id: PurchaseId, body: DeleteInput, credentials: Credentials, response: Response
    ) -> MutationResult:
        return MutationResult(
            id=await service.mutate(
                token_from(credentials, response),
                NoteCommand(body.submission_id, body.generation, note_id, body.version),
                None,
            )
        )

    return router
