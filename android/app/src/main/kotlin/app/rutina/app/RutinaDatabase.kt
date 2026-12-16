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
import app.rutina.feature.finance.data.RefundRow
import app.rutina.feature.home.data.CachedFamilyCard
import app.rutina.feature.home.data.HomeCache
import app.rutina.feature.notes.data.CachedNote
import app.rutina.feature.notes.data.NoteCache
import app.rutina.feature.notes.data.NotePosition
import app.rutina.feature.payments.data.CachedPaymentPlan
import app.rutina.feature.payments.data.PaymentCache
import app.rutina.feature.purchases.data.CachedCategory
import app.rutina.feature.purchases.data.CachedPurchase
import app.rutina.feature.purchases.data.CategoryCache
import app.rutina.feature.purchases.data.CategorySyncPosition
import app.rutina.feature.purchases.data.PurchaseCacheQueries
import app.rutina.feature.purchases.data.PurchaseCacheUpdate
import app.rutina.feature.purchases.data.PurchasePeriodRow
import app.rutina.feature.purchases.data.PurchaseSyncPositionRow
import app.rutina.feature.purchases.data.TaskPurchaseView
import app.rutina.feature.tasks.data.CachedCalendarTask
import app.rutina.feature.tasks.data.CachedTask
import app.rutina.feature.tasks.data.CalendarTaskCache
import app.rutina.feature.tasks.data.CalendarTaskMonth
import app.rutina.feature.tasks.data.TaskCache
import app.rutina.feature.tasks.data.TaskPosition

@Database(
    entities = [
        CachedPurchase::class, PurchaseCacheUpdate::class, PurchaseSyncPositionRow::class, PurchasePeriodRow::class,
        CachedFamilyCard::class, CachedCategory::class, CategorySyncPosition::class,
        FinanceBalanceRow::class, FinanceOperationRow::class, RefundRow::class,
        CachedTask::class, TaskPosition::class, TaskPurchaseView::class,
        CachedNote::class, NotePosition::class, CachedCalendarTask::class, CalendarTaskMonth::class,
        CachedPaymentPlan::class,
    ],
    version = 17,
    exportSchema = true,
)
internal abstract class RutinaDatabase : RoomDatabase() {
    abstract fun purchases(): PurchaseCacheQueries

    abstract fun home(): HomeCache

    abstract fun categories(): CategoryCache

    abstract fun finances(): FinanceCache

    abstract fun tasks(): TaskCache

    abstract fun payments(): PaymentCache

    abstract fun notes(): NoteCache

    abstract fun calendarTasks(): CalendarTaskCache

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
                    FINANCE_COLUMN_NAMES_MIGRATION,
                    REFUND_CACHE_MIGRATION,
                    HOME_TIME_ZONE_MIGRATION,
                    EXPENSE_RECIPIENT_MIGRATION,
                    TASK_CACHE_MIGRATION,
                    TASK_REPEAT_MIGRATION,
                    PURCHASE_TASK_MIGRATION,
                    TASK_LINK_DIGEST_MIGRATION,
                    NOTES_MIGRATION,
                    CALENDAR_DIGEST_MIGRATION,
                    PAYMENT_PLAN_MIGRATION,
                ).build()
    }
}

private val EXPENSE_RECIPIENT_MIGRATION =
    object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE finance_operations ADD COLUMN recipient_id INTEGER")
        }
    }

private val HOME_TIME_ZONE_MIGRATION =
    object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE purchase_sync_position ADD COLUMN home_time_zone TEXT")
        }
    }

private val REFUND_CACHE_MIGRATION =
    object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cached_purchases ADD COLUMN refund_id INTEGER")
            db.execSQL("ALTER TABLE finance_balance ADD COLUMN refunds_covered INTEGER")
            db.execSQL(
                """
                CREATE TABLE finance_refunds (
                    account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, id INTEGER NOT NULL,
                    month TEXT NOT NULL, purchase_id INTEGER NOT NULL, purchase_name TEXT NOT NULL,
                    purchase_kopecks INTEGER NOT NULL, purchased_on_epoch_day INTEGER NOT NULL,
                    category_id INTEGER NOT NULL, recipient_id INTEGER, recipient_name TEXT, amount_kopecks INTEGER NOT NULL,
                    received_on_epoch_day INTEGER NOT NULL, version INTEGER NOT NULL,
                    PRIMARY KEY(account_id, home_id, id)
                )
                """.trimIndent(),
            )
        }
    }

private val FINANCE_COLUMN_NAMES_MIGRATION =
    object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN accountId TO account_id")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN homeId TO home_id")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN opening TO opening_balance_kopecks")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN openingVersion TO opening_balance_version")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN current TO current_balance_kopecks")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN startsOn TO accounting_starts_on_epoch_day")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN today TO today_epoch_day")
            db.execSQL("ALTER TABLE finance_balance RENAME COLUMN canManage TO can_manage")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN accountId TO account_id")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN homeId TO home_id")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN income TO is_income")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN epochDay TO operation_epoch_day")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN amount TO amount_kopecks")
            db.execSQL("ALTER TABLE finance_operations RENAME COLUMN categoryId TO category_id")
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

