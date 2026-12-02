package app.rutina.app

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.rutina.feature.purchases.data.CachedPurchase
import app.rutina.feature.purchases.data.PurchaseCacheQueries
import app.rutina.feature.purchases.data.PurchaseCacheUpdate
import app.rutina.feature.purchases.data.PurchasePeriodRow
import app.rutina.feature.purchases.data.PurchaseSyncPositionRow

@Database(
    entities = [CachedPurchase::class, PurchaseCacheUpdate::class, PurchaseSyncPositionRow::class, PurchasePeriodRow::class],
    version = 2,
    exportSchema = true,
)
internal abstract class RutinaDatabase : RoomDatabase() {
    abstract fun purchases(): PurchaseCacheQueries

    companion object {
        fun open(
            context: Context,
            name: String = "rutina-purchases.db",
        ): RutinaDatabase = Room.databaseBuilder(context, RutinaDatabase::class.java, name).addMigrations(PURCHASE_SYNC_MIGRATION).build()
    }
}

private val PURCHASE_SYNC_MIGRATION =
    object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE purchase_sync_position (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "current_month TEXT NOT NULL, generation TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(account_id, home_id))",
            )
            db.execSQL(
                "CREATE TABLE purchase_sync_periods (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, month TEXT NOT NULL, " +
                    "refreshed_at_epoch_ms INTEGER NOT NULL, last_viewed_at_epoch_ms INTEGER, PRIMARY KEY(account_id, home_id, month))",
            )
        }
    }
