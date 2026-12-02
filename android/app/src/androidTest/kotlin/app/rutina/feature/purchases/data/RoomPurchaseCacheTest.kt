package app.rutina.feature.purchases.data

import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rutina.app.RutinaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.time.LocalDate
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
            val snapshot = PurchaseSnapshot(listOf(ITEM), STAMP)
            val otherAccount = PurchaseOwner(2, OWNER.homeId)
            val otherHome = PurchaseOwner(OWNER.accountId, 2)
            assertEquals(PurchaseSnapshot(emptyList(), null), cache.read(OWNER))
            cache.replace(OWNER, snapshot)
            cache.replace(otherAccount, PurchaseSnapshot(emptyList(), STAMP))
            cache.save(OWNER, ITEM)
            cache.save(OWNER, ITEM)

            database.close()
            openDatabase()

            assertEquals(snapshot, cache.read(OWNER))
            assertEquals(PurchaseSnapshot(emptyList(), STAMP), cache.read(otherAccount))
            assertEquals(PurchaseSnapshot(emptyList(), null), cache.read(otherHome))
        }

    @Test
    fun failedReplacementRollsBackThePreviousListAndTimestamp() =
        runBlocking(Dispatchers.IO) {
            val snapshot = PurchaseSnapshot(listOf(ITEM), STAMP)
            cache.replace(OWNER, snapshot)
            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER reject_test_update BEFORE INSERT ON purchase_cache_updates
                BEGIN SELECT RAISE(ABORT, 'test failure'); END
                """.trimIndent(),
            )
            try {
                cache.replace(OWNER, PurchaseSnapshot(emptyList(), STAMP.plusSeconds(1)))
                fail("Expected the test trigger to abort replacement")
            } catch (error: PurchaseCacheException) {
                assertTrue(error.cause is SQLiteException)
                assertEquals(snapshot, cache.read(OWNER))
            }
        }

    @Test
    fun confirmedEditAndRemovalAreScopedAndPreserveTheRefreshTimestamp() =
        runBlocking(Dispatchers.IO) {
            val otherAccount = PurchaseOwner(2, OWNER.homeId)
            val original = PurchaseSnapshot(listOf(ITEM), STAMP)
            val edited = ITEM.copy(amountKopecks = 100)
            cache.replace(OWNER, original)
            cache.replace(otherAccount, original)
            cache.save(OWNER, edited)
            assertEquals(PurchaseSnapshot(listOf(edited), STAMP), cache.read(OWNER))

            cache.remove(OWNER, edited.id)
            database.close()
            openDatabase()
            assertEquals(PurchaseSnapshot(emptyList(), STAMP), cache.read(OWNER))
            assertEquals(original, cache.read(otherAccount))
        }

    private companion object {
        val OWNER = PurchaseOwner(1, 1)
        val STAMP: Instant = Instant.parse("2026-11-30T06:00:00Z")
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
