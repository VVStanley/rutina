package app.rutina.feature.notes.data

import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.room.withTransaction
import app.rutina.app.RutinaDatabase
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.SessionAccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

internal data class NoteList(
    val entries: List<Note>,
    val generation: UUID,
    val refreshedAt: Instant,
)

internal class NoteRepository(
    private val api: NoteApi,
    private val auth: AuthRepository,
    private val database: RutinaDatabase,
) {
    private val cache = database.notes()
    private val exchange = Mutex()
    val homeGeneration get() = auth.homeGeneration.value

    private data class Access(
        val binding: LocalSession,
        val epoch: PurchaseAccessEpoch,
        val session: SessionAccess,
        val account: Long,
        val home: Long,
        val token: String,
    ) {
        val accessDigest: String
            get() =
                MessageDigest
                    .getInstance("SHA-256")
                    .digest(token.toByteArray())
                    .joinToString("") { "%02x".format(it) }
    }

    private suspend fun access(): Access? {
        val home = auth.purchaseHomeAccess.value
        val session = auth.sessionAccess.value
        val binding = auth.purchaseSession() ?: return null
        if (home.blocked || session.rejection != null) return null
        return Access(
            binding,
            home.epoch,
            session,
            binding.accountId ?: return null,
            binding.homeId ?: return null,
            binding.token ?: return null,
        ).takeIf(::current)
    }

    private fun current(access: Access): Boolean =
        auth.sessionAccess.value === access.session &&
            !auth.purchaseHomeAccess.value.blocked && auth.purchaseHomeAccess.value.epoch === access.epoch

    private suspend fun position(access: Access): NotePosition? =
        cache.position(access.account, access.home)?.takeIf {
            it.accessDigest == access.accessDigest && it.generation == auth.homeGeneration.value?.toString()
        }

    suspend fun read(): NoteList? =
        cached(null) {
            val access = access() ?: return@cached null
            val list =
                database.withTransaction {
                    val position = position(access) ?: return@withTransaction null
                    val entries =
                        cache.read(access.account, access.home).map {
                            Note(it.id, it.version, it.text, it.date?.let(LocalDate::parse), it.author)
                        }
                    NoteList(entries, UUID.fromString(position.generation), Instant.ofEpochMilli(position.refreshedAt))
                }
            list?.takeIf { current(access) && it.generation == auth.homeGeneration.value }
        }

    suspend fun refresh(): Boolean =
        exchange.withLock {
            cached(false) {
                val access = access() ?: return@cached false
                sync(access) is NoteResult.Success
            }
        }

    suspend fun retryBackgroundRefresh(): Boolean =
        exchange.withLock {
            cached(true) {
                val access = access() ?: return@cached false
                if (cache.position(access.account, access.home) == null) return@cached false
                when (sync(access)) {
                    NoteResult.Unavailable, NoteResult.Unknown -> true
                    else -> false
                }
            }
        }

    private suspend fun sync(access: Access): NoteResult<Unit> {
        val cursor = position(access)
        val result =
            when (val remote = api.sync(access.token, cursor)) {
                is NoteResult.Success -> remote.value
                is NoteResult.Rejected -> return remote
                NoteResult.Unsupported -> return NoteResult.Unsupported
                NoteResult.Unavailable -> return NoteResult.Unavailable
                NoteResult.Unknown -> return NoteResult.Unknown
            }
        if (!current(access) || result.home != access.home ||
            (!result.snapshot && (cursor?.generation != result.generation.toString() || cursor.revision > result.revision))
        ) {
            return NoteResult.Unavailable
        }
        if (!auth.confirmGeneration(access.binding, access.epoch, result.generation)) return NoteResult.Unavailable
        database.withTransaction {
            if (result.snapshot) cache.clear(access.account, access.home)
            result.removed.chunked(500).forEach { cache.remove(access.account, access.home, it) }
            cache.write(
                result.notes.map {
                    CachedNote(access.account, access.home, it.id, it.version, it.text, it.date?.toString(), it.author)
                },
            )
            cache.record(
                NotePosition(
                    access.account,
                    access.home,
                    access.accessDigest,
                    result.generation.toString(),
                    result.revision,
                    Instant.now().toEpochMilli(),
                ),
            )
        }
        return if (current(access) && auth.homeGeneration.value == result.generation) {
            NoteResult.Success(Unit)
        } else {
            NoteResult.Unavailable
        }
    }

    suspend fun issue(generation: UUID): NoteResult<UUID> = withGeneration(generation) { api.issue(it) }

    suspend fun details(
        note: Note,
        generation: UUID,
    ): NoteResult<Note> = withGeneration(generation) { api.details(it, note.id, generation) }

    suspend fun mutate(action: NoteAction): NoteResult<Long> = withGeneration(action.generation) { api.mutate(it, action) }

    private suspend fun <T> withGeneration(
        generation: UUID,
        action: suspend (String) -> NoteResult<T>,
    ): NoteResult<T> {
        val access = access() ?: return NoteResult.Unavailable
        if (auth.homeGeneration.value != generation) return NoteResult.Unavailable
        val result = action(access.token)
        return if (current(access) && auth.homeGeneration.value == generation) result else NoteResult.Unavailable
    }

    private suspend fun <T> cached(
        fallback: T,
        action: suspend () -> T,
    ): T =
        try {
            action()
        } catch (_: SQLiteException) {
            Log.e("RutinaNotes", "Note cache unavailable")
            fallback
        }
}