private val TASK_CACHE_MIGRATION =
    object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE cached_tasks (
                    account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, id INTEGER NOT NULL, scope TEXT NOT NULL,
                    version INTEGER NOT NULL, name TEXT NOT NULL, comment TEXT NOT NULL, planned_on TEXT, planned_at TEXT,
                    recipient_id INTEGER, recipient_name TEXT, priority TEXT NOT NULL, completed_on TEXT,
                    PRIMARY KEY(account_id, home_id, id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE task_positions (
                    account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, scope TEXT NOT NULL, generation TEXT NOT NULL,
                    revision INTEGER NOT NULL, home_zone TEXT NOT NULL, updated_at INTEGER NOT NULL, last_viewed_at INTEGER,
                    PRIMARY KEY(account_id, home_id, scope)
                )
                """.trimIndent(),
            )
        }
    }

private val TASK_REPEAT_MIGRATION =
    object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cached_tasks ADD COLUMN repeat TEXT")
            // The old APK cached tasks without their repeat interval, even at the latest revision.
            // An ahead-of-server cursor requests a snapshot while keeping the offline scopes readable.
            db.execSQL("UPDATE task_positions SET revision = ?", arrayOf<Any>(Long.MAX_VALUE))
        }
    }

private val PURCHASE_TASK_MIGRATION =
    object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cached_purchases ADD COLUMN task_id INTEGER")
            db.execSQL("ALTER TABLE cached_purchases ADD COLUMN linked_viewed_at INTEGER")
            db.execSQL(
                "CREATE TABLE task_purchase_views (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "task_id INTEGER NOT NULL, generation TEXT NOT NULL, name TEXT NOT NULL, viewed_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(account_id, home_id, task_id))",
            )
            db.execSQL("ALTER TABLE purchase_sync_position ADD COLUMN links_need_snapshot INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE purchase_sync_position SET links_need_snapshot = 1")
        }
    }

private val TASK_LINK_DIGEST_MIGRATION =
    object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE task_purchase_views ADD COLUMN digest TEXT")
        }
    }

private val NOTES_MIGRATION =
    object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE cached_notes (account INTEGER NOT NULL, home INTEGER NOT NULL, id INTEGER NOT NULL, " +
                    "version INTEGER NOT NULL, text TEXT NOT NULL, date TEXT, author TEXT, PRIMARY KEY(account, home, id))",
            )
            db.execSQL(
                "CREATE TABLE note_positions (account INTEGER NOT NULL, home INTEGER NOT NULL, accessDigest TEXT NOT NULL, " +
                    "generation TEXT NOT NULL, revision INTEGER NOT NULL, refreshedAt INTEGER NOT NULL, PRIMARY KEY(account, home))",
            )
            db.execSQL(
                "CREATE TABLE calendar_tasks (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, id INTEGER NOT NULL, " +
                    "scope TEXT NOT NULL, version INTEGER NOT NULL, name TEXT NOT NULL, comment TEXT NOT NULL, " +
                    "planned_on TEXT, planned_at TEXT, recipient_id INTEGER, recipient_name TEXT, priority TEXT NOT NULL, " +
                    "completed_on TEXT, repeat TEXT, PRIMARY KEY(account_id, home_id, scope, id))",
            )
            db.execSQL(
                "CREATE TABLE calendar_task_months (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                    "scope TEXT NOT NULL, generation TEXT NOT NULL, revision INTEGER NOT NULL, home_zone TEXT NOT NULL, " +
                    "updated_at INTEGER NOT NULL, last_viewed_at INTEGER, complete INTEGER NOT NULL, PRIMARY KEY(account_id, home_id, scope))",
            )
        }
    }

private val CALENDAR_DIGEST_MIGRATION =
    object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE calendar_task_months ADD COLUMN digest TEXT")
        }
    }

private val PAYMENT_PLAN_MIGRATION =
    object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE cached_purchases ADD COLUMN schedule_id INTEGER")
            db.execSQL(
                """
                CREATE TABLE payment_plans (
                    account INTEGER NOT NULL, home INTEGER NOT NULL, period TEXT NOT NULL,
                    first TEXT NOT NULL, last TEXT NOT NULL, generation TEXT NOT NULL,
                    accessDigest TEXT NOT NULL, digest TEXT, complete INTEGER NOT NULL,
                    document TEXT NOT NULL, refreshedAt INTEGER NOT NULL,
                    PRIMARY KEY(account, home, period)
                )
                """.trimIndent(),
            )
        }
    }
