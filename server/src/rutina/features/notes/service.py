from collections.abc import Callable
from datetime import datetime
from hashlib import sha256
from json import dumps
from uuid import UUID

from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker

from rutina.db.queries.homes import get_home
from rutina.db.queries.notes import find_note, note_deletions, note_rows
from rutina.db.queries.purchases import lock_purchase_sync_state, lock_submission
from rutina.db.session import connect
from rutina.errors import AppError, ErrorCode
from rutina.features.auth.errors import HomeForbiddenError
from rutina.features.auth.service import require_session
from rutina.features.auth.types import AccountRole, SessionContext
from rutina.features.notes.models import Note, NoteDeletion
from rutina.features.notes.types import NoteCommand, NoteDraft, NoteExchange, NoteItem
from rutina.features.purchases.errors import HomeNotConfiguredError, ResultUnavailableError


class NoteNotFoundError(AppError):
    code = ErrorCode.NOTE_NOT_FOUND


class NoteConflictError(AppError):
    code = ErrorCode.NOTE_VERSION_CONFLICT


def note_item(note: Note, author_name: str | None) -> NoteItem:
    return NoteItem(note.id, note.version, note.text, note.dated_on, note.author_id, author_name)


class NoteService:
    def __init__(self, engine: AsyncEngine, clock: Callable[[], datetime]) -> None:
        self._sessions = async_sessionmaker(engine)
        self._clock = clock

    async def _access(
        self, session: AsyncSession, token: str | None, now: datetime
    ) -> SessionContext:
        account = await require_session(session, token, now, lock_access=True)
        home = await get_home(session, account.home_id, lock="share")
        if home.accounting_starts_on is None or home.time_zone is None:
            raise HomeNotConfiguredError
        return account

    async def sync(
        self, token: str | None, generation: UUID | None, after: int | None
    ) -> NoteExchange:
        async with connect(self._sessions) as session, session.begin():
            account = await self._access(session, token, self._clock())
            state = await lock_purchase_sync_state(session, account.home_id)
            if generation != state.generation or (after is not None and after > state.revision):
                after = None
            rows = await note_rows(session, account.home_id, after=after)
            removed = (
                await note_deletions(session, account.home_id, after) if after is not None else []
            )
            return NoteExchange(
                account.home_id,
                state.generation,
                state.revision,
                after is None,
                [note_item(note, author) for note, author in rows],
                removed,
            )

    async def details(self, token: str | None, note_id: int, generation: UUID) -> NoteItem:
        async with connect(self._sessions) as session, session.begin():
            account = await self._access(session, token, self._clock())
            state = await lock_purchase_sync_state(session, account.home_id)
            if generation != state.generation:
                raise NoteConflictError
            rows = await note_rows(session, account.home_id, note_id=note_id)
            if not rows:
                raise NoteNotFoundError
            note, author = rows[0]
            return note_item(note, author)

    async def mutate(self, token: str | None, command: NoteCommand, draft: NoteDraft | None) -> int:
        fields = (draft.text, draft.dated_on) if draft is not None else None
        fingerprint = sha256(
            dumps(
                ("note", command.note_id, command.version, command.generation, fields), default=str
            ).encode()
        ).digest()
        now = self._clock()
        async with connect(self._sessions) as session, session.begin():
            account = await self._access(session, token, now)
            if draft is None and account.role != AccountRole.ADMINISTRATOR:
                raise HomeForbiddenError
            submission = await lock_submission(
                session, command.submission_id, account.home_id, account.account_id
            )
            if (
                submission is None
                or submission.expires_at <= now
                or submission.purchase_id is not None
            ):
                raise ResultUnavailableError
            state = await lock_purchase_sync_state(session, account.home_id, write=True)
            if command.generation != state.generation:
                raise NoteConflictError
            if submission.fingerprint is not None:
                if submission.fingerprint != fingerprint or submission.mutation_target_id is None:
                    raise ResultUnavailableError
                return submission.mutation_target_id

            if command.note_id is not None:
                note = await find_note(session, account.home_id, command.note_id)
                if note is None:
                    raise NoteNotFoundError
                if note.version != command.version:
                    raise NoteConflictError
            else:
                note = Note(home_id=account.home_id, author_id=account.account_id, version=0)
                session.add(note)
            state.revision += 1
            if draft is None:
                session.add(
                    NoteDeletion(home_id=note.home_id, note_id=note.id, revision=state.revision)
                )
                await session.delete(note)
            else:
                note.text = draft.text
                note.dated_on = draft.dated_on
                note.version += 1
                note.revision = state.revision
            await session.flush()
            submission.mutation_target_id = note.id
            submission.fingerprint = fingerprint
            return note.id
