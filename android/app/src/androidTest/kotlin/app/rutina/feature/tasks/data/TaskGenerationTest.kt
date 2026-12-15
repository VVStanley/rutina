package app.rutina.feature.tasks.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rutina.app.RutinaDatabase
import app.rutina.core.network.ApiClient
import app.rutina.feature.auth.data.AuthApiResult
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LoginResponse
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.data.TOKEN_LENGTH
import app.rutina.feature.calendar.ui.CalendarViewModel
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.RoomPurchaseCache
import app.rutina.feature.purchases.data.recentPurchaseMonths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class TaskGenerationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "test-task-generation-${UUID.randomUUID()}.db"
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val responses = ConcurrentLinkedQueue<Reply>()
    private var database = RutinaDatabase.open(context, databaseName)
    private var cacheErrors = 0

    @After
    fun deleteTestDatabase() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun failedTaskReplacementClosesEveryCopyAcrossRestartAndRetriesInBackground() =
        runBlocking(Dispatchers.IO) {
            val auth = signedIn()
            val tasks = tasks(auth)
            loadTasks(tasks)
            val current = checkNotNull(auth.purchaseSession())
            assertTrue(auth.setOfflineAccess(current, true, auth.purchaseHomeAccess.value, includeCategories = true))
            assertTrue(auth.allowOfflineFamily(current, auth.purchaseHomeAccess.value.epoch))
            database.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER reject_task_position BEFORE INSERT ON task_positions
                BEGIN SELECT RAISE(ABORT, 'test failure'); END
                """.trimIndent(),
            )

            responses.add(exchange(SECOND, pendingName = "New task"))
            assertEquals(TaskResult.Unavailable, tasks.refresh(TODAY, null))
            assertEquals(1, cacheErrors)
            assertEquals(SECOND, auth.homeGeneration.value)
            assertNull(tasks.read(null, false))
            assertEquals(
                "Old task",
                database
                    .tasks()
                    .tasks(ACCOUNT, HOME, setOf(PENDING_TASKS))
                    .single()
                    .record()
                    .fields.name,
            )

            database.close()
            database = RutinaDatabase.open(context, databaseName)
            val restarted = auth()
            val session = checkNotNull(restarted.purchaseSession())
            assertEquals(SECOND, session.generation)
            assertFalse(session.offlineAllowed)
            assertFalse(session.categoryOfflineAllowed)
            assertFalse(session.familyOfflineAllowed)
            assertFalse(session.taskOfflineAllowed)
            val reloaded = tasks(restarted)
            assertNull(reloaded.read(null, false))
            responses.add(Reply("/tasks/sync", "", 503))
            assertTrue(reloaded.refreshInBackground())
            assertNull(reloaded.read(null, false))

            database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_task_position")
            responses.add(exchange(SECOND, pendingName = "New task"))
            assertFalse(reloaded.refreshInBackground())
            assertEquals(
                "New task",
                reloaded
                    .read(null, false)
                    ?.pending
                    ?.single()
                    ?.fields
                    ?.name,
            )
            assertFalse(checkNotNull(restarted.purchaseSession()).offlineAllowed)
            assertTrue(responses.isEmpty())
        }

    @Test
    fun purchasingGenerationDiscardsAnOldTaskAndItsNavigationTarget() =
        runBlocking(Dispatchers.IO) {
            val auth = signedIn()
            val tasks = tasks(auth)
            loadTasks(tasks)
            val old = checkNotNull(auth.purchaseSession())
            assertTrue(auth.confirmGeneration(old, auth.purchaseHomeAccess.value.epoch, SECOND))
            assertNull(tasks.read(null, false))
            assertEquals(RelatedTaskDetail(null, false), related(tasks))
            assertNull(tasks(auth()).read(null, false))
            assertTrue(responses.isEmpty())
        }

    @Test
    fun archiveSyncDoesNotPublishTheDetailFromThePreviousGeneration() =
        runBlocking(Dispatchers.IO) {
            val auth = signedIn()
            val tasks = tasks(auth)
            loadTasks(tasks)
            responses.add(Reply("/tasks/42", task(42, "Retired task", ARCHIVE.atDay(4)).toString()))
            responses.add(exchange(SECOND, archive = true, pendingName = "New task"))
            assertEquals(RelatedTaskDetail(null, false), related(tasks))
            assertEquals(SECOND, auth.homeGeneration.value)
            assertTrue(responses.isEmpty())
        }

    @Test
    fun archiveSyncChecksAnAbsentRecordByIdBeforeReportingDeletion() =
        runBlocking(Dispatchers.IO) {
            val tasks = tasks(signedIn())
            loadTasks(tasks)
            responses.add(Reply("/tasks/42", task(42, "Deleted task", ARCHIVE.atDay(4)).toString()))
            responses.add(exchange(FIRST, archive = true))
            responses.add(Reply("/tasks/42", """{"code":"task_not_found"}""", 404))
            assertEquals(RelatedTaskDetail(null, false, removed = true), related(tasks))
            assertTrue(responses.isEmpty())
        }

    @Test
    fun archiveSyncShowsTheCurrentRecordFromItsSnapshot() =
        runBlocking(Dispatchers.IO) {
            val tasks = tasks(signedIn())
            loadTasks(tasks)
            responses.add(Reply("/tasks/42", task(42, "Earlier task", ARCHIVE.atDay(4)).toString()))
            responses.add(exchange(FIRST, archive = true, archivedTask = task(42, "Updated task", ARCHIVE.atDay(4))))
            val detail = related(tasks)
            assertEquals("Updated task", detail.record?.fields?.name)
            assertTrue(detail.online)
            assertTrue(responses.isEmpty())
        }

    @Test
    fun accessRevokedDuringArchiveSyncDiscardsTheEarlierDetail() =
        runBlocking(Dispatchers.IO) {
            val auth = signedIn()
            val tasks = tasks(auth)
            loadTasks(tasks)
            responses.add(Reply("/tasks/42", task(42, "Hidden task", ARCHIVE.atDay(4)).toString()))
            responses.add(Reply("/tasks/sync", """{"code":"auth_invalid_session"}""", 401))
            assertEquals(RelatedTaskDetail(null, false), related(tasks))
            assertNull(auth.purchaseSession())
            assertNull(tasks(auth()).read(null, false))
            assertTrue(responses.isEmpty())
        }

    @Test
    fun regularTaskExchangeUpdatesAnAlreadyDownloadedCalendarAndInvalidatesItsDigest() =
        runBlocking(Dispatchers.IO) {
            val tasks = tasks(signedIn())
            val month = YearMonth.from(TODAY)
            val original = task(1, "Calendar task").put("planned_on", TODAY.toString())
            val snapshot =
                JSONObject()
                    .put("home_id", HOME)
                    .put("generation", FIRST.toString())
                    .put("revision", 1)
                    .put("home_time_zone", "UTC")
                    .put("digest", "a".repeat(64))
                    .put("tasks", JSONArray().put(original))
            responses.add(Reply("/tasks/calendar/$month", snapshot.toString()))
            assertTrue(tasks.refreshCalendar(month))
            assertTrue(checkNotNull(tasks.readCalendar(month)).complete)

            snapshot.put("revision", 2).put("tasks", JSONObject.NULL)
            responses.add(Reply("/tasks/calendar/$month", snapshot.toString()))
            assertTrue(tasks.refreshCalendar(month))
            assertEquals(
                TODAY,
                tasks
                    .readCalendar(month)
                    ?.tasks
                    ?.single()
                    ?.fields
                    ?.plannedOn,
            )

            val moved = TODAY.plusDays(1)
            val updated = task(1, "Calendar task").put("version", 2).put("planned_on", moved.toString())
            val regular = JSONObject(exchange(FIRST).body).put("revision", 3)
            regular.getJSONArray("portions").put(0, portion(PENDING_TASKS, JSONArray().put(updated)))
            responses.add(Reply("/tasks/sync", regular.toString()))
            assertEquals(TaskResult.Success(Unit), tasks.refresh(TODAY, null))
            val local = checkNotNull(tasks.readCalendar(month))
            assertFalse(local.complete)
            assertEquals(
                moved,
                local.tasks
                    .single()
                    .fields.plannedOn,
            )
            assertNull(
                database
                    .calendarTasks()
                    .months(ACCOUNT, HOME)
                    .single()
                    .digest,
            )

            val deletion = JSONObject(exchange(FIRST).body).put("revision", 4)
            deletion.getJSONArray("portions").put(0, portion(PENDING_TASKS, JSONArray()))
            responses.add(Reply("/tasks/sync", deletion.toString()))
            assertEquals(TaskResult.Success(Unit), tasks.refresh(TODAY, null))
            assertTrue(checkNotNull(tasks.readCalendar(month)).tasks.isEmpty())
        }

    @Test
    fun calendarReloadsPurchasesWhenFollowingTaskResponseReplacesGeneration() =
        runBlocking(Dispatchers.Main) {
            val auth = signedIn()
            val tasks = tasks(auth)
            loadTasks(tasks)
            val purchases =
                PurchaseRepository(
                    PurchaseApi(client(), auth::storedToken, auth::recheckSession, auth::rejectSession),
                    RoomPurchaseCache(database, database.purchases()),
                    auth::purchaseSession,
                    { session, allowed, access -> auth.setOfflineAccess(session, allowed, access) },
                    { error(it) },
                    auth.purchaseHomeAccess,
                    auth.homeGeneration,
                    auth::confirmGeneration,
                )
            val model = CalendarViewModel(tasks, purchases)
            val month = YearMonth.from(TODAY)
            val purchaseMonths =
                recentPurchaseMonths(month).joinToString {
                    """{"month":"$it","full":true,"purchases":[],"removed_ids":[]}"""
                }
            val taskSnapshot =
                JSONObject()
                    .put("home_id", HOME)
                    .put("generation", SECOND.toString())
                    .put("revision", 1)
                    .put("home_time_zone", "UTC")
                    .put("digest", "a".repeat(64))
                    .put("tasks", JSONArray().put(task(1, "Replacement task").put("planned_on", TODAY.toString())))
            responses.add(purchaseCalendar(FIRST, month, purchaseMonths))
            responses.add(Reply("/tasks/calendar/$month", taskSnapshot.toString()))
            responses.add(purchaseCalendar(SECOND, month, purchaseMonths))
            responses.add(Reply("/tasks/calendar/$month", taskSnapshot.toString()))
            val updates = launch { auth.homeGeneration.collect { model.refresh(month) } }
            try {
                withTimeout(10000) {
                    while (model.state.loading || model.state.tasks?.generation != SECOND ||
                        model.state.purchases
                            ?.position
                            ?.generation != SECOND
                    ) {
                        delay(10)
                    }
                }
                val state = model.state
                assertTrue(state.tasks?.complete == true)
                assertTrue(
                    state.purchases
                        ?.position
                        ?.periods
                        ?.any { it.month == month } == true,
                )
                assertFalse(state.failed)
                assertTrue(responses.isEmpty())
            } finally {
                updates.cancel()
                model.clear()
            }
        }

    private fun purchaseCalendar(
        generation: UUID,
        month: YearMonth,
        periods: String,
    ) = Reply(
        "/purchases/sync",
        """
        {"home_id":$HOME,"generation":"$generation","revision":1,"refreshed_at":"${month.atDay(14)}T12:00:00Z",
        "current_month":"$month","months":[$periods],"plans":{"full":true,"purchases":[],"removed_ids":[]}}
        """.trimIndent(),
    )

    private suspend fun related(tasks: TaskRepository): RelatedTaskDetail {
        var detail: RelatedTaskDetail? = null
        tasks.relatedDetails(
            RelatedTaskTarget(42, FIRST),
            TODAY,
            onCached = { error("The archive record has never been cached") },
            onResult = { detail = it },
        )
        return checkNotNull(detail)
    }

    private suspend fun loadTasks(tasks: TaskRepository) {
        responses.add(exchange(FIRST))
        assertEquals(TaskResult.Success(Unit), tasks.refresh(TODAY, null))
        assertEquals(
            "Old task",
            tasks
                .read(null, false)
                ?.pending
                ?.single()
                ?.fields
                ?.name,
        )
    }

    private fun store() = SessionStore(temporary.root.toPath().resolve("session"), { key }, { key }, { error("Unexpected key removal") })

    private fun auth(store: SessionStore = store()) =
        AuthRepository(
            { _, _ -> error("Unexpected sign-in") },
            { _, _ -> AuthApiResult.Unavailable },
            store,
            { error(it) },
        )

    private fun signedIn(): AuthRepository {
        val store = store()
        val token = "A".repeat(TOKEN_LENGTH)
        assertTrue(store.save(LoginResponse(ACCOUNT, token)))
        assertTrue(store.confirmHome(token, ACCOUNT, HOME))
        return auth(store)
    }

    private fun client(): ApiClient =
        ApiClient("http://local-test.invalid") { uri ->
            val reply = checkNotNull(responses.poll()) { "Unexpected request to ${uri.path}" }
            assertEquals(reply.path, uri.path)
            object : HttpURLConnection(uri.toURL()) {
                override fun connect() = Unit

                override fun disconnect() = Unit

                override fun usingProxy() = false

                override fun getOutputStream() = ByteArrayOutputStream()

                override fun getResponseCode() = reply.status

                override fun getContentType() = "application/json"

                override fun getInputStream() = reply.body.byteInputStream()

                override fun getErrorStream() = reply.body.byteInputStream()
            }
        }

    private fun tasks(auth: AuthRepository): TaskRepository =
        TaskRepository(
            TaskApi(client(), auth::rejectSession, auth::recheckSession),
            auth,
            database,
            { cacheErrors++ },
            Clock.fixed(Instant.parse("2026-12-14T12:00:00Z"), ZoneOffset.UTC),
        )

    private fun exchange(
        generation: UUID,
        archive: Boolean = false,
        pendingName: String = "Old task",
        archivedTask: JSONObject? = null,
    ): Reply {
        val portions = JSONArray()
        val month = YearMonth.from(TODAY)
        val scopes = (0L..2L).map { month.minusMonths(it) } + listOfNotNull(ARCHIVE.takeIf { archive })
        portions.put(portion(PENDING_TASKS, JSONArray().put(task(1, pendingName))))
        for (scope in scopes) {
            val records = JSONArray()
            if (scope == ARCHIVE && archivedTask != null) records.put(archivedTask)
            portions.put(portion(scope.atDay(1).toString(), records))
        }
        val body =
            JSONObject()
                .put("home_id", HOME)
                .put("generation", generation.toString())
                .put("revision", 1)
                .put("today", TODAY.toString())
                .put("home_time_zone", "UTC")
                .put("portions", portions)
        return Reply("/tasks/sync", body.toString())
    }

    private fun portion(
        scope: String,
        records: JSONArray,
    ): JSONObject =
        JSONObject()
            .put("scope", scope)
            .put("snapshot", true)
            .put("tasks", records)
            .put("removed_ids", JSONArray())

    private fun task(
        id: Int,
        name: String,
        completed: LocalDate? = null,
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("version", 1)
            .put("name", name)
            .put("priority", "minimal")
            .put("completed_on", completed?.toString())

    private data class Reply(
        val path: String,
        val body: String,
        val status: Int = 200,
    )

    private companion object {
        const val ACCOUNT = 1L
        const val HOME = 2L
        val FIRST = UUID(0, 1)
        val SECOND = UUID(0, 2)
        val TODAY = LocalDate.of(2026, 12, 14)
        val ARCHIVE = YearMonth.of(2026, 8)
    }
}
