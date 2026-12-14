package app.rutina.feature.tasks.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import app.rutina.app.RutinaDatabase
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.SessionAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val exchange = Mutex()
    private val replacement = MutableStateFlow<UUID?>(null)
    val replacementGeneration = replacement.asStateFlow()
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
                    if (replacement.value?.toString()?.let { it != pending.generation } == true) return@withTransaction null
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
                        UUID.fromString(pending.generation),
                        zone,
                        tasks.filter { it.completedOn == null }.sortedWith(pendingOrder),
                        tasks.filter { it.completedOn != null }.sortedWith(
                            compareByDescending<TaskRecord> { it.completedOn }.thenByDescending { it.id },
                        ),
                        complete,
                        Instant.ofEpochMilli(if (viewingCompleted && complete) covered.minOf { it.updatedAt } else pending.updatedAt),
                    )
                }
            result.takeIf { isCurrent(access) }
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
            if (!access.binding.taskOfflineAllowed) return false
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
        val result = api.details(access.token, id, generation)
        return if (isCurrent(access)) result else TaskResult.Unavailable
    }

    suspend fun cachedDetail(
        id: Long,
        generation: UUID,
    ): TaskRecord? =
        withCache(null) {
            val access = access() ?: return@withCache null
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
            record.takeIf { isCurrent(access) && replacement.value?.let { it == generation } != false }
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
        val result = api.mutate(access.token, action, submission)
        return if (isCurrent(access)) result else TaskResult.Unavailable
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
        val requestCursors = retained.filter { it.generation == generation?.toString() }
        return when (val result = api.sync(access.token, generation, requestCursors, month)) {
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
                val replacing = generation != null && generation != response.generation
                if (replacing) {
                    replacement.value = response.generation
                    if (!auth.setTaskOfflineAccess(access.binding, access.epoch, false)) {
                        return TaskResult.Unavailable
                    }
                }
                if (response.portions.map(TaskPortion::scope).toSet() != expected ||
                    response.portions.any {
                        !it.snapshot && (
                            generation != response.generation ||
                                (cursorByScope[it.scope]?.revision ?: Long.MAX_VALUE) > response.revision
                        )
                    }
                ) {
                    return TaskResult.Unknown
                }
                applyExchange(access, response, retained, positions, now, month)
                if (isCurrent(access) && auth.setTaskOfflineAccess(access.binding, access.epoch, true)) {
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

    private suspend fun isCurrent(access: TaskAccess): Boolean =
        auth.sessionAccess.value === access.session && auth.purchaseHomeAccess.value.epoch === access.epoch &&
            !auth.purchaseHomeAccess.value.blocked && auth.storedToken() == access.token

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
