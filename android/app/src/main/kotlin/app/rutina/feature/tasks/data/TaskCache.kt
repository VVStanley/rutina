package app.rutina.feature.tasks.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert
import java.time.LocalDate
import java.time.LocalTime

@Entity(tableName = "cached_tasks", primaryKeys = ["account_id", "home_id", "id"])
internal data class CachedTask(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val id: Long,
    val scope: String,
    val version: Long,
    val name: String,
    val comment: String,
    @ColumnInfo(name = "planned_on") val plannedOn: String?,
    @ColumnInfo(name = "planned_at") val plannedAt: String?,
    @ColumnInfo(name = "recipient_id") val recipientId: Long?,
    @ColumnInfo(name = "recipient_name") val recipientName: String?,
    val priority: TaskPriority,
    @ColumnInfo(name = "completed_on") val completedOn: String?,
    @ColumnInfo(name = "repeat") val repeat: String? = null,
) {
    fun record(): TaskRecord =
        TaskRecord(
            id,
            version,
            TaskFields(
                name,
                comment,
                plannedOn?.let(LocalDate::parse),
                plannedAt?.let(LocalTime::parse),
                recipientId,
                priority,
                TaskRepeat.entries.firstOrNull { it.wireName == repeat },
            ),
            recipientName,
            completedOn?.let(LocalDate::parse),
        )
}

internal fun TaskRecord.cached(
    accountId: Long,
    homeId: Long,
    scope: String,
): CachedTask =
    CachedTask(
        accountId,
        homeId,
        id,
        scope,
        version,
        fields.name,
        fields.comment,
        fields.plannedOn?.toString(),
        fields.plannedAt?.toString(),
        fields.recipientId,
        recipientName,
        fields.priority,
        completedOn?.toString(),
        fields.repeat?.wireName,
    )

@Entity(tableName = "task_positions", primaryKeys = ["account_id", "home_id", "scope"])
internal data class TaskPosition(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val scope: String,
    val generation: String,
    val revision: Long,
    @ColumnInfo(name = "home_zone") val homeZone: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_viewed_at") val lastViewedAt: Long?,
)

@Dao
internal interface TaskCache {
    @Query("SELECT * FROM task_positions WHERE account_id = :account AND home_id = :home")
    suspend fun positions(
        account: Long,
        home: Long,
    ): List<TaskPosition>

    @Query("SELECT * FROM cached_tasks WHERE account_id = :account AND home_id = :home AND scope IN (:scopes)")
    suspend fun tasks(
        account: Long,
        home: Long,
        scopes: Set<String>,
    ): List<CachedTask>

    @Query("SELECT * FROM cached_tasks WHERE account_id = :account AND home_id = :home AND id = :id")
    suspend fun task(
        account: Long,
        home: Long,
        id: Long,
    ): CachedTask?

    @Upsert
    suspend fun savePositions(positions: List<TaskPosition>)

    @Upsert
    suspend fun saveTasks(tasks: List<CachedTask>)

    @Query("DELETE FROM cached_tasks WHERE account_id = :account AND home_id = :home AND scope IN (:scopes)")
    suspend fun deleteScopes(
        account: Long,
        home: Long,
        scopes: Set<String>,
    )

    @Query("DELETE FROM task_positions WHERE account_id = :account AND home_id = :home AND scope IN (:scopes)")
    suspend fun deletePositions(
        account: Long,
        home: Long,
        scopes: Set<String>,
    )

    @Query("DELETE FROM cached_tasks WHERE account_id = :account AND home_id = :home AND scope = :scope AND id IN (:ids)")
    suspend fun deleteTasks(
        account: Long,
        home: Long,
        scope: String,
        ids: List<Long>,
    )

    @Query("UPDATE task_positions SET last_viewed_at = :now WHERE account_id = :account AND home_id = :home AND scope IN (:scopes)")
    suspend fun markViewed(
        account: Long,
        home: Long,
        scopes: Set<String>,
        now: Long,
    )
}
