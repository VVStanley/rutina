package app.rutina.feature.tasks.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

private val CALENDAR_DIGEST = Regex("[a-f0-9]{64}")

internal const val PENDING_TASKS = "pending"

internal data class TaskFields(
    val name: String,
    val comment: String = "",
    val plannedOn: LocalDate? = null,
    val plannedAt: LocalTime? = null,
    val recipientId: Long? = null,
    val priority: TaskPriority = TaskPriority.MINIMAL,
    val repeat: TaskRepeat? = null,
)

internal data class TaskRecord(
    val id: Long,
    val version: Long,
    val fields: TaskFields,
    val recipientName: String?,
    val completedOn: LocalDate?,
)

internal data class TaskMutation(
    val id: Long,
    val alreadyCompleted: Boolean,
)

internal data class TaskPortion(
    val scope: String,
    val snapshot: Boolean,
    val tasks: List<TaskRecord>,
    val removedIds: List<Long>,
)

internal data class CalendarTasksExchange(
    val homeId: Long,
    val generation: UUID,
    val revision: Long,
    val homeZone: ZoneId,
    val tasks: List<TaskRecord>?,
    val digest: String?,
)

internal data class TaskExchange(
    val homeId: Long,
    val generation: UUID,
    val revision: Long,
    val today: LocalDate,
    val homeZone: ZoneId,
    val portions: List<TaskPortion>,
)

internal sealed interface TaskResult<out T> {
    data class Success<T>(
        val value: T,
    ) : TaskResult<T>

    data class Rejected(
        val code: ErrorCode,
    ) : TaskResult<Nothing>

    data object RepeatUnavailable : TaskResult<Nothing>

    data object Unavailable : TaskResult<Nothing>

    data object Unknown : TaskResult<Nothing>
}

internal sealed interface TaskChange {
    data class Save(
        val fields: TaskFields,
    ) : TaskChange

    data class Mark(
        val completed: Boolean,
        val date: LocalDate?,
    ) : TaskChange

    data object Delete : TaskChange
}

internal data class TaskAction(
    val generation: UUID,
    val record: TaskRecord?,
    val change: TaskChange,
    val submission: UUID? = null,
)

