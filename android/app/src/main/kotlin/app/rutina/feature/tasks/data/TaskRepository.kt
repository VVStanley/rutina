package app.rutina.feature.tasks.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import app.rutina.app.RutinaDatabase
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.SessionAccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

private val ARCHIVE_TTL = Duration.ofDays(7)

internal data class TaskList(
    val generation: UUID,
    val homeZone: ZoneId,
    val pending: List<TaskRecord>,
    val completed: List<TaskRecord>,
    val completedCovered: Boolean,
    val updatedAt: Instant,
)

internal data class CalendarTasks(
    val tasks: List<TaskRecord>,
    val generation: UUID,
    val homeZone: ZoneId,
    val complete: Boolean,
    val updatedAt: Instant,
)

internal data class RelatedTaskTarget(
    val id: Long,
    val generation: UUID,
    val calendarFallback: TaskRecord? = null,
)

internal data class RelatedTaskDetail(
    val record: TaskRecord?,
    val online: Boolean,
    val removed: Boolean = false,
)

private data class TaskAccess(
    val binding: LocalSession,
    val account: Long,
    val home: Long,
    val token: String,
    val epoch: PurchaseAccessEpoch,
    val session: SessionAccess,
)

internal class TaskRepository(
    private val api: TaskApi,
    private val auth: AuthRepository,
    private val database: RutinaDatabase,
    private val logCacheError: () -> Unit,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val cache = database.tasks()
    private val calendar = database.calendarTasks()
    private val exchange = Mutex()
    val replacementGeneration = auth.homeGeneration
    val sessionAccess = auth.sessionAccess
    val homeAccess = auth.purchaseHomeAccess

    fun isCurrentGeneration(generation: UUID): Boolean = replacementGeneration.value?.let { it == generation } ?: true

    private val pendingOrder =
        compareBy<TaskRecord>({ it.fields.plannedOn == null }, { it.fields.plannedOn })
            .thenByDescending { it.fields.priority }
            .thenBy { it.fields.plannedAt }
            .thenBy { it.id }

    suspend fun read(
        month: YearMonth?,
        viewingCompleted: Boolean,
    ): TaskList? =
        withCache(null) {
            val access = access() ?: return@withCache null
            if (!access.binding.taskOfflineAllowed) return@withCache null
            val now = clock.millis()
            val result =
                database.withTransaction {
                    val positions = cache.positions(access.account, access.home)
                    val pending = positions.firstOrNull { it.scope == PENDING_TASKS } ?: return@withTransaction null
                    val generation = UUID.fromString(pending.generation)
                    if (!isCurrentGeneration(generation)) return@withTransaction null
                    val zone = ZoneId.of(pending.homeZone)
                    val recent = recentScopes(LocalDate.now(clock.withZone(zone)))
                    val completedScopes = month?.atDay(1)?.let { setOf(it.toString()) } ?: recent
                    val covered =
                        positions.filter {
                            it.scope in completedScopes && it.generation == pending.generation &&
                                (it.scope in recent || isRetained(it, now))
                        }
                    val complete = covered.size == completedScopes.size
                    val scopes = if (complete) completedScopes + PENDING_TASKS else setOf(PENDING_TASKS)
                    val tasks = cache.tasks(access.account, access.home, scopes).map(CachedTask::record)
                    if (viewingCompleted && complete) cache.markViewed(access.account, access.home, completedScopes, now)
                    TaskList(
                        generation,
                        zone,
                        tasks.filter { it.completedOn == null }.sortedWith(pendingOrder),
                        tasks.filter { it.completedOn != null }.sortedWith(
                            compareByDescending<TaskRecord> { it.completedOn }.thenByDescending { it.id },
                        ),
                        complete,
                        Instant.ofEpochMilli(if (viewingCompleted && complete) covered.minOf { it.updatedAt } else pending.updatedAt),
                    )
                }
            result?.takeIf { isCurrent(access) && isCurrentGeneration(it.generation) }
        }

    suspend fun readCalendar(month: YearMonth): CalendarTasks? =
        withCache(null) {
            val access = access() ?: return@withCache null
            if (!access.binding.taskOfflineAllowed) return@withCache null
            val scope = month.atDay(1).toString()
            val list =
                database.withTransaction {
                    val saved = calendar.months(access.account, access.home).find { it.position.scope == scope }
                    if (saved == null) {
                        return@withTransaction calendarFromTaskCache(access, month)
                    }
                    val position = saved.position
                    val generation = UUID.fromString(position.generation)
                    if (!isCurrentGeneration(generation)) return@withTransaction calendarFromTaskCache(access, month)
                    val zone = ZoneId.of(position.homeZone)
                    val now = clock.millis()
                    val retained = isRetained(position, now)
                    val firstRecentDay = YearMonth.now(clock.withZone(zone)).minusMonths(2).atDay(1)
                    val records = calendar.tasks(access.account, access.home, scope).map { it.task.record() }
                    val visible = if (retained) records else records.filter { it.completedOn == null || it.completedOn >= firstRecentDay }
                    val full = saved.complete && (retained || (month.atDay(1) >= firstRecentDay && visible.size == records.size))
                    if (full) calendar.save(saved.copy(position = position.copy(lastViewedAt = now)))
                    CalendarTasks(visible, generation, zone, full, Instant.ofEpochMilli(position.updatedAt))
                }
            list?.takeIf { isCurrent(access) && isCurrentGeneration(it.generation) }
        }

    private suspend fun calendarFromTaskCache(
        access: TaskAccess,
        month: YearMonth,
    ): CalendarTasks? {
        val positions = cache.positions(access.account, access.home)
        val pending = positions.firstOrNull { it.scope == PENDING_TASKS } ?: return null
        val generation = UUID.fromString(pending.generation)
        if (!isCurrentGeneration(generation)) return null
        val zone = ZoneId.of(pending.homeZone)
        val recent = recentScopes(LocalDate.now(clock.withZone(zone)))
        val now = clock.millis()
        val scopes =
            positions
                .filter {
                    it.generation == pending.generation && (it.scope == PENDING_TASKS || it.scope in recent || isRetained(it, now))
                }.map(TaskPosition::scope)
                .toSet()
        val records =
            cache
                .tasks(access.account, access.home, scopes)
                .map(CachedTask::record)
                .filter { it.fields.plannedOn?.let(YearMonth::from) == month }
        return CalendarTasks(records, generation, zone, complete = false, Instant.ofEpochMilli(pending.updatedAt))
    }

    suspend fun refreshCalendar(month: YearMonth): Boolean =
        exchange.withLock {
            withCache(false) {
                val access = access() ?: return@withCache false
                val scope = month.atDay(1).toString()
                val now = clock.millis()
                val months = calendar.months(access.account, access.home)
                val cursor =
                    months
                        .find {
                            it.position.scope == scope && it.complete && isRetained(it.position, now) &&
                                it.position.generation == access.binding.generation?.toString() && access.binding.taskOfflineAllowed
                        }
                val response = (api.calendar(access.token, month, cursor) as? TaskResult.Success)?.value ?: return@withCache false
                if (response.homeId != access.home || !isCurrent(access) ||
                    (
                        response.tasks == null &&
                            !matchesCalendarCursor(cursor, response)
                    )
                ) {
                    return@withCache false
                }
                if (!auth.confirmGeneration(access.binding, access.epoch, response.generation)) return@withCache false
                val generation = response.generation.toString()
                val firstRecent =
                    YearMonth
                        .now(clock.withZone(response.homeZone))
                        .minusMonths(2)
                        .atDay(1)
                        .toString()
                database.withTransaction {
                    for (saved in months) {
                        val position = saved.position
                        if (position.generation != generation) {
                            calendar.clear(access.account, access.home, position.scope)
                            calendar.removeMonth(access.account, access.home, position.scope)
                        } else if (position.scope != scope && !isRetained(position, now)) {
                            val expired = calendar.expireCompleted(access.account, access.home, position.scope, firstRecent)
                            if (expired > 0 || position.scope < firstRecent) calendar.save(saved.copy(complete = false))
                        }
                    }
                    response.tasks?.let { records ->
                        calendar.clear(access.account, access.home, scope)
                        calendar.save(records.map { CachedCalendarTask(it.cached(access.account, access.home, scope)) })
                    }
                    calendar.save(
                        CalendarTaskMonth(
                            TaskPosition(access.account, access.home, scope, generation, response.revision, response.homeZone.id, now, now),
                            complete = true,
                            digest = response.digest,
                        ),
                    )
                }
                isCurrent(access) &&
                    auth.setTaskOfflineAccess(access.binding.copy(generation = response.generation), access.epoch, true)
            }
        }

    private fun matchesCalendarCursor(
        cursor: CalendarTaskMonth?,
        response: CalendarTasksExchange,
    ): Boolean {
        val position = cursor?.position ?: return false
        if (position.generation != response.generation.toString() || response.revision < position.revision) return false
        return position.revision == response.revision || (cursor.digest != null && cursor.digest == response.digest)
    }

    suspend fun refresh(
        today: LocalDate,
        month: YearMonth?,
    ): TaskResult<Unit> =
        exchange.withLock {
            val access = access() ?: return@withLock TaskResult.Unavailable
            withCache<TaskResult<Unit>>(TaskResult.Unavailable) { sync(access, today, month) }
        }

    suspend fun refreshInBackground(): Boolean {
        if (!exchange.tryLock()) return false
        return try {
            val access = access() ?: return false
            val last =
                withCache(null) { cache.positions(access.account, access.home).firstOrNull { it.scope == PENDING_TASKS } }
                    ?: return false
            val today = LocalDate.now(clock.withZone(ZoneId.of(last.homeZone)))
            when (withCache<TaskResult<Unit>>(TaskResult.Unavailable) { sync(access, today, null) }) {
                TaskResult.Unknown, TaskResult.Unavailable -> true
                is TaskResult.Rejected, is TaskResult.Success, TaskResult.RepeatUnavailable -> false
            }
        } finally {
            exchange.unlock()
        }
    }

    suspend fun details(
        id: Long,
        generation: UUID,
    ): TaskResult<TaskRecord> {
        val access = access() ?: return TaskResult.Unavailable
        if (!isCurrentGeneration(generation)) return TaskResult.Unavailable
        val result = api.details(access.token, id, generation)
        return if (isCurrent(access) && isCurrentGeneration(generation)) result else TaskResult.Unavailable
    }

    suspend fun relatedDetails(
        target: RelatedTaskTarget,
        today: LocalDate,
        onCached: (TaskRecord) -> Unit,
        onResult: (RelatedTaskDetail) -> Unit,
    ) {
        val access = access()
        if (access == null || !isCurrentGeneration(target.generation)) {
            onResult(RelatedTaskDetail(null, online = false))
            return
        }
        val stored = cachedDetail(access, target.id, target.generation)
        val fallbackRecord = target.calendarFallback?.takeIf { access.binding.taskOfflineAllowed }
        val cached = listOfNotNull(stored, fallbackRecord).maxByOrNull(TaskRecord::version)
        if (cached != null) onCached(cached)
        val details = api.details(access.token, target.id, target.generation)
        val record = (details as? TaskResult.Success)?.value
        val archive = record?.completedOn?.let(YearMonth::from)
        var fallback = cached
        val outcome =
            if (cached == null && archive != null && isCurrent(access) && isCurrentGeneration(target.generation)) {
                when (
                    exchange.withLock {
                        if (!isCurrent(access) || !isCurrentGeneration(target.generation)) return@withLock TaskResult.Unavailable
                        withCache<TaskResult<Unit>>(TaskResult.Unavailable) { sync(access, today, archive) }
                    }
                ) {
                    is TaskResult.Success -> {
                        val latest = access()
                        val updated = latest?.let { cachedDetail(it, target.id, target.generation) }
                        if (updated != null) {
                            TaskResult.Success(updated)
                        } else if (isCurrent(access) && isCurrentGeneration(target.generation)) {
                            api.details(access.token, target.id, target.generation)
                        } else {
                            TaskResult.Unavailable
                        }
                    }

                    else -> {
                        fallback = record
                        TaskResult.Unavailable
                    }
                }
            } else {
                details
            }
        if (!isCurrent(access) || !isCurrentGeneration(target.generation)) {
            onResult(RelatedTaskDetail(null, online = false))
            return
        }
        onResult(
            when (outcome) {
                is TaskResult.Success -> {
                    RelatedTaskDetail(outcome.value, online = true)
                }

                is TaskResult.Rejected -> {
                    RelatedTaskDetail(
                        null,
                        online = false,
                        removed = outcome.code == ErrorCode.TASK_NOT_FOUND,
                    )
                }

                else -> {
                    RelatedTaskDetail(fallback, online = false)
                }
            },
        )
    }

    private suspend fun cachedDetail(
        access: TaskAccess,
        id: Long,
        generation: UUID,
    ): TaskRecord? =
        withCache(null) {
            if (!access.binding.taskOfflineAllowed) return@withCache null
            val record =
                database.withTransaction {
                    val task = cache.task(access.account, access.home, id) ?: return@withTransaction null
                    val position =
                        cache.positions(access.account, access.home).find { it.scope == task.scope }
                            ?: return@withTransaction null
                    val now = clock.millis()
                    val recent = recentScopes(LocalDate.now(clock.withZone(ZoneId.of(position.homeZone))))
                    if (position.generation != generation.toString() ||
                        (position.scope != PENDING_TASKS && position.scope !in recent && !isRetained(position, now))
                    ) {
                        return@withTransaction null
                    }
                    if (position.scope != PENDING_TASKS) cache.markViewed(access.account, access.home, setOf(position.scope), now)
                    task.record()
                }
            record.takeIf { isCurrent(access) && isCurrentGeneration(generation) }
        }

    suspend fun issue(): TaskResult<UUID> {
        val access = access() ?: return TaskResult.Unavailable
        val result = api.issueSubmission(access.token)
        return if (isCurrent(access)) result else TaskResult.Unavailable
    }

    suspend fun mutate(
        action: TaskAction,
        submission: UUID,
    ): TaskResult<TaskMutation> {
        val access = access() ?: return TaskResult.Unavailable
        if (!isCurrentGeneration(action.generation)) return TaskResult.Unavailable
        val result = api.mutate(access.token, action, submission)
        return if (isCurrent(access) && isCurrentGeneration(action.generation)) result else TaskResult.Unavailable
    }

    private suspend fun sync(
        access: TaskAccess,
        today: LocalDate,
        month: YearMonth?,
    ): TaskResult<Unit> {
        val positions = cache.positions(access.account, access.home)
        val generation = positions.firstOrNull { it.scope == PENDING_TASKS }?.generation?.let(UUID::fromString)
        val now = clock.millis()
        val recent = recentScopes(today)
        val retained = positions.filter { it.scope == PENDING_TASKS || it.scope in recent || isRetained(it, now) }
        val requestGeneration = generation?.takeIf { access.binding.taskOfflineAllowed && isCurrentGeneration(it) }
        // The cursors also identify retained archive months when the generation forces full snapshots.
        val requestCursors = retained.filter { it.generation == generation?.toString() }
        return when (val result = api.sync(access.token, requestGeneration, requestCursors, month)) {
            is TaskResult.Success -> {
                val response = result.value
                if (response.homeId != access.home || !isCurrent(access)) return TaskResult.Unavailable
                val expected =
                    recentScopes(response.today) + PENDING_TASKS +
                        requestCursors
                            .map(TaskPosition::scope)
                            .filter { it != PENDING_TASKS && it <= response.today.toString() } +
                        listOfNotNull(month?.atDay(1)?.takeIf { it <= response.today }?.toString())
                val cursorByScope = requestCursors.associateBy(TaskPosition::scope)
                if (response.portions.map(TaskPortion::scope).toSet() != expected ||
                    response.portions.any {
                        !it.snapshot && (
                            requestGeneration != response.generation ||
                                (cursorByScope[it.scope]?.revision ?: Long.MAX_VALUE) > response.revision
                        )
                    }
                ) {
                    return TaskResult.Unknown
                }
                if (!auth.confirmGeneration(access.binding, access.epoch, response.generation)) return TaskResult.Unavailable
                applyExchange(access, response, retained, positions, now, month)
                if (isCurrent(access) &&
                    auth.setTaskOfflineAccess(access.binding.copy(generation = response.generation), access.epoch, true)
                ) {
                    TaskResult.Success(Unit)
                } else {
                    TaskResult.Unavailable
                }
            }

            is TaskResult.Rejected -> {
                result
            }

            TaskResult.RepeatUnavailable -> {
                TaskResult.RepeatUnavailable
            }

            TaskResult.Unavailable -> {
                TaskResult.Unavailable
            }

            TaskResult.Unknown -> {
                TaskResult.Unknown
            }
        }
    }

    private suspend fun applyExchange(
        access: TaskAccess,
        response: TaskExchange,
        retained: List<TaskPosition>,
        old: List<TaskPosition>,
        now: Long,
        viewedMonth: YearMonth?,
    ) = database.withTransaction {
        reconcileCalendar(access, response, now)
        val retainedScopes = retained.associateBy(TaskPosition::scope)
        val kept = response.portions.map(TaskPortion::scope).toSet()
        val generation = response.generation.toString()
        val discard = old.filter { it.scope !in kept || it.generation != generation }.map(TaskPosition::scope).toSet()
        cache.deleteScopes(access.account, access.home, discard)
        cache.deletePositions(access.account, access.home, discard)
        val snapshots =
            response.portions
                .filter(TaskPortion::snapshot)
                .map(TaskPortion::scope)
                .toSet()
        cache.deleteScopes(access.account, access.home, snapshots)
        for (portion in response.portions) {
            if (portion.removedIds.isNotEmpty()) cache.deleteTasks(access.account, access.home, portion.scope, portion.removedIds)
        }
        cache.saveTasks(
            response.portions.flatMap { portion ->
                portion.tasks.map { it.cached(access.account, access.home, portion.scope) }
            },
        )
        cache.savePositions(
            response.portions.map {
                TaskPosition(
                    access.account,
                    access.home,
                    it.scope,
                    generation,
                    response.revision,
                    response.homeZone.id,
                    now,
                    if (it.scope == viewedMonth?.atDay(1)?.toString()) now else retainedScopes[it.scope]?.lastViewedAt,
                )
            },
        )
    }

    private suspend fun reconcileCalendar(
        access: TaskAccess,
        response: TaskExchange,
        now: Long,
    ) {
        val generation = response.generation.toString()
        val records = response.portions.flatMap(TaskPortion::tasks).associateBy(TaskRecord::id)
        val plannedByMonth = records.values.filter { it.fields.plannedOn != null }.groupBy { taskScope(it.fields.plannedOn) }
        val removedByScope =
            response.portions.filter { it.removedIds.isNotEmpty() }.associate { portion ->
                portion.scope to portion.removedIds.toSet()
            }
        val unresolvedRemoval = removedByScope.values.any { ids -> ids.any { it !in records } }
        val snapshots =
            response.portions
                .filter(TaskPortion::snapshot)
                .map(TaskPortion::scope)
                .toSet()
        val firstRecent = recentScopes(response.today).min()
        for (saved in calendar.months(access.account, access.home)) {
            val position = saved.position
            val scope = position.scope
            if (position.generation != generation) {
                calendar.clear(access.account, access.home, scope)
                calendar.removeMonth(access.account, access.home, scope)
                continue
            }
            val expired = !isRetained(position, now) && calendar.expireCompleted(access.account, access.home, scope, firstRecent) > 0
            val hasNewerCalendar = position.revision > response.revision || (position.revision == response.revision && saved.complete)
            if (hasNewerCalendar || (records.isEmpty() && removedByScope.isEmpty() && snapshots.isEmpty())) {
                if (expired) calendar.save(saved.copy(complete = false, digest = null))
                continue
            }
            val previous = calendar.tasks(access.account, access.home, scope).associateBy { it.task.id }
            val updates =
                plannedByMonth[scope]
                    .orEmpty()
                    .map { record ->
                        CachedCalendarTask(record.cached(access.account, access.home, scope))
                    }.filter {
                        val prior = previous[it.task.id]
                        prior != it && (prior == null || prior.task.version <= it.task.version)
                    }
            val removedHere =
                previous.values
                    .filter { cached ->
                        val task = cached.task
                        val updated = records[task.id]
                        if (updated != null) {
                            updated.version >= task.version && updated.fields.plannedOn?.let(::taskScope) != scope
                        } else {
                            val normalScope = taskScope(task.completedOn?.let(LocalDate::parse))
                            normalScope in snapshots || removedByScope[normalScope]?.contains(task.id) == true
                        }
                    }.map { it.task.id }
            if (updates.isNotEmpty() || removedHere.isNotEmpty() || expired || unresolvedRemoval) {
                removedHere.chunked(500).forEach { calendar.removeTasks(access.account, access.home, scope, it) }
                calendar.save(updates)
                calendar.save(saved.copy(position = position.copy(revision = response.revision), complete = false, digest = null))
            }
        }
    }

    private suspend fun access(): TaskAccess? {
        val homeAccess = auth.purchaseHomeAccess.value
        val session = auth.sessionAccess.value
        val binding = auth.purchaseSession() ?: return null
        if (homeAccess.blocked || session.rejection != null || binding.purchasesBlocked) return null
        return TaskAccess(
            binding,
            binding.accountId ?: return null,
            binding.homeId ?: return null,
            binding.token ?: return null,
            homeAccess.epoch,
            session,
        ).takeIf { isCurrent(it) }
    }

    private suspend fun isCurrent(access: TaskAccess): Boolean {
        val binding = auth.purchaseSession()
        return binding?.token == access.token && binding.accountId == access.account && binding.homeId == access.home &&
            auth.sessionAccess.value === access.session && auth.purchaseHomeAccess.value.epoch === access.epoch &&
            !auth.purchaseHomeAccess.value.blocked
    }

    private suspend inline fun <T> withCache(
        fallback: T,
        operation: () -> T,
    ): T =
        try {
            operation()
        } catch (_: SQLiteException) {
            logCacheError()
            fallback
        }
}

private fun recentScopes(today: LocalDate): Set<String> =
    (0L..2L)
        .map {
            YearMonth
                .from(today)
                .minusMonths(it)
                .atDay(1)
                .toString()
        }.toSet()

private fun isRetained(
    position: TaskPosition,
    now: Long,
): Boolean = position.lastViewedAt?.let { now - it <= ARCHIVE_TTL.toMillis() } == true
