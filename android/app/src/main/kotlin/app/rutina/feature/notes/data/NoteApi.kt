package app.rutina.feature.notes.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.DateTimeException
import java.time.LocalDate
import java.util.UUID

internal data class Note(
    val id: Long,
    val version: Long,
    val text: String,
    val date: LocalDate?,
    val author: String?,
)

internal data class NoteDraft(
    val text: String,
    val date: LocalDate?,
)

internal data class NoteAction(
    val generation: UUID,
    val note: Note?,
    val draft: NoteDraft?,
    val submission: UUID,
)

internal data class NoteExchange(
    val home: Long,
    val generation: UUID,
    val revision: Long,
    val snapshot: Boolean,
    val notes: List<Note>,
    val removed: List<Long>,
)

internal sealed interface NoteResult<out T> {
    data class Success<T>(
        val value: T,
    ) : NoteResult<T>

    data class Rejected(
        val code: ErrorCode,
    ) : NoteResult<Nothing>

    data object Unsupported : NoteResult<Nothing>

    data object Unavailable : NoteResult<Nothing>

    data object Unknown : NoteResult<Nothing>
}

internal class NoteApi(
    private val client: ApiClient,
    private val rejectSession: (String, ErrorCode) -> Unit,
    private val recheckSession: suspend (String) -> Unit,
) {
    suspend fun sync(
        token: String,
        cursor: NotePosition?,
    ): NoteResult<NoteExchange> =
        request(
            token,
            "/notes/sync",
            JSONObject().put("generation", cursor?.generation).put("after", cursor?.revision),
            parse = ::parseExchange,
        )

    suspend fun details(
        token: String,
        id: Long,
        generation: UUID,
    ): NoteResult<Note> = request(token, "/notes/$id?generation=$generation") { body -> parseNote(body)?.takeIf { it.id == id } }

    suspend fun issue(token: String): NoteResult<UUID> =
        request(token, "/purchases/submissions", JSONObject(), expected = 201) {
            (it.opt("submission_id") as? String)?.let(UUID::fromString)
        }

    suspend fun mutate(
        token: String,
        action: NoteAction,
    ): NoteResult<Long> {
        val id = action.note?.id
        val body =
            JSONObject()
                .put("generation", action.generation.toString())
                .put("submission_id", action.submission.toString())
                .put("version", action.note?.version)
        action.draft?.let { body.put("text", it.text).put("dated_on", it.date?.toString()) }
        val path =
            when {
                id == null -> "/notes"
                action.draft == null -> "/notes/$id/delete"
                else -> "/notes/$id/edit"
            }
        return request(token, path, body, if (id == null) 201 else 200) {
            it.readId("id")?.takeIf { result -> id == null || result == id }
        }
    }

    private suspend fun <T> request(
        token: String,
        path: String,
        body: JSONObject? = null,
        expected: Int = 200,
        parse: (JSONObject) -> T?,
    ): NoteResult<T> {
        var sent = false
        var checkSession = false
        val result =
            try {
                client.request<NoteResult<T>>(path) { connection ->
                    connection.setRequestProperty("Authorization", "Bearer $token")
                    connection.setRequestProperty("Accept", JSON_TYPE)
                    if (body != null) {
                        val bytes = body.toString().toByteArray()
                        connection.requestMethod = "POST"
                        connection.setRequestProperty("Content-Type", JSON_TYPE)
                        connection.doOutput = true
                        connection.setFixedLengthStreamingMode(bytes.size)
                        connection.connect()
                        sent = true
                        connection.outputStream.use { it.write(bytes) }
                    }
                    val status = connection.responseCode
                    val json =
                        connection.contentType
                            ?.substringBefore(';')
                            ?.trim()
                            .equals(JSON_TYPE, ignoreCase = true)
                    if (status == expected && json) {
                        readJson(connection.inputStream)?.let(parse)?.let { NoteResult.Success(it) } ?: NoteResult.Unknown
                    } else {
                        val error = if (json) readJson(connection.errorStream) else null
                        val wire = error?.opt("code")
                        val code = ErrorCode.entries.firstOrNull { it.wireName == wire && status == noteErrorStatus(it) }
                        checkSession = status == 401 && code == null
                        if (code != null) {
                            rejectSession(token, code)
                            NoteResult.Rejected(code)
                        } else if (status == 404 && error?.optString("detail") == "Not Found") {
                            NoteResult.Unsupported
                        } else if (status in 400..499 || !sent) {
                            NoteResult.Unavailable
                        } else {
                            NoteResult.Unknown
                        }
                    }
                }
            } catch (_: IOException) {
                if (sent) NoteResult.Unknown else NoteResult.Unavailable
            } catch (_: JSONException) {
                NoteResult.Unknown
            } catch (_: IllegalArgumentException) {
                NoteResult.Unknown
            } catch (_: DateTimeException) {
                NoteResult.Unknown
            }
        if (checkSession) recheckSession(token)
        return result
    }
}

private fun noteErrorStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_INVALID_SESSION -> 401
        ErrorCode.AUTH_INACTIVE_ACCOUNT, ErrorCode.AUTH_HOME_FORBIDDEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED -> 403
        ErrorCode.NOTE_NOT_FOUND -> 404
        ErrorCode.NOTE_VERSION_CONFLICT, ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> 409
        else -> null
    }

private fun parseNote(body: JSONObject): Note? {
    val date = body.opt("dated_on") as? String
    return Note(
        id = body.readId("id") ?: return null,
        version = body.readId("version") ?: return null,
        text = (body.opt("text") as? String)?.takeIf { it.isNotBlank() } ?: return null,
        date = date?.let(LocalDate::parse),
        author = body.opt("author_name") as? String,
    )
}

private fun parseExchange(body: JSONObject): NoteExchange? {
    val notes = body.optJSONArray("notes") ?: return null
    val removed = body.optJSONArray("removed_ids") ?: return null
    return NoteExchange(
        home = body.readId("home_id") ?: return null,
        generation = UUID.fromString(body.opt("generation") as? String ?: return null),
        revision = body.readInteger("revision")?.takeIf { it >= 0L } ?: return null,
        snapshot = body.opt("snapshot") as? Boolean ?: return null,
        notes = List(notes.length()) { parseNote(notes.optJSONObject(it) ?: return null) ?: return null },
        removed =
            List(removed.length()) { index ->
                when (val value = removed.opt(index)) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> return null
                }.takeIf { it > 0 } ?: return null
            },
    )
}
