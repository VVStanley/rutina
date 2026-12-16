package app.rutina.feature.purchases.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rutina.app.RutinaDatabase
import app.rutina.feature.finance.data.ExpenseFilter
import app.rutina.feature.finance.data.ExpensePeriod
import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceSync
import app.rutina.feature.finance.data.Income
import app.rutina.feature.finance.data.IncomeMonth
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.finance.data.RefundMonth
import app.rutina.feature.finance.data.report
import app.rutina.feature.notes.data.CachedNote
import app.rutina.feature.payments.data.CachedPaymentPlan
import app.rutina.feature.payments.data.parsePaymentPlan
import app.rutina.feature.tasks.data.CalendarTaskMonth
import app.rutina.feature.tasks.data.PENDING_TASKS
import app.rutina.feature.tasks.data.TaskFields
import app.rutina.feature.tasks.data.TaskPosition
import app.rutina.feature.tasks.data.TaskPriority
import app.rutina.feature.tasks.data.TaskRecord
import app.rutina.feature.tasks.data.TaskRepeat
import app.rutina.feature.tasks.data.cached
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomPurchaseCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "test-purchases-${UUID.randomUUID()}.db"
    private lateinit var database: RutinaDatabase
    private lateinit var cache: RoomPurchaseCache

    @Before
    fun openDatabase() {
        database = RutinaDatabase.open(context, databaseName)
        cache = RoomPurchaseCache(database, database.purchases())
    }

    @After
    fun deleteTestDatabase() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun reopensScopedPurchasesAndDistinguishesEmptyListFromFirstLoad() =
        runBlocking(Dispatchers.IO) {
            val otherAccount = PurchaseOwner(2, OWNER.homeId)
            val otherHome = PurchaseOwner(OWNER.accountId, 2)
            assertEquals(PurchaseSnapshot(emptyList(), null), cache.read(OWNER))
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            cache.apply(otherAccount, snapshot(emptyList()), null, STAMP)
            val before = cache.read(OWNER)
            cache.save(OWNER, ITEM)
            cache.save(OWNER, ITEM)

            database.close()
            openDatabase()

            assertEquals(before, cache.read(OWNER))
            val empty = cache.read(otherAccount)
            assertEquals(STAMP, empty.refreshedAt)
            assertTrue(empty.purchases.isEmpty())
            assertEquals(3, empty.position.periods.size)
            assertEquals(PurchaseSnapshot(emptyList(), null), cache.read(otherHome))
        }

    @Test
    fun categoryDeltasSurviveReopenWithoutChangingPurchasesOrAnotherAccount() =
        runBlocking(Dispatchers.IO) {
            val otherAccount = 2L
            val cursor = CategoryCursor(OWNER.homeId, UUID.randomUUID(), 1)
            val root = CategoryEntry(ITEM.category.id, null, ITEM.category.name, 1)
            val child = CategoryEntry(root.id + 1, root.id, "Подкатегория", 1)
            val full = CategorySync(cursor, true, listOf(root, child), emptyList())
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            val purchasesBefore = cache.read(OWNER)
            database.categories().apply(OWNER.accountId, full)
            val otherBefore = database.categories().apply(otherAccount, full)
            val renamed = root.copy(name = "Новое название", version = 2)
            val delta = CategorySync(cursor.copy(revision = 2), false, listOf(renamed), listOf(child.id))
            val after = database.categories().apply(OWNER.accountId, delta)

            database.close()
            openDatabase()

            assertEquals(listOf(renamed), after.entries)
            assertEquals(delta.cursor, after.cursor)
            assertEquals(after, database.categories().catalog(OWNER.accountId, OWNER.homeId))
            assertEquals(otherBefore, database.categories().catalog(otherAccount, OWNER.homeId))
            assertEquals(purchasesBefore, cache.read(OWNER))
        }

    @Test
    fun failedReplacementRollsBackThePreviousListAndTimestamp() =
        runBlocking(Dispatchers.IO) {
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            val before = cache.read(OWNER)
            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER reject_test_update BEFORE INSERT ON purchase_sync_position
                BEGIN SELECT RAISE(ABORT, 'test failure'); END
                """.trimIndent(),
            )
            try {
                cache.apply(OWNER, snapshot(emptyList(), STAMP.plusSeconds(1)), null, STAMP)
                fail("Expected the test trigger to abort replacement")
            } catch (error: PurchaseCacheException) {
                assertTrue(error.cause is SQLiteException)
                assertEquals(before, cache.read(OWNER))
            }
        }

    @Test
    fun categoryWriteFailureLeavesThePreviousCompleteReportAfterReopeningRoom() =
        runBlocking(Dispatchers.IO) {
            val owner2 = PurchaseOwner(2, OWNER.homeId)
            var reportCache = RoomPurchaseCache(database, database.purchases(), database.finances(), database.categories())
            val boughtOn = CURRENT.minusMonths(1).atEndOfMonth()
            val refundOn = CURRENT.atDay(1)
            val purchase = ITEM.copy(purchasedOn = boughtOn)
            val oldCategory = CategoryEntry(purchase.category.id, null, purchase.category.name, 1)
            val initial = snapshot(listOf(purchase)).copy(revision = 1)
            val refund = Refund(19, purchase.id, purchase.name, 12_540, boughtOn, oldCategory.id, null, 500, refundOn, 1)
            val balance = FinanceBalance(20_000, 1, 7_960.toBigInteger(), boughtOn.withDayOfMonth(1), CURRENT.atEndOfMonth(), true)
            val previous =
                initial.copy(
                    finances =
                        FinanceSync(
                            balance,
                            initial.months.map { IncomeMonth(it.month, true, emptyList(), emptyList()) },
                            initial.months.map { month ->
                                RefundMonth(month.month, true, listOf(refund).filter { month.month == CURRENT }, emptyList())
                            },
                        ),
                    categories =
                        CategorySync(
                            CategoryCursor(OWNER.homeId, initial.generation, 1),
                            true,
                            listOf(oldCategory),
                            emptyList(),
                        ),
                )
            reportCache.apply(OWNER, previous, null, STAMP)
            reportCache.apply(owner2, previous, null, STAMP)
            val before = reportCache.read(OWNER)
            val newCategory = CategoryEntry(42, null, "Новая категория", 1)
            val moved = purchase.copy(category = PurchaseOption(newCategory.id, newCategory.name))
            val stamp = STAMP.plusSeconds(1)
            val newer =
                snapshot(listOf(moved), stamp).copy(
                    revision = 2,
                    finances =
                        checkNotNull(previous.finances).copy(
                            refundMonths =
                                initial.months.map { month ->
                                    RefundMonth(
                                        month.month,
                                        false,
                                        listOf(refund.copy(categoryId = newCategory.id)).filter { month.month == CURRENT },
                                        emptyList(),
                                    )
                                },
                        ),
                    categories =
                        CategorySync(
                            CategoryCursor(OWNER.homeId, initial.generation, 2),
                            false,
                            listOf(newCategory),
                            listOf(oldCategory.id),
                        ),
                )
            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER reject_test_category BEFORE INSERT ON cached_categories
                WHEN NEW.category_id = 42
                BEGIN SELECT RAISE(ABORT, 'test failure'); END
                """.trimIndent(),
            )
            try {
                reportCache.apply(OWNER, newer, null, stamp)
                fail("Expected the category write to roll back the complete exchange")
            } catch (error: PurchaseCacheException) {
                assertTrue(error.cause is SQLiteException)
            }
            database.close()
            openDatabase()
            reportCache = RoomPurchaseCache(database, database.purchases(), database.finances(), database.categories())
            val old = reportCache.read(OWNER)
            assertEquals(before, old)
            val period = ExpensePeriod(boughtOn, refundOn)
            val offline = checkNotNull(old.report(period, CURRENT, old.categories))
            assertEquals(STAMP, offline.refreshedAt)
            assertEquals(12_040.toBigInteger(), offline.calculate(ExpenseFilter(category = oldCategory.id)).total)

            database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_test_category")
            reportCache.apply(OWNER, newer, null, stamp)
            val updated = reportCache.read(OWNER)
            val report = checkNotNull(updated.report(period, CURRENT, updated.categories))
            assertEquals(2L, updated.categories?.cursor?.revision)
            assertEquals(listOf(newCategory), updated.categories?.entries)
            assertEquals(stamp, report.refreshedAt)
            assertEquals(12_040.toBigInteger(), report.calculate(ExpenseFilter(category = newCategory.id)).total)
            assertEquals(before, reportCache.read(owner2))
        }

    @Test
    fun confirmedEditAndRemovalAreScopedAndPreserveTheRefreshTimestamp() =
        runBlocking(Dispatchers.IO) {
            val otherAccount = PurchaseOwner(2, OWNER.homeId)
            val edited = ITEM.copy(amountKopecks = 100)
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            cache.apply(otherAccount, snapshot(listOf(ITEM)), null, STAMP)
            val original = cache.read(OWNER)
            cache.save(OWNER, edited)
            assertEquals(original.copy(purchases = listOf(edited)), cache.read(OWNER))

            cache.remove(OWNER, edited.id)
            database.close()
            openDatabase()
            assertEquals(original.copy(purchases = emptyList()), cache.read(OWNER))
            assertEquals(original, cache.read(otherAccount))
        }

    @Test
    fun appliesMovesBeforeUpsertsAndExpiresAnOldMonthAfterAWeek() =
        runBlocking(Dispatchers.IO) {
            val oldMonth = CURRENT.minusMonths(3)
            val old = ITEM.copy(id = 4, purchasedOn = oldMonth.atDay(1))
            cache.apply(OWNER, snapshot(listOf(ITEM, old), extra = oldMonth), oldMonth, STAMP)
            cache.viewed(OWNER, oldMonth, STAMP.plusSeconds(10))
            val weekLater = STAMP.plusSeconds(7 * 24 * 60 * 60)
            assertEquals(listOf(oldMonth), cache.position(OWNER).request(OWNER, true, null, weekLater).retainedMonths)
            assertEquals(emptyList<YearMonth>(), cache.position(OWNER).request(OWNER, true, null, weekLater.plusSeconds(10)).retainedMonths)
            val moved = ITEM.copy(purchasedOn = CURRENT.minusMonths(1).atDay(1))
            val response =
                snapshot(emptyList(), weekLater.plusSeconds(10)).copy(
                    months =
                        listOf(
                            PurchaseSyncMonth(CURRENT.minusMonths(1), false, listOf(moved), emptyList()),
                            PurchaseSyncMonth(CURRENT, false, emptyList(), listOf(ITEM.id)),
                            PurchaseSyncMonth(CURRENT.minusMonths(2), false, emptyList(), emptyList()),
                        ),
                )
            repeat(2) { cache.apply(OWNER, response, null, weekLater.plusSeconds(10)) }
            val stored = cache.read(OWNER)
            assertEquals(listOf(moved), stored.purchases)
            assertEquals(
                recentPurchaseMonths(CURRENT),
                stored.position.periods
                    .map(PurchasePeriod::month)
                    .toSet(),
            )
        }

    @Test
    fun reportViewKeepsSelectedArchiveMonthsAndDoesNotRenewAnotherAccountOrBackgroundExchange() =
        runBlocking(Dispatchers.IO) {
            val other = PurchaseOwner(2, OWNER.homeId)
            val first = CURRENT.minusMonths(5)
            val last = CURRENT.minusMonths(4)
            val range = PurchaseMonthRange(first, last)
            val initial = snapshot(emptyList(), extra = first)
            val response = initial.copy(months = initial.months + PurchaseSyncMonth(last, true, emptyList(), emptyList()))
            cache.apply(OWNER, response, null, STAMP, viewedRange = range)
            cache.apply(other, response, null, STAMP)

            val later = STAMP.plusSeconds(60)
            cache.apply(OWNER, response.copy(refreshedAt = later), null, later)
            val original = cache.position(OWNER)
            assertEquals(listOf(STAMP, STAMP), original.periods.filter { it.month in range }.map { it.lastViewedAt })
            assertTrue(original.periods.filter { it.month !in range }.all { it.lastViewedAt == null })
            cache.reportViewed(OWNER, range, UUID.randomUUID(), later)
            assertEquals(original, cache.position(OWNER))
            cache.reportViewed(OWNER, range, response.generation, later)
            assertEquals(
                listOf(later, later),
                cache
                    .position(OWNER)
                    .periods
                    .filter { it.month in range }
                    .map { it.lastViewedAt },
            )
            assertTrue(cache.position(other).periods.all { it.lastViewedAt == null })

            val expired = later.plusSeconds(7 * 24 * 60 * 60 + 1L)
            val position = cache.position(OWNER)
            assertTrue(position.request(OWNER, true, null, expired).retainedMonths.isEmpty())
            cache.apply(OWNER, snapshot(emptyList(), expired), null, expired)
            assertTrue(cache.position(OWNER).periods.none { it.month in range })
        }

    @Test
    fun plansKeepOlderDeadlinesAndTransitionAcrossBuckets() =
        runBlocking(Dispatchers.IO) {
            val plan = ITEM.copy(amountKopecks = null, purchasedOn = null, dueOn = CURRENT.minusYears(2).atDay(1))
            cache.apply(
                OWNER,
                snapshot(emptyList()).copy(plans = PurchaseSyncPlans(true, listOf(plan), emptyList())),
                null,
                STAMP,
            )
            assertEquals(listOf(plan), cache.read(OWNER).purchases)

            val bought = ITEM.copy(dueOn = plan.dueOn)
            val purchased =
                snapshot(listOf(bought)).copy(
                    revision = 1,
                    plans = PurchaseSyncPlans(false, emptyList(), listOf(plan.id)),
                )
            repeat(2) { cache.apply(OWNER, purchased, null, STAMP) }
            assertEquals(listOf(bought), cache.read(OWNER).purchases)

            val restoredPlan = plan.copy(amountKopecks = bought.amountKopecks)
            cache.apply(
                OWNER,
                snapshot(emptyList()).copy(
                    revision = 2,
                    plans = PurchaseSyncPlans(false, listOf(restoredPlan), emptyList()),
                ),
                null,
                STAMP,
            )
            val stored = cache.read(OWNER)
            assertEquals(listOf(restoredPlan), stored.purchases)
            assertEquals(STAMP, stored.position.plansRefreshedAt)
        }

    @Test
    fun financeArchiveEvictionLeavesTheConfirmedFullHistoryBalance() =
        runBlocking(Dispatchers.IO) {
            val financeCache = RoomPurchaseCache(database, database.purchases(), database.finances())
            val archive = CURRENT.minusMonths(3)
            val income = Income(1, 1000, archive.atDay(1), ITEM.category.id, null, 1)
            val largeBalance = "18446744073709551615".toBigInteger()
            val balance = FinanceBalance(0, 1, largeBalance, archive.atDay(1), CURRENT.atEndOfMonth(), true)
            val original = snapshot(listOf(ITEM), extra = archive)
            financeCache.apply(
                OWNER,
                original.copy(
                    finances =
                        FinanceSync(
                            balance,
                            original.months.map { month ->
                                IncomeMonth(
                                    month.month,
                                    true,
                                    listOf(income).filter { YearMonth.from(it.date) == month.month },
                                    emptyList(),
                                )
                            },
                        ),
                ),
                archive,
                STAMP,
            )
            val confirmed = checkNotNull(financeCache.read(OWNER).finances)
            assertEquals(listOf(income), confirmed.incomes)
            assertEquals(false, confirmed.refundsCovered)
            assertEquals(ITEM.amountKopecks, confirmed.expenses.single().amount)
            assertEquals(ITEM.category.id, confirmed.expenses.single().categoryId)

            financeCache.save(OWNER, ITEM.copy(amountKopecks = 400))
            assertEquals(confirmed, financeCache.read(OWNER).finances)
            financeCache.remove(OWNER, ITEM.id)
            assertEquals(confirmed, financeCache.read(OWNER).finances)

            val weekLater = STAMP.plusSeconds(7 * 24 * 60 * 60)
            val next = snapshot(listOf(ITEM), weekLater)
            financeCache.apply(
                OWNER,
                next.copy(
                    finances = FinanceSync(balance, next.months.map { IncomeMonth(it.month, true, emptyList(), emptyList()) }),
                ),
                null,
                weekLater,
            )
            database.close()
            openDatabase()
            val reopened = RoomPurchaseCache(database, database.purchases(), database.finances()).read(OWNER)
            assertEquals(confirmed.copy(incomes = emptyList()), reopened.finances)
            assertTrue(reopened.position.periods.none { it.month == archive })
        }

    @Test
    fun refundsMoveBetweenMonthsAndAnOutOfOrderSnapshotCannotRestoreOne() =
        runBlocking(Dispatchers.IO) {
            val financeCache = RoomPurchaseCache(database, database.purchases(), database.finances())
            val oldMonth = CURRENT.minusMonths(1)
            val boughtOn = oldMonth.atEndOfMonth()
            val refund = Refund(19, ITEM.id, ITEM.name, 12540, boughtOn, ITEM.category.id, null, 500, CURRENT.atDay(1), 1)
            val linkedPurchase = ITEM.copy(purchasedOn = boughtOn, refundId = refund.id)
            val balance = FinanceBalance(100000, 1, 87960.toBigInteger(), oldMonth.atDay(1), CURRENT.atEndOfMonth(), true)
            val initial = snapshot(listOf(linkedPurchase)).copy(revision = 1)
            val previous =
                initial.copy(
                    finances =
                        FinanceSync(
                            balance,
                            initial.months.map { IncomeMonth(it.month, true, emptyList(), emptyList()) },
                            initial.months.map { period ->
                                RefundMonth(period.month, true, listOf(refund).filter { period.month == CURRENT }, emptyList())
                            },
                        ),
                )
            financeCache.apply(OWNER, previous, null, STAMP)
            assertEquals(
                refund,
                financeCache
                    .read(OWNER)
                    .finances
                    ?.refunds
                    ?.single(),
            )
            val moved = refund.copy(date = boughtOn, version = 2)
            val changed =
                previous.copy(
                    revision = 2,
                    finances =
                        previous.finances?.copy(
                            refundMonths =
                                listOf(
                                    RefundMonth(oldMonth, false, listOf(moved), emptyList()),
                                    RefundMonth(CURRENT, false, emptyList(), listOf(refund.id)),
                                ),
                        ),
                )
            financeCache.apply(OWNER, changed, null, STAMP)
            assertEquals(
                moved,
                financeCache
                    .read(OWNER)
                    .finances
                    ?.refunds
                    ?.single(),
            )
            financeCache.apply(OWNER, previous, null, STAMP)
            val confirmed = financeCache.read(OWNER)
            assertEquals(2L, confirmed.position.revision)
            assertEquals(moved, confirmed.finances?.refunds?.single())
            assertEquals(refund.id, confirmed.purchases.single().refundId)
            assertTrue(confirmed.position.refundsCovered)
        }

    @Test
    fun migrationFromSixKeepsFinancialRowsAndTheExchangePosition() =
        runBlocking(Dispatchers.IO) {
            val exchange = snapshot(listOf(ITEM))
            cache.apply(OWNER, exchange, null, STAMP)
            val previous = cache.read(OWNER)
            database.close()
            val largeBalance = "18446744073709551615"
            val date = CURRENT.atDay(1)
            val schema =
                InstrumentationRegistry
                    .getInstrumentation()
                    .context.assets
                    .open("app.rutina.app.RutinaDatabase/6.json")
                    .bufferedReader()
                    .use { JSONObject(it.readText()).getJSONObject("database") }
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removePurchaseLinks(legacy)
                removeTaskTables(legacy)
                removeTimeZoneColumn(legacy)
                legacy.execSQL("DROP TABLE finance_refunds")
                legacy.execSQL("ALTER TABLE cached_purchases RENAME TO current_purchases")
                legacy.execSQL("DROP TABLE finance_balance")
                legacy.execSQL("DROP TABLE finance_operations")
                val tables = schema.getJSONArray("entities")
                for (index in 0 until tables.length()) {
                    val entity = tables.getJSONObject(index)
                    val name = entity.getString("tableName")
                    if (name in setOf("finance_balance", "finance_operations", "cached_purchases")) {
                        legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", name))
                    }
                }
                val purchaseColumns =
                    "account_id,home_id,purchase_id,name,amount_kopecks,purchased_on_epoch_day,comment," +
                        "due_on_epoch_day,category_id,category_name,recipient_id,recipient_name"
                legacy.execSQL("INSERT INTO cached_purchases ($purchaseColumns) SELECT $purchaseColumns FROM current_purchases")
                legacy.execSQL("DROP TABLE current_purchases")
                val setup = schema.getJSONArray("setupQueries")
                for (index in 0 until setup.length()) legacy.execSQL(setup.getString(index))
                legacy.execSQL(
                    "INSERT INTO finance_balance VALUES (?, ?, ?, -100, 2, ?, ?, ?, 1)",
                    arrayOf<Any>(
                        OWNER.accountId,
                        OWNER.homeId,
                        exchange.generation.toString(),
                        largeBalance,
                        date.toEpochDay(),
                        date.toEpochDay(),
                    ),
                )
                legacy.execSQL(
                    "INSERT INTO finance_operations VALUES (?, ?, 1, 9, ?, ?, 300, NULL, 3, 2, 'note')",
                    arrayOf<Any>(OWNER.accountId, OWNER.homeId, CURRENT.toString(), date.toEpochDay()),
                )
                legacy.version = 6
            }
            openDatabase()
            val migrated = RoomPurchaseCache(database, database.purchases(), database.finances()).read(OWNER)
            val finances = checkNotNull(migrated.finances)
            assertEquals(
                previous.copy(position = previous.position.copy(financeEnabled = true, financeCovered = true)),
                migrated.copy(finances = null),
            )
            assertEquals(FinanceBalance(-100, 2, largeBalance.toBigInteger(), date, date, true), finances.balance)
            assertEquals(listOf(Income(9, 300, date, 3, "note", 2)), finances.incomes)
            assertNull(finances.refundsCovered)
        }

    @Test
    fun migrationFromEightPreservesTheCursorAndPersistsTheConfirmedTimeZoneAfterExchange() =
        runBlocking(Dispatchers.IO) {
            val exchange = snapshot(listOf(ITEM))
            cache.apply(OWNER, exchange, null, STAMP)
            val previous = cache.read(OWNER)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removePurchaseLinks(legacy)
                removeTaskTables(legacy)
                removeTimeZoneColumn(legacy)
                legacy.execSQL("DROP TABLE finance_operations")
                legacy.execSQL(
                    "CREATE TABLE finance_operations (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                        "is_income INTEGER NOT NULL, id INTEGER NOT NULL, month TEXT NOT NULL, operation_epoch_day INTEGER NOT NULL, " +
                        "amount_kopecks INTEGER NOT NULL, title TEXT, category_id INTEGER, version INTEGER, comment TEXT, " +
                        "PRIMARY KEY(account_id, home_id, is_income, id))",
                )
                legacy.version = 8
            }
            openDatabase()
            assertEquals(previous, cache.read(OWNER))
            val zone = ZoneId.of("Asia/Irkutsk")
            cache.apply(OWNER, exchange.copy(homeTimeZone = zone), null, STAMP)
            database.close()
            openDatabase()
            assertEquals(previous.copy(position = previous.position.copy(homeTimeZone = zone)), cache.read(OWNER))
        }

    @Test
    fun migrationFromTenAddsTaskCacheAndPreservesPurchasedRows() =
        runBlocking(Dispatchers.IO) {
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            val previous = cache.read(OWNER)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removePurchaseLinks(legacy)
                removeTaskTables(legacy)
                legacy.version = 10
            }
            openDatabase()
            assertTrue(database.tasks().positions(OWNER.accountId, OWNER.homeId).isEmpty())
            assertEquals(previous, cache.read(OWNER))
        }

    @Test
    fun migrationFromElevenPreservesTasksAndStoresRepeat() =
        runBlocking(Dispatchers.IO) {
            val generation = UUID.randomUUID().toString()
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            val previous = cache.read(OWNER)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removePurchaseLinks(legacy)
                legacy.execSQL("DROP TABLE cached_tasks")
                legacy.execSQL(
                    "CREATE TABLE cached_tasks (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, id INTEGER NOT NULL, " +
                        "scope TEXT NOT NULL, version INTEGER NOT NULL, name TEXT NOT NULL, comment TEXT NOT NULL, " +
                        "planned_on TEXT, planned_at TEXT, recipient_id INTEGER, recipient_name TEXT, " +
                        "priority TEXT NOT NULL, completed_on TEXT, PRIMARY KEY(account_id, home_id, id))",
                )
                legacy.execSQL(
                    "INSERT INTO cached_tasks (account_id, home_id, id, scope, version, name, comment, planned_on, priority) " +
                        "VALUES (?, ?, 10, 'pending', 2, 'Filter', '', '2026-12-31', 'MEDIUM')",
                    arrayOf<Any>(OWNER.accountId, OWNER.homeId),
                )
                legacy.execSQL(
                    "INSERT INTO task_positions (account_id, home_id, scope, generation, revision, home_zone, " +
                        "updated_at, last_viewed_at) " +
                        "VALUES (?, ?, 'pending', ?, 5, 'Asia/Irkutsk', 100, 200)",
                    arrayOf<Any>(OWNER.accountId, OWNER.homeId, generation),
                )
                legacy.version = 11
            }
            openDatabase()
            val old =
                TaskRecord(10, 2, TaskFields("Filter", plannedOn = LocalDate.of(2026, 12, 31), priority = TaskPriority.MEDIUM), null, null)
            val tasks = database.tasks()
            assertEquals(old, tasks.tasks(OWNER.accountId, OWNER.homeId, setOf(PENDING_TASKS)).single().record())
            val position = tasks.positions(OWNER.accountId, OWNER.homeId).single()
            assertEquals(Long.MAX_VALUE, position.revision)
            assertEquals(generation, position.generation)
            assertEquals(200L, position.lastViewedAt)
            val recurring = old.copy(fields = old.fields.copy(repeat = TaskRepeat.ONE_MONTH))
            tasks.saveTasks(listOf(recurring.cached(OWNER.accountId, OWNER.homeId, PENDING_TASKS)))
            database.close()
            openDatabase()
            assertEquals(
                recurring,
                database
                    .tasks()
                    .tasks(OWNER.accountId, OWNER.homeId, setOf(PENDING_TASKS))
                    .single()
                    .record(),
            )
            assertEquals(previous, cache.read(OWNER))
        }

    @Test
    fun migrationPreservesDownloadedRowsAndLegacyTimestamp() =
        runBlocking(Dispatchers.IO) {
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                legacy.execSQL(
                    "CREATE TABLE cached_purchases (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, purchase_id INTEGER NOT NULL, " +
                        "name TEXT NOT NULL, amount_kopecks INTEGER NOT NULL, purchased_on_epoch_day INTEGER NOT NULL, comment TEXT, " +
                        "category_id INTEGER NOT NULL, category_name TEXT NOT NULL, recipient_id INTEGER, recipient_name TEXT, " +
                        "PRIMARY KEY(account_id, home_id, purchase_id))",
                )
                legacy.execSQL(
                    "CREATE TABLE purchase_cache_updates (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                        "refreshed_at_epoch_ms INTEGER NOT NULL, PRIMARY KEY(account_id, home_id))",
                )
                legacy.execSQL(
                    "INSERT INTO cached_purchases VALUES (1,1,3,?,12540,?,?,2,?,NULL,NULL)",
                    arrayOf<Any?>(ITEM.name, checkNotNull(ITEM.purchasedOn).toEpochDay(), ITEM.comment, ITEM.category.name),
                )
                legacy.execSQL("INSERT INTO purchase_cache_updates VALUES (1,1,?)", arrayOf(STAMP.toEpochMilli()))
                legacy.version = 1
            }
            openDatabase()
            assertEquals(PurchaseSnapshot(listOf(ITEM), STAMP), cache.read(OWNER))
            cache.apply(OWNER, snapshot(listOf(ITEM)), null, STAMP)
            assertEquals(listOf(ITEM), cache.read(OWNER).purchases)
        }

    @Test
    fun migrationFromTwelveRefreshesLinksAndKeepsTargetedArchiveAcrossReopen() =
        runBlocking(Dispatchers.IO) {
            val original = snapshot(listOf(ITEM))
            cache.apply(OWNER, original, null, STAMP)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removePurchaseLinks(legacy)
                legacy.version = 12
            }
            openDatabase()
            assertEquals(listOf(ITEM), cache.read(OWNER).purchases)
            assertNull(cache.position(OWNER).revision)
            val linked = ITEM.copy(taskId = 42)
            val archived = linked.copy(id = 99, purchasedOn = checkNotNull(linked.purchasedOn).minusMonths(4))
            val exchanged = snapshot(listOf(linked)).copy(revision = 1)
            cache.apply(OWNER, exchanged, null, STAMP)
            val target = PurchaseTask(PurchaseOption(42, "Filter"), exchanged.generation)
            cache.saveTaskPurchases(OWNER, TaskPurchases(target, listOf(linked, archived), emptyList()), STAMP)
            database.close()
            openDatabase()
            assertEquals(1L, cache.position(OWNER).revision)
            assertEquals(listOf(linked), cache.read(OWNER).purchases)
            assertEquals(listOf(linked, archived), cache.taskPurchases(OWNER, 42, STAMP)?.purchases)
            assertNull(cache.taskPurchases(PurchaseOwner(2, OWNER.homeId), 42, STAMP))

            cache.apply(OWNER, snapshot(listOf(ITEM)).copy(revision = 2), null, STAMP.plusSeconds(8 * 86400))
            assertNull(cache.taskPurchases(OWNER, 42, STAMP.plusSeconds(8 * 86400)))
            assertEquals(listOf(ITEM), cache.read(OWNER).purchases)
        }

    @Test
    fun exchangeUpdatesArchivedTaskLinksWithoutLoadingTheMonth() =
        runBlocking(Dispatchers.IO) {
            val initial = snapshot(listOf(ITEM.copy(taskId = 42)))
            cache.apply(OWNER, initial, null, STAMP)
            val target = PurchaseTask(PurchaseOption(42, "Filter"), initial.generation)
            val archive = ITEM.copy(id = 99, taskId = 42, purchasedOn = CURRENT.minusMonths(4).atDay(1))
            cache.saveTaskPurchases(OWNER, TaskPurchases(target, initial.months.flatMap { it.purchases } + archive, emptyList()), STAMP)

            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removeCalendarTables(legacy)
                legacy.execSQL("ALTER TABLE task_purchase_views DROP COLUMN digest")
                legacy.version = 13
            }
            openDatabase()
            assertEquals(listOf(TaskLinkCursor(42, null)), cache.position(OWNER).taskLinks)
            assertEquals(2, cache.taskPurchases(OWNER, 42, STAMP)?.purchases?.size)

            val moved = ITEM.copy(taskId = 42, purchasedOn = CURRENT.minusMonths(5).atDay(1))
            val exchanged =
                snapshot(emptyList()).copy(
                    revision = 1,
                    taskLinks = listOf(TaskLinkSnapshot(42, "Filter", "updated", listOf(moved))),
                )
            cache.apply(OWNER, exchanged, null, STAMP)
            val links = checkNotNull(cache.taskPurchases(OWNER, 42, STAMP))
            assertEquals(listOf(moved), links.purchases)
            assertTrue(links.complete)
            assertEquals("updated", links.digest)
            assertTrue(cache.read(OWNER).purchases.isEmpty())
            assertTrue(cache.position(OWNER).periods.none { it.month == CURRENT.minusMonths(5) })

            cache.apply(
                OWNER,
                exchanged.copy(revision = 2, taskLinks = listOf(TaskLinkSnapshot(42, null, null, emptyList()))),
                null,
                STAMP,
            )
            assertNull(cache.taskPurchases(OWNER, 42, STAMP))
        }

    @Test
    fun migrationFromFourteenKeepsLinkedPurchasesAndOpensNewNotesCache() =
        runBlocking(Dispatchers.IO) {
            val linked = ITEM.copy(taskId = 42)
            cache.apply(OWNER, snapshot(listOf(linked)), null, STAMP)
            val old = cache.read(OWNER)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                removeCalendarTables(legacy)
                legacy.version = 14
            }
            openDatabase()
            assertEquals(old, cache.read(OWNER))
            val entry = CachedNote(OWNER.accountId, OWNER.homeId, 7, 1, "Размер полки", null, "Алексей")
            database.notes().write(listOf(entry))
            database.close()
            openDatabase()
            assertEquals(listOf(entry), database.notes().read(OWNER.accountId, OWNER.homeId))
            assertTrue(database.notes().read(OWNER.accountId + 1, OWNER.homeId).isEmpty())
        }

    @Test
    fun migrationFromFifteenPreservesCalendarCoverageWithoutRequiringADigest() =
        runBlocking(Dispatchers.IO) {
            val month =
                CalendarTaskMonth(
                    TaskPosition(OWNER.accountId, OWNER.homeId, CURRENT.atDay(1).toString(), UUID(0, 1).toString(), 12, "UTC", 30, 30),
                    complete = true,
                )
            database.calendarTasks().save(month)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                legacy.execSQL("ALTER TABLE calendar_task_months DROP COLUMN digest")
                legacy.version = 15
            }
            openDatabase()
            assertEquals(listOf(month), database.calendarTasks().months(OWNER.accountId, OWNER.homeId))
        }

    @Test
    fun migrationFromSixteenKeepsPurchasesAndEarlyPaymentPlanSurvivesArchiveEviction() =
        runBlocking(Dispatchers.IO) {
            val oldMonth = CURRENT.minusMonths(3)
            val paid = ITEM.copy(purchasedOn = oldMonth.atDay(1))
            cache.apply(OWNER, snapshot(listOf(paid), STAMP, oldMonth), oldMonth, STAMP)
            database.close()
            context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null).use { legacy ->
                removePaymentSchema(legacy)
                legacy.version = 16
            }
            openDatabase()
            assertEquals(paid, cache.read(OWNER).purchases.single())

            val month = CURRENT.plusMonths(1)
            val generation = UUID(0, 1).toString()
            val plan =
                JSONObject(
                    """
                    {
                      "home_id": ${OWNER.homeId}, "generation": "$generation", "revision": 1,
                      "digest": "${"a".repeat(64)}", "today": "${CURRENT.atDay(1)}",
                      "schedules": [{"id": 3, "name": "Страхование", "cadence": "yearly",
                        "first_on": "${month.atDay(1)}", "category": "Дом"}],
                      "payments": [{"schedule_id": 3, "month": "${month.atDay(1)}", "due_on": "${month.atDay(1)}",
                        "name": "Страхование", "category": "Дом", "amount_kopecks": 10000,
                        "purchase_id": ${paid.id}, "purchased_on": "${paid.purchasedOn}", "version": 1}]
                    }
                    """.trimIndent(),
                )
            database.payments().write(
                CachedPaymentPlan(
                    OWNER.accountId,
                    OWNER.homeId,
                    month.toString(),
                    month.atDay(1).toString(),
                    month.atEndOfMonth().toString(),
                    generation,
                    "test-account",
                    plan.getString("digest"),
                    true,
                    plan.toString(),
                    STAMP.toEpochMilli(),
                ),
            )
            val expired = STAMP.plusSeconds(8 * 24 * 60 * 60L)
            cache.apply(OWNER, snapshot(emptyList(), expired), null, expired)
            database.close()
            openDatabase()

            assertTrue(cache.read(OWNER).purchases.none { it.id == paid.id })
            val retained = database.payments().plan(OWNER.accountId, OWNER.homeId, month.toString())
            assertTrue(retained?.complete == true)
            assertEquals(paid.purchasedOn, parsePaymentPlan(JSONObject(retained?.document.orEmpty()))?.payments?.single()?.purchasedOn)
            assertNull(database.payments().plan(OWNER.accountId + 1, OWNER.homeId, month.toString()))
        }

    private fun removePaymentSchema(database: SQLiteDatabase) {
        database.execSQL("DROP TABLE payment_plans")
        database.execSQL("ALTER TABLE cached_purchases DROP COLUMN schedule_id")
    }

    private fun removeCalendarTables(database: SQLiteDatabase) {
        database.execSQL("DROP TABLE cached_notes")
        database.execSQL("DROP TABLE note_positions")
        database.execSQL("DROP TABLE calendar_tasks")
        database.execSQL("DROP TABLE calendar_task_months")
    }

    private fun removePurchaseLinks(database: SQLiteDatabase) {
        removeCalendarTables(database)
        database.execSQL("DROP TABLE task_purchase_views")
        database.execSQL("ALTER TABLE cached_purchases DROP COLUMN task_id")
        database.execSQL("ALTER TABLE cached_purchases DROP COLUMN linked_viewed_at")
        database.execSQL("ALTER TABLE purchase_sync_position DROP COLUMN links_need_snapshot")
    }

    private fun removeTaskTables(database: SQLiteDatabase) {
        database.execSQL("DROP TABLE cached_tasks")
        database.execSQL("DROP TABLE task_positions")
    }

    private fun removeTimeZoneColumn(database: SQLiteDatabase) {
        val columns = "account_id, home_id, current_month, generation, revision, plans_refreshed_at_epoch_ms"
        database.execSQL("ALTER TABLE purchase_sync_position RENAME TO current_position")
        database.execSQL(
            "CREATE TABLE purchase_sync_position (account_id INTEGER NOT NULL, home_id INTEGER NOT NULL, " +
                "current_month TEXT NOT NULL, generation TEXT NOT NULL, revision INTEGER NOT NULL, " +
                "plans_refreshed_at_epoch_ms INTEGER, PRIMARY KEY(account_id, home_id))",
        )
        database.execSQL("INSERT INTO purchase_sync_position ($columns) SELECT $columns FROM current_position")
        database.execSQL("DROP TABLE current_position")
    }

    private fun snapshot(
        items: List<Purchase>,
        stamp: Instant = STAMP,
        extra: YearMonth? = null,
    ): PurchaseSyncResponse =
        PurchaseSyncResponse(
            OWNER.homeId,
            CURRENT,
            UUID(0, 1),
            0,
            stamp,
            (recentPurchaseMonths(CURRENT) + listOfNotNull(extra)).map { month ->
                PurchaseSyncMonth(month, true, items.filter { it.purchasedOn?.let(YearMonth::from) == month }, emptyList())
            },
        )

    private companion object {
        val OWNER = PurchaseOwner(1, 1)
        val STAMP: Instant = Instant.parse("2026-11-30T06:00:00Z")
        val CURRENT: YearMonth = YearMonth.of(2026, 11)
        val ITEM =
            Purchase(
                id = 3,
                name = "Household supplies",
                amountKopecks = 12_540,
                purchasedOn = LocalDate.of(2026, 11, 30),
                category = PurchaseOption(2, "Household"),
                recipient = null,
                comment = "Test note",
            )
    }
}
