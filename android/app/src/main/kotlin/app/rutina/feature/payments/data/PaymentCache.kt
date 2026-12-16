package app.rutina.feature.payments.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "payment_plans", primaryKeys = ["account", "home", "period"])
internal data class CachedPaymentPlan(
    val account: Long,
    val home: Long,
    val period: String,
    val first: String,
    val last: String,
    val generation: String,
    val accessDigest: String,
    val digest: String?,
    val complete: Boolean,
    val document: String,
    val refreshedAt: Long,
)

@Dao
internal interface PaymentCache {
    @Query("SELECT * FROM payment_plans WHERE account = :account AND home = :home ORDER BY refreshedAt DESC")
    suspend fun plans(
        account: Long,
        home: Long,
    ): List<CachedPaymentPlan>

    @Query("SELECT * FROM payment_plans WHERE account = :account AND home = :home AND period = :period")
    suspend fun plan(
        account: Long,
        home: Long,
        period: String,
    ): CachedPaymentPlan?

    @Upsert
    suspend fun write(plan: CachedPaymentPlan)

    @Query("DELETE FROM payment_plans WHERE account = :account AND home = :home AND generation != :generation")
    suspend fun removeOtherGenerations(
        account: Long,
        home: Long,
        generation: String,
    )
}
