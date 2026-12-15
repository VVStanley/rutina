package app.rutina.feature.tasks.data

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "calendar_tasks", primaryKeys = ["account_id", "home_id", "scope", "id"])
internal data class CachedCalendarTask(
    @Embedded val task: CachedTask,
)

@Entity(tableName = "calendar_task_months", primaryKeys = ["account_id", "home_id", "scope"])
internal data class CalendarTaskMonth(
    @Embedded val position: TaskPosition,
    val complete: Boolean,
    val digest: String? = null,
)

@Dao
internal interface CalendarTaskCache {
    @Query("SELECT * FROM calendar_task_months WHERE account_id = :account AND home_id = :home")
    suspend fun months(
        account: Long,
        home: Long,
    ): List<CalendarTaskMonth>

    @Query("SELECT * FROM calendar_tasks WHERE account_id = :account AND home_id = :home AND scope = :scope")
    suspend fun tasks(
        account: Long,
        home: Long,
        scope: String,
    ): List<CachedCalendarTask>

    @Query("DELETE FROM calendar_tasks WHERE account_id = :account AND home_id = :home AND scope = :scope")
    suspend fun clear(
        account: Long,
        home: Long,
        scope: String,
    )

    @Query("DELETE FROM calendar_task_months WHERE account_id = :account AND home_id = :home AND scope = :scope")
    suspend fun removeMonth(
        account: Long,
        home: Long,
        scope: String,
    )

    @Query(
        "DELETE FROM calendar_tasks WHERE account_id = :account AND home_id = :home AND scope = :scope " +
            "AND completed_on < :firstRecentDay",
    )
    suspend fun expireCompleted(
        account: Long,
        home: Long,
        scope: String,
        firstRecentDay: String,
    ): Int

    @Query("DELETE FROM calendar_tasks WHERE account_id = :account AND home_id = :home AND scope = :scope AND id IN (:ids)")
    suspend fun removeTasks(
        account: Long,
        home: Long,
        scope: String,
        ids: List<Long>,
    )

    @Upsert
    suspend fun save(month: CalendarTaskMonth)

    @Upsert
    suspend fun save(tasks: List<CachedCalendarTask>)
}