internal class TaskApi(
    private val api: ApiClient,
    private val rejectSession: (String, ErrorCode) -> Unit,
    private val recheckSession: suspend (String) -> Unit,
) {
    suspend fun sync(
        token: String,
        generation: UUID?,
        cursors: List<TaskPosition>,
        archive: YearMonth?,
    ): TaskResult<TaskExchange> {
        val body =
            JSONObject()
                .put("generation", generation?.toString())
                .put("archive_month", archive?.atDay(1)?.toString())
                .put("cursors", JSONArray(cursors.map { JSONObject().put("scope", it.scope).put("revision", it.revision) }))
        return request(token, "/tasks/sync", body, parse = ::parseExchange)
    }

    suspend fun calendar(
        token: String,
        month: YearMonth,
        saved: CalendarTaskMonth?,
    ): TaskResult<CalendarTasksExchange> {
        val cursor =
            saved
                ?.let {
                    val position = it.position
                    val digest = it.digest?.let { value -> "&digest=$value" }.orEmpty()
                    "?generation=${position.generation}&revision=${position.revision}$digest"
                }.orEmpty()
        return request(token, "/tasks/calendar/$month$cursor") { body ->
            val rows = body.optJSONArray("tasks")
            if (!body.has("tasks") || (rows == null && !body.isNull("tasks"))) return@request null
            CalendarTasksExchange(
                body.readId("home_id") ?: return@request null,
                UUID.fromString(body.opt("generation") as? String ?: return@request null),
                body.readInteger("revision")?.takeIf { it >= 0 } ?: return@request null,
                ZoneId.of(body.opt("home_time_zone") as? String ?: return@request null),
                rows?.let {
                    List(it.length()) { index ->
                        val record = parseTask(it.optJSONObject(index) ?: return@request null) ?: return@request null
                        if (record.fields.plannedOn?.let(YearMonth::from) != month) return@request null
                        record
                    }
                },
                (body.opt("digest") as? String)?.takeIf { CALENDAR_DIGEST.matches(it) },
            )
        }
    }

    suspend fun details(
        token: String,
        id: Long,
        generation: UUID,
    ): TaskResult<TaskRecord> = request(token, "/tasks/$id?generation=$generation") { parseTask(it)?.takeIf { record -> record.id == id } }

    suspend fun issueSubmission(token: String): TaskResult<UUID> =
        request(token, "/purchases/submissions", JSONObject(), HttpURLConnection.HTTP_CREATED) {
            (it.opt("submission_id") as? String)?.let(UUID::fromString)
        }

    suspend fun mutate(
        token: String,
        action: TaskAction,
        submission: UUID,
    ): TaskResult<TaskMutation> {
        val id = action.record?.id
        val change = action.change
        val requiresRepeatSupport =
            when (change) {
                is TaskChange.Save -> change.fields.repeat != null || action.record?.fields?.repeat != null
                is TaskChange.Mark -> action.record?.fields?.repeat != null
                TaskChange.Delete -> false
            }
        val body =
            JSONObject()
                .put("submission_id", submission.toString())
                .put("generation", action.generation.toString())
                .put("version", action.record?.version)
        val path =
            when (change) {
                is TaskChange.Save -> {
                    val draft = change.fields
                    body
                        .put("name", draft.name)
                        .put("comment", draft.comment)
                        .put("planned_on", draft.plannedOn?.toString())
                        .put("planned_at", draft.plannedAt?.toString())
                        .put("recipient_id", draft.recipientId)
                        .put("priority", draft.priority.wireName)
                    if (requiresRepeatSupport) {
                        body.put("repeat", draft.repeat?.wireName ?: JSONObject.NULL)
                        if (id == null) "/tasks/recurring/create" else "/tasks/$id/recurring/edit"
                    } else {
                        if (id == null) "/tasks" else "/tasks/$id/edit"
                    }
                }

                is TaskChange.Mark -> {
                    body
                        .put("completed", change.completed)
                        .put("date", change.date?.toString())
                        .put("supports_repeat_conflict", true)
                    if (requiresRepeatSupport) "/tasks/$id/recurring/mark" else "/tasks/$id/mark"
                }

                TaskChange.Delete -> {
                    "/tasks/$id/delete"
                }
            }
        val status = if (id == null) HttpURLConnection.HTTP_CREATED else HttpURLConnection.HTTP_OK
        return request(token, path, body, status, requiresRepeatSupport) { result ->
            val actual = result.readId("id") ?: return@request null
            if (id != null && actual != id) return@request null
            TaskMutation(actual, result.optBoolean("already_completed"))
        }
    }

    private suspend fun <T> request(
        token: String,
        path: String,
        body: JSONObject? = null,
        expectedStatus: Int = HttpURLConnection.HTTP_OK,
        requiresRepeatSupport: Boolean = false,
        parse: (JSONObject) -> T?,
    ): TaskResult<T> {
        var bodyStarted = false
        var checkSession = false
        val result =
            try {
                api.request<TaskResult<T>>(path) { connection ->
                    connection.setRequestProperty("Accept", JSON_TYPE)
                    connection.setRequestProperty("Authorization", "Bearer $token")
                    if (body != null) {
                        val bytes = body.toString().toByteArray()
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", JSON_TYPE)
                        connection.setFixedLengthStreamingMode(bytes.size)
                        connection.connect()
                        bodyStarted = true
                        connection.outputStream.use { it.write(bytes) }
                    }
                    val status = connection.responseCode
                    val json =
                        connection.contentType
                            ?.substringBefore(';')
                            ?.trim()
                            .equals(JSON_TYPE, ignoreCase = true)
                    if (status == expectedStatus && json) {
                        val value = readJson(connection.inputStream)?.let(parse)
                        if (value == null) TaskResult.Unknown else TaskResult.Success(value)
                    } else {
                        val error = if (json) readJson(connection.errorStream) else null
                        val wire = error?.opt("code")
                        val code = ErrorCode.entries.firstOrNull { it.wireName == wire && taskErrorStatus(it) == status }
                        checkSession = status == HttpURLConnection.HTTP_UNAUTHORIZED && code == null
                        if (code != null) {
                            rejectSession(token, code)
                            TaskResult.Rejected(code)
                        } else if (requiresRepeatSupport && status == HttpURLConnection.HTTP_NOT_FOUND &&
                            error?.optString("detail") == "Not Found"
                        ) {
                            TaskResult.RepeatUnavailable
                        } else {
                            TaskResult.Unknown
                        }
                    }
                }
            } catch (_: IOException) {
                if (bodyStarted) TaskResult.Unknown else TaskResult.Unavailable
            } catch (_: DateTimeException) {
                TaskResult.Unknown
            } catch (_: IllegalArgumentException) {
                TaskResult.Unknown
            }
        if (checkSession) recheckSession(token)
        return result
    }
}

