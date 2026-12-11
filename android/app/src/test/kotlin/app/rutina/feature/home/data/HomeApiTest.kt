package app.rutina.feature.home.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.UUID

class HomeApiTest {
    @Test
    fun ambiguousFailuresKeepCreationUnconfirmedAndPreserveTheRequestId() =
        runTest {
            val draft = FamilyCardDraft(UUID.randomUUID(), "QA", FamilyCardKind.PERSON)
            val payloads = mutableListOf<String>()
            val responses = ArrayDeque(listOf(503 to "database_unavailable", 500 to "internal_error"))
            val client =
                ApiClient("http://unused.invalid") { uri ->
                    val (status, code) = responses.removeFirst()
                    ErrorConnection(uri, status, code, payloads)
                }
            val api = HomeApi(client, { _, _ -> error("Expected an unconfirmed response") }, { error("Unexpected denial") })

            repeat(2) { assertEquals(HomeResult.Unavailable, api.add("token", draft)) }
            assertEquals(2, payloads.size)
            assertEquals(payloads[0], payloads[1])
            assertEquals(draft.requestId.toString(), org.json.JSONObject(payloads[0]).getString("request_id"))
        }

    @Test
    fun familyReadRevokesCachedAccessWhenTheServerConfirmsDenial() =
        runTest {
            val denied = mutableListOf<String>()
            val client =
                ApiClient("http://unused.invalid") { uri ->
                    ErrorConnection(uri, 403, "auth_home_forbidden", mutableListOf())
                }
            val api = HomeApi(client, { _, _ -> }, { denied.add(it) })

            assertEquals(HomeResult.Rejected(ErrorCode.AUTH_HOME_FORBIDDEN), api.family("token"))
            assertEquals(listOf("token"), denied)
        }

    @Test
    fun earlierReportRefreshCannotOverwriteAdditionOrDeletionWhenTheNextReadFails() =
        runBlocking {
            for (adding in listOf(true, false)) {
                val card = CachedFamilyCard(1, 1, 7, "QA", FamilyCardKind.PERSON, false)
                val before = if (adding) emptyList() else listOf(card)
                val after = if (adding) listOf(card) else emptyList()
                val applyingSnapshot = CompletableDeferred<Unit>()
                val finishSnapshot = CompletableDeferred<Unit>()
                val mutationSent = CompletableDeferred<Unit>()
                val cache = FamilyCache(before, applyingSnapshot, finishSnapshot)
                val cardJson = """{"id":7,"name":"QA","kind":"person","has_account":false}"""
                val cardsJson = if (adding) "" else cardJson
                var reads = 0
                val client =
                    ApiClient("http://unused.invalid") { uri ->
                        object : HttpURLConnection(uri.toURL()) {
                            override fun connect() = Unit

                            override fun disconnect() = Unit

                            override fun usingProxy(): Boolean = false

                            override fun getOutputStream() = ByteArrayOutputStream()

                            override fun getResponseCode(): Int =
                                when (requestMethod) {
                                    "GET" -> {
                                        if (++reads > 1) throw IOException("Simulated loss of connection")
                                        HTTP_OK
                                    }

                                    "POST", "DELETE" -> {
                                        mutationSent.complete(Unit)
                                        if (requestMethod == "POST") HTTP_OK else HTTP_NO_CONTENT
                                    }

                                    else -> {
                                        error("Unexpected request")
                                    }
                                }

                            override fun getInputStream(): ByteArrayInputStream {
                                val body = if (requestMethod == "POST") cardJson else """{"cards":[$cardsJson]}"""
                                return ByteArrayInputStream(body.toByteArray())
                            }
                        }
                    }
                val access = MutableStateFlow(PurchaseHomeAccess())
                val session = LocalSession(1, "qa", 1, familyOfflineAllowed = true)
                val repository =
                    HomeRepository(
                        HomeApi(client, { _, _ -> }, {}),
                        { session },
                        cache,
                        access,
                        { _, _, current -> current() },
                        {},
                        { error("Unexpected cache error") },
                    )
                val refresh = async { repository.refreshReportFamily(access.value.epoch) }
                withTimeout(5_000) { applyingSnapshot.await() }
                val mutation =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        if (adding) {
                            repository.add(FamilyCardDraft(UUID.randomUUID(), card.name, FamilyCardKind.PERSON))
                        } else {
                            repository.remove(card.cardId)
                        }
                    }
                val sentEarly = withTimeoutOrNull(300) { mutationSent.await() }
                finishSnapshot.complete(Unit)
                assertNull(sentEarly)
                assertTrue(refresh.await() is HomeResult.Success)
                assertTrue(mutation.await() is HomeResult.Success)
                assertEquals(HomeResult.Unavailable, repository.refreshReportFamily(access.value.epoch))
                assertEquals(after.map { it.toCard() }, repository.cachedFamily())
            }
        }

    private class FamilyCache(
        private var saved: List<CachedFamilyCard>,
        private val applyingSnapshot: CompletableDeferred<Unit>,
        private val finishSnapshot: CompletableDeferred<Unit>,
    ) : HomeCache {
        override suspend fun cards(
            accountId: Long,
            homeId: Long,
        ): List<CachedFamilyCard> = saved

        override suspend fun deleteCards(
            accountId: Long,
            homeId: Long,
        ) {
            applyingSnapshot.complete(Unit)
            finishSnapshot.await()
            saved = emptyList()
        }

        override suspend fun deleteCard(
            accountId: Long,
            homeId: Long,
            cardId: Long,
        ) {
            saved = saved.filterNot { it.cardId == cardId }
        }

        override suspend fun saveCards(cards: List<CachedFamilyCard>) {
            saved = (saved + cards).distinctBy { it.cardId }
        }
    }

    private class ErrorConnection(
        uri: URI,
        private val status: Int,
        private val code: String,
        private val payloads: MutableList<String>,
    ) : HttpURLConnection(uri.toURL()) {
        override fun connect() = Unit

        override fun disconnect() = Unit

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int = status

        override fun getErrorStream() = ByteArrayInputStream("""{"code":"$code"}""".toByteArray())

        override fun getOutputStream() =
            object : ByteArrayOutputStream() {
                override fun close() {
                    payloads.add(toString(Charsets.UTF_8))
                    super.close()
                }
            }
    }
}
