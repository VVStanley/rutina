package app.rutina.feature.purchases.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.withTransaction
import java.time.Instant
import java.time.LocalDate

internal data class PurchaseOwner(
    val accountId: Long,
    val homeId: Long,
)

internal data class PurchaseSnapshot(
    val purchases: List<Purchase>,
    val refreshedAt: Instant?,
)

internal interface PurchaseCache {
    suspend fun read(owner: PurchaseOwner): PurchaseSnapshot

    suspend fun replace(
        owner: PurchaseOwner,
        snapshot: PurchaseSnapshot,
    )

    suspend fun save(
        owner: PurchaseOwner,
        purchase: Purchase,
    )
}

@Entity(tableName = "cached_purchases", primaryKeys = ["account_id", "home_id", "purchase_id"])
internal data class CachedPurchase(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "purchase_id") val purchaseId: Long,
    val name: String,
    @ColumnInfo(name = "amount_kopecks") val amountKopecks: Long,
    @ColumnInfo(name = "purchased_on_epoch_day") val purchasedOnEpochDay: Long,
    @Embedded(prefix = "category_") val category: PurchaseOption,
    @Embedded(prefix = "recipient_") val recipient: PurchaseOption?,
    val comment: String?,
) {
    fun toPurchase(): Purchase =
        Purchase(purchaseId, name, amountKopecks, LocalDate.ofEpochDay(purchasedOnEpochDay), category, recipient, comment)
}

@Entity(tableName = "purchase_cache_updates", primaryKeys = ["account_id", "home_id"])
internal data class PurchaseCacheUpdate(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "refreshed_at_epoch_ms") val refreshedAtEpochMs: Long,
)

@Dao
internal interface PurchaseCacheQueries {
    @Query(
        "SELECT * FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId " +
            "ORDER BY purchased_on_epoch_day DESC, purchase_id DESC",
    )
    suspend fun list(
        accountId: Long,
        homeId: Long,
    ): List<CachedPurchase>

    @Query("SELECT refreshed_at_epoch_ms FROM purchase_cache_updates WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun refreshedAt(
        accountId: Long,
        homeId: Long,
    ): Long?

    @Query("DELETE FROM cached_purchases WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun clear(
        accountId: Long,
        homeId: Long,
    )

    @Upsert
    suspend fun upsert(purchases: List<CachedPurchase>)

    @Upsert
    suspend fun record(update: PurchaseCacheUpdate)
}

@Database(entities = [CachedPurchase::class, PurchaseCacheUpdate::class], version = 1, exportSchema = true)
internal abstract class PurchaseDatabase : RoomDatabase() {
    abstract fun purchases(): PurchaseCacheQueries

    companion object {
        fun open(
            context: Context,
            name: String = "rutina-purchases.db",
        ): PurchaseDatabase = Room.databaseBuilder(context, PurchaseDatabase::class.java, name).build()
    }
}

internal class RoomPurchaseCache(
    private val database: PurchaseDatabase,
) : PurchaseCache {
    private val queries = database.purchases()

    override suspend fun read(owner: PurchaseOwner): PurchaseSnapshot =
        database.withTransaction {
            val purchases = queries.list(owner.accountId, owner.homeId)
            val stamp = queries.refreshedAt(owner.accountId, owner.homeId)?.let(Instant::ofEpochMilli)
            PurchaseSnapshot(purchases.map(CachedPurchase::toPurchase), stamp)
        }

    override suspend fun replace(
        owner: PurchaseOwner,
        snapshot: PurchaseSnapshot,
    ) {
        val stamp = requireNotNull(snapshot.refreshedAt).toEpochMilli()
        database.withTransaction {
            queries.clear(owner.accountId, owner.homeId)
            queries.upsert(snapshot.purchases.map { it.cachedFor(owner) })
            queries.record(PurchaseCacheUpdate(owner.accountId, owner.homeId, stamp))
        }
    }

    override suspend fun save(
        owner: PurchaseOwner,
        purchase: Purchase,
    ) {
        queries.upsert(listOf(purchase.cachedFor(owner)))
    }
}

private fun Purchase.cachedFor(owner: PurchaseOwner): CachedPurchase =
    CachedPurchase(owner.accountId, owner.homeId, id, name, amountKopecks, purchasedOn.toEpochDay(), category, recipient, comment)