private fun taskErrorStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_INVALID_SESSION -> 401
        ErrorCode.AUTH_INACTIVE_ACCOUNT, ErrorCode.AUTH_HOME_FORBIDDEN, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED -> 403
        ErrorCode.TASK_NOT_FOUND -> 404
        ErrorCode.TASK_VERSION_CONFLICT, ErrorCode.TASK_RECIPIENT_UNAVAILABLE, ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> 409
        ErrorCode.TASK_NEXT_REPEAT_CHANGED -> 409
        ErrorCode.TASK_DATE_OUT_OF_RANGE, ErrorCode.INVALID_REQUEST -> 422
        ErrorCode.DATABASE_UNAVAILABLE -> 503
        else -> null
    }

private fun parseTask(json: JSONObject): TaskRecord? {
    val id = json.readId("id") ?: return null
    val version = json.readId("version") ?: return null
    val name = json.opt("name") as? String ?: return null
    val priority = TaskPriority.entries.firstOrNull { it.wireName == json.opt("priority") } ?: return null
    val plannedOn = (json.opt("planned_on") as? String)?.let(LocalDate::parse)
    val plannedAt = (json.opt("planned_at") as? String)?.let(LocalTime::parse)
    val completedOn = (json.opt("completed_on") as? String)?.let(LocalDate::parse)
    val repeat =
        if (json.isNull("repeat")) {
            null
        } else {
            TaskRepeat.entries.firstOrNull { it.wireName == json.opt("repeat") } ?: return null
        }
    if ((plannedAt != null || repeat != null) && plannedOn == null) return null
    return TaskRecord(
        id,
        version,
        TaskFields(name, json.opt("comment") as? String ?: "", plannedOn, plannedAt, json.readId("recipient_id"), priority, repeat),
        json.opt("recipient_name") as? String,
        completedOn,
    )
}

internal fun taskScope(date: LocalDate?): String = date?.withDayOfMonth(1)?.toString() ?: PENDING_TASKS

private fun parseExchange(json: JSONObject): TaskExchange? {
    val home = json.readId("home_id") ?: return null
    val revision = json.readInteger("revision")?.takeIf { it >= 0 } ?: return null
    val today = (json.opt("today") as? String)?.let(LocalDate::parse) ?: return null
    val homeZone = (json.opt("home_time_zone") as? String)?.let(ZoneId::of) ?: return null
    val generation = (json.opt("generation") as? String)?.let(UUID::fromString) ?: return null
    val portions = json.optJSONArray("portions") ?: return null
    val parsed = mutableListOf<TaskPortion>()
    for (index in 0 until portions.length()) {
        val portion = portions.optJSONObject(index) ?: return null
        val scope = portion.opt("scope") as? String ?: return null
        if (scope != PENDING_TASKS && taskScope(LocalDate.parse(scope)) != scope) return null
        val snapshot = portion.opt("snapshot") as? Boolean ?: return null
        val tasks = portion.optJSONArray("tasks") ?: return null
        val removed = portion.optJSONArray("removed_ids") ?: return null
        val records = (0 until tasks.length()).map { parseTask(tasks.optJSONObject(it) ?: return null) ?: return null }
        val ids =
            (0 until removed.length()).map {
                val id =
                    when (val value = removed.opt(it)) {
                        is Int -> value.toLong()
                        is Long -> value
                        else -> return null
                    }
                if (id <= 0) return null
                id
            }
        if (records.any { taskScope(it.completedOn) != scope || it.id in ids }) return null
        parsed += TaskPortion(scope, snapshot, records, ids)
    }
    if (parsed.map { it.scope }.toSet().size != parsed.size ||
        parsed.flatMap { it.tasks }.let { it.distinctBy(TaskRecord::id).size != it.size }
    ) {
        return null
    }
    return TaskExchange(home, generation, revision, today, homeZone, parsed)
}
