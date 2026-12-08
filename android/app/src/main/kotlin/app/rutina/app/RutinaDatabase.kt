package app.rutina.app

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.rutina.feature.finance.data.FinanceBalanceRow
import app.rutina.feature.finance.data.FinanceCache
import app.rutina.feature.finance.data.FinanceOperationRow
import app.rutina.feature.home.data.CachedFamilyCard
import app.rutina.feature.home.data.HomeCache
import app.rutina.feature.purchases.data.CachedCategory
import app.rutina.feature.purchases.data.CachedPurchase
import app.rutina.feature.purchases.data.CategoryCache
import app.rutina.feature.purchases.data.CategorySyncPosition
import app.rutina.feature.purchases.data.PurchaseCacheQueries
import app.rutina.feature.purchases.data.PurchaseCacheUpdate
import app.rutina.feature.purchases.data.PurchasePeriodRow
import app.rutina.feature.purchases.data.PurchaseSyncPositionRow

@Database(
    entities = [
        CachedPurchase::class, PurchaseCacheUpdate::class, PurchaseSyncPositionRow::class, PurchasePeriodRow::class,
        CachedFamilyCard::class, CachedCategory::class, CategorySyncPosition::class,
        FinanceBalanceRow::class, FinanceOperationRow::class,
    ],
    version = 6,
    exportSchema = true,
)
internal abstract class RutinaDatabase : RoomDatabase() {
    abstract fun purchases(): PurchaseCacheQueries

    abstract fun home(): HomeCache

    abstract fun categories(): CategoryCache

    abstract fun finances(): FinanceCache

    companion object {
        fun open(
            context: Context,
            name: String = "rutina-purchases.db",
        ): RutinaDatabase =
            Room
                .databaseBuilder(context, RutinaDatabase::class.java, name)
                .addMigrations(
                    PURCHASE_SYNC_MIGRATION,
                    FAMILY_CACHE_MIGRATION,
                    CATEGORY_CACHE_MIGRATION,
                    PLANNED_PURCHASE_CACHE_MIGRATION,
                    FINANCE_CACHE_MIGRATION,
                ).build()
    }
}

private val FINANCE_CACHE_MIGRATION =
    object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE finance_balance (accountId INTEGER NOT NULL, homeId INTEGER NOT NULL, generation TEXT NOT NULL, " +
                    "opening INTEGER NOT NULL, openingVersion INTEGER NOT NULL, current TEXT NOT NULL, startsOn INTEGER NOT NULL, " +
                    "today INTEGER NOT NULL, canManage INTEGER NOT NULL, PRIMARY KEY(accountId, homeId))",
            )
            db.execSQL(
                "CREATE TABLE finance_operations (accountId INTEGER NOT NULL, homeId INTEGER NOT NULL, income INTEGER NOT NULL, " +
                    "id INTEGER NOT NULL, month TEXT NOT NULL, epochDay INTEGER NOT NULL, amount INTEGER NOT NULL, title TEXT, " +
                    "categoryId INTEGER, version INTEGER, comment TEXT, PRIMARY KEY(accountId, homeId, income, id))",
            )
        }
    }

private val PLANNED_PURCHASE_CACHE_MIGRATION =
    object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE cached_purchases_v5 (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "purchase_id INTEGER NOT NULL, name TEXT NOT NULL, amount_kopecks INTEGER, purchased_on_epoch_day INTEGER, " +
                    "category_id INTEGER NOT NULL, category_name TEXT NOT NULL, recipient_id INTEGER, recipient_name TEXT, " +
                    "comment TEXT, due_on_epoch_day INTEGER, PRIMARY KEY(account_id, home_id, purchase_id))",
            )
            db.execSQL(
                "INSERT INTO cached_purchases_v5 (account_id, home_id, purchase_id, name, amount_kopecks, purchased_on_epoch_day, " +
                    "category_id, category_name, recipient_id, recipient_name, comment) " +
                    "SELECT account_id, home_id, purchase_id, name, amount_kopecks, purchased_on_epoch_day, category_id, " +
                    "category_name, recipient_id, recipient_name, comment FROM cached_purchases",
            )
            db.execSQL("DROP TABLE cached_purchases")
            db.execSQL("ALTER TABLE cached_purchases_v5 RENAME TO cached_purchases")
            db.execSQL("ALTER TABLE purchase_sync_position ADD COLUMN plans_refreshed_at_epoch_ms INTEGER")
        }
    }

private val CATEGORY_CACHE_MIGRATION =
    object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE cached_categories (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "category_id INTEGER NOT NULL, parent_id INTEGER, name TEXT NOT NULL, version INTEGER NOT NULL, " +
                    "PRIMARY KEY(account_id, home_id, category_id))",
            )
            db.execSQL(
                "CREATE TABLE category_sync_position (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "generation TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(account_id, home_id))",
            )
        }
    }

private val FAMILY_CACHE_MIGRATION =
    object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE cached_home_cards (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "card_id INTEGER NOT NULL, name TEXT NOT NULL, kind TEXT, has_account INTEGER NOT NULL, " +
                    "PRIMARY KEY(account_id, home_id, card_id))",
            )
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
