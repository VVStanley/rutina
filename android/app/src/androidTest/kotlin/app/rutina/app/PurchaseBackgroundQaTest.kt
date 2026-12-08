package app.rutina.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.rutina.feature.purchases.data.PurchaseOwner
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.purchases.data.RoomPurchaseCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PurchaseBackgroundQaTest {
    @Test
    fun backgroundExchangeAppliesDemoChangeAndThenKeepsTheSameRevision() {
        val expectedAmount = InstrumentationRegistry.getArguments().getString("qaExpectedAmount")
        assumeTrue("Requires an explicit run against the local QA stand", expectedAmount != null)
        val expected = checkNotNull(expectedAmount).toLong()
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as RutinaApplication
        assertEquals("app.rutina.test", app.packageName)

        runBlocking(Dispatchers.IO) {
            assertFalse("Leave Rutina in the background before starting the test", app.purchaseScreenVisible)
            val session = checkNotNull(app.auth.purchaseSession()) { "Sign into the QA home before running the test" }
            assertTrue("Load the list online before running the test", session.offlineAllowed)
            val owner = PurchaseOwner(checkNotNull(session.accountId), checkNotNull(session.homeId))
            val database = RutinaDatabase.open(app)
            try {
                val cache = RoomPurchaseCache(database, database.purchases())
                val before = cache.read(owner)
                val initialRevision = checkNotNull(before.position.revision) { "The first full sync has not completed" }
                assertNotEquals("The demo edit must not have been loaded already", expected, fixtureAmount(before))
                val manager = WorkManager.getInstance(app)

                runWorker(manager)
                val updated = cache.read(owner)
                assertEquals(expected, fixtureAmount(updated))
                assertEquals(before.position.generation, updated.position.generation)
                assertTrue(checkNotNull(updated.position.revision) > initialRevision)

                runWorker(manager)
                val unchanged = cache.read(owner)
                assertEquals(updated.position.generation, unchanged.position.generation)
                assertEquals(updated.position.revision, unchanged.position.revision)
                assertEquals(updated.purchases, unchanged.purchases)
            } finally {
                database.close()
            }
        }
    }

    private fun fixtureAmount(snapshot: PurchaseSnapshot): Long =
        checkNotNull(snapshot.purchases.singleOrNull { it.name == "QA 2.2 — Фон" }?.amountKopecks) {
            "Load the QA background fixture on the phone first"
        }

    private suspend fun runWorker(manager: WorkManager) {
        val work =
            OneTimeWorkRequestBuilder<PurchaseSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        try {
            manager.enqueue(work).result.get(5, TimeUnit.SECONDS)
            val result =
                withTimeout(30_000) {
                    manager.getWorkInfoByIdFlow(work.id).filterNotNull().first { it.state.isFinished }
                }
            assertEquals(WorkInfo.State.SUCCEEDED, result.state)
        } finally {
            manager.cancelWorkById(work.id).result.get(5, TimeUnit.SECONDS)
        }
    }
}
