package app.rutina.feature.home.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
