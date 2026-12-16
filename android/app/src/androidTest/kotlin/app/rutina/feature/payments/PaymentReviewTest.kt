package app.rutina.feature.payments

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rutina.app.RutinaDatabase
import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthApiResult
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LoginResponse
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.data.TOKEN_LENGTH
import app.rutina.feature.payments.data.PaymentApi
import app.rutina.feature.payments.data.PaymentCadence
import app.rutina.feature.payments.data.PaymentRepository
import app.rutina.feature.payments.data.PaymentWindow
import app.rutina.feature.payments.data.ScheduleDraft
import app.rutina.feature.payments.ui.PaymentPage
import app.rutina.feature.payments.ui.PaymentViewModel
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.RoomPurchaseCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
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
import java.io.IOException
import java.net.HttpURLConnection
import java.time.YearMonth
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class PaymentReviewTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "test-payment-review-${UUID.randomUUID()}.db"
    private val database = RutinaDatabase.open(context, databaseName)
    private val generation = UUID(0, 1)
    private val submission = UUID(0, 2)
    private val token = "A".repeat(TOKEN_LENGTH)
    private val month = PaymentWindow(YearMonth.of(2027, 1))
    private val replies = ConcurrentLinkedQueue<Reply>()
    private val requests = ConcurrentLinkedQueue<JSONObject>()

    @After
    fun deleteTestDatabase() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun lostCreateResponseRetainsCommandAndExpiredReceiptRequiresASeparateAction() =
        runBlocking(Dispatchers.Main) {
            val (auth, _, model) = dependencies()
            try {
                model.navigate(PaymentPage.Create)
                val draft = ScheduleDraft("Internet", PaymentCadence.MONTHLY, month.month.atDay(15), null, 0, 1, null)
                replies.add(Reply("/purchases/submissions", 201, """{"submission_id":"$submission"}"""))
                replies.add(Reply("/payments/schedules", null))
                model.create(generation, draft) { error("Unconfirmed create reported as saved") }
                await { !model.busy }
                assertTrue(model.unknown)
                val original = checkNotNull(requests.poll())
                assertEquals(submission.toString(), original.getString("submission_id"))

                model.bind(auth.sessionAccess.value, auth.purchaseHomeAccess.value.epoch, generation)
                model.navigate(PaymentPage.Schedules)
                assertEquals(PaymentPage.Create, model.page)
                assertEquals(draft, model.submittedSchedule)

                replies.add(Reply("/payments/schedules", null, beforeSend = true))
                model.retry { error("Disconnected retry reported as saved") }
                await { !model.busy }
                assertTrue(model.unknown)
                assertTrue(requests.isEmpty())

                replies.add(Reply("/payments/schedules", 409, """{"code":"purchase_result_unavailable"}"""))
                model.retry { error("Expired receipt reported as saved") }
                await { !model.busy }
                assertEquals(original.toString(), checkNotNull(requests.poll()).toString())
                assertTrue(model.conflicting)
                model.useCurrent()
                assertTrue(model.conflicting)

                replies.add(plan(1))
                model.load(month)
                await { model.conflictChecked }
                model.useCurrent()
                assertFalse(model.conflicting)
                assertEquals(draft, model.submittedSchedule)
                assertTrue(requests.isEmpty())
                assertTrue(replies.isEmpty())
            } finally {
                auth.rejectSession(token, ErrorCode.AUTH_INVALID_SESSION)
                model.bind(auth.sessionAccess.value, auth.purchaseHomeAccess.value.epoch, auth.homeGeneration.value)
            }
        }

    @Test
    fun backgroundRefreshUpdatesOpenPlanAndRevokedAccessHidesIt() =
        runBlocking(Dispatchers.Main) {
            val (auth, payments, model) = dependencies()
            try {
                replies.add(plan(1))
                model.load(month)
                await {
                    model.load
                        ?.snapshot
                        ?.plan
                        ?.revision == 1L
                }
                replies.add(plan(2, "Insurance"))
                assertFalse(payments.refreshInBackground())
                await {
                    model.load
                        ?.snapshot
                        ?.plan
                        ?.schedules
                        ?.singleOrNull()
                        ?.name == "Insurance"
                }
                assertEquals(
                    2L,
                    model.load
                        ?.snapshot
                        ?.plan
                        ?.revision,
                )
            } finally {
                auth.rejectSession(token, ErrorCode.AUTH_INVALID_SESSION)
                model.bind(auth.sessionAccess.value, auth.purchaseHomeAccess.value.epoch, auth.homeGeneration.value)
            }
            assertNull(model.load)
            assertNull(payments.read(month))
        }

    @Test
    fun planResponseFromPreviousGenerationCannotReplaceCache() =
        runBlocking(Dispatchers.Main) {
            val (auth, payments, model) = dependencies()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            try {
                replies.add(plan(1))
                payments.refresh(month)
                replies.add(
                    plan(2).copy(
                        onResponse = {
                            started.complete(Unit)
                            check(release.await(5, TimeUnit.SECONDS))
                        },
                    ),
                )
                val refresh = async { payments.refresh(month) }
                withTimeout(5000) { started.await() }
                val replacement = UUID(0, 9)
                val binding = checkNotNull(auth.purchaseSession())
                assertTrue(auth.confirmGeneration(binding, auth.purchaseHomeAccess.value.epoch, replacement))
                release.countDown()
                refresh.await()

                assertEquals(replacement, auth.homeGeneration.value)
                assertNull(payments.read(month))
                val row = checkNotNull(database.payments().plan(1, 2, month.key))
                assertEquals(1, JSONObject(row.document).getInt("revision"))
            } finally {
                release.countDown()
                auth.rejectSession(token, ErrorCode.AUTH_INVALID_SESSION)
                model.bind(auth.sessionAccess.value, auth.purchaseHomeAccess.value.epoch, auth.homeGeneration.value)
            }
        }

    private suspend fun await(condition: () -> Boolean) = withTimeout(5000) { while (!condition()) delay(10) }

    private suspend fun dependencies(): Triple<AuthRepository, PaymentRepository, PaymentViewModel> {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val store = SessionStore(temporary.root.toPath().resolve("session"), { key }, { key }, { error("Unexpected key removal") })
        assertTrue(store.save(LoginResponse(1, token)))
        assertTrue(store.confirmHome(token, 1, 2))
        val auth = AuthRepository({ _, _ -> AuthApiResult.Unavailable }, { _, _ -> AuthApiResult.Unavailable }, store, { error(it) })
        val binding = checkNotNull(auth.purchaseSession())
        assertTrue(auth.confirmGeneration(binding, auth.purchaseHomeAccess.value.epoch, generation))
        val api = PurchaseApi(client(), auth::storedToken, auth::recheckSession, auth::rejectSession)
        val payments = PaymentRepository(PaymentApi(api), auth, database)
        val purchases =
            PurchaseRepository(
                api,
                RoomPurchaseCache(database, database.purchases(), database.finances(), database.categories()),
                auth::purchaseSession,
                { session, allowed, access -> auth.setOfflineAccess(session, allowed, access) },
                { error(it) },
                auth.purchaseHomeAccess,
                auth.homeGeneration,
                auth::confirmGeneration,
            )
        val model = PaymentViewModel(payments, purchases)
        model.bind(auth.sessionAccess.value, auth.purchaseHomeAccess.value.epoch, generation)
        return Triple(auth, payments, model)
    }

    private fun client() =
        ApiClient("http://local-test.invalid") { uri ->
            val reply = checkNotNull(replies.poll()) { "Unexpected request to ${uri.path}" }
            assertEquals(reply.path, uri.path)
            val request = ByteArrayOutputStream()
            object : HttpURLConnection(uri.toURL()) {
                override fun connect() {
                    if (reply.beforeSend) throw IOException("No connection before sending")
                }

                override fun disconnect() = Unit

                override fun usingProxy() = false

                override fun getOutputStream() = request

                override fun getResponseCode(): Int {
                    reply.onResponse()
                    if (uri.path == "/payments/schedules") requests.add(JSONObject(request.toString()))
                    return reply.status ?: throw IOException("Response lost after sending")
                }

                override fun getContentType() = "application/json"

                override fun getInputStream() = reply.body.byteInputStream()

                override fun getErrorStream() = reply.body.byteInputStream()
            }
        }

    private fun plan(
        revision: Int,
        futureSchedule: String? = null,
    ): Reply {
        val catalog = JSONArray()
        if (futureSchedule != null) {
            catalog.put(
                JSONObject()
                    .put("id", 7)
                    .put("name", futureSchedule)
                    .put("cadence", "yearly")
                    .put("first_on", "2028-02-15")
                    .put("category", "Home"),
            )
        }
        val document =
            JSONObject()
                .put("home_id", 2)
                .put("generation", generation.toString())
                .put("revision", revision)
                .put("digest", revision.toString().padStart(64, '0'))
                .put("today", "2027-01-01")
                .put("schedules", catalog)
                .put("payments", JSONArray())
        return Reply("/payments/plan", 200, document.toString())
    }

    private data class Reply(
        val path: String,
        val status: Int?,
        val body: String = "",
        val beforeSend: Boolean = false,
        val onResponse: () -> Unit = {},
    )
}
