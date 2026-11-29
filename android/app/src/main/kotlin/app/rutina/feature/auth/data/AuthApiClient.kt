package app.rutina.feature.auth.data

import app.rutina.core.network.ApiClient
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.time.Instant
import java.time.format.DateTimeParseException

private const val JSON_TYPE = "application/json"
private const val HTTP_UNPROCESSABLE_CONTENT = 422
private const val HTTP_TOO_MANY_REQUESTS = 429

internal data class LoginResponse(
    val accountId: Long,
    val token: String,
) {
    override fun toString(): String = "LoginResponse(accountId=$accountId)"
}

internal data class SessionResponse(
    val accountId: Long,
    val homeId: Long,
    val role: AccountRole,
    val expiresAt: Instant,
)

internal enum class AuthApiError(
    val status: Int,
    val wireCode: String,
) {
    INVALID_CREDENTIALS(HttpURLConnection.HTTP_UNAUTHORIZED, "auth_invalid_credentials"),
    INVALID_SESSION(HttpURLConnection.HTTP_UNAUTHORIZED, "auth_invalid_session"),
    INACTIVE_ACCOUNT(HttpURLConnection.HTTP_FORBIDDEN, "auth_inactive_account"),
    INVALID_REQUEST(HTTP_UNPROCESSABLE_CONTENT, "invalid_request"),
    RATE_LIMITED(HTTP_TOO_MANY_REQUESTS, "auth_rate_limited"),
    INTERNAL_ERROR(HttpURLConnection.HTTP_INTERNAL_ERROR, "internal_error"),
    DATABASE_UNAVAILABLE(HttpURLConnection.HTTP_UNAVAILABLE, "database_unavailable"),
}

internal sealed interface AuthApiResult<out Data> {
    data class Success<Data>(
        val data: Data,
    ) : AuthApiResult<Data>

    data class Rejected(
        val error: AuthApiError,
    ) : AuthApiResult<Nothing>

    data object Unavailable : AuthApiResult<Nothing>

    data object UnexpectedResponse : AuthApiResult<Nothing>
}

internal class AuthApiClient(
    private val api: ApiClient,
) {
    suspend fun login(
        email: String,
        password: String,
    ): AuthApiResult<LoginResponse> =
        request("/auth/login", ::parseLoginResponse) { connection ->
            val body =
                JSONObject()
                    .put("email", email)
                    .put("password", password)
                    .toString()
                    .toByteArray()
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", JSON_TYPE)
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }

    suspend fun session(token: String): AuthApiResult<SessionResponse> =
        request("/auth/session", ::parseSessionResponse) { connection ->
            connection.setRequestProperty("Authorization", "Bearer $token")
        }

    private suspend fun <Data> request(
        path: String,
        parse: (JSONObject) -> Data?,
        configure: (HttpURLConnection) -> Unit,
    ): AuthApiResult<Data> =
        try {
            api.request(path) { connection ->
                connection.setRequestProperty("Accept", JSON_TYPE)
                configure(connection)
                val status = connection.responseCode
                if (!connection.contentType
                        ?.substringBefore(';')
                        ?.trim()
                        .equals(JSON_TYPE, ignoreCase = true)
                ) {
                    AuthApiResult.UnexpectedResponse
                } else if (status == HttpURLConnection.HTTP_OK) {
                    val data = readJson(connection.inputStream)?.let(parse)
                    if (data == null) AuthApiResult.UnexpectedResponse else AuthApiResult.Success(data)
                } else {
                    val code = readJson(connection.errorStream)?.opt("code") as? String
                    val error = AuthApiError.entries.find { it.status == status && it.wireCode == code }
                    if (error == null) AuthApiResult.UnexpectedResponse else AuthApiResult.Rejected(error)
                }
            }
        } catch (_: IOException) {
            AuthApiResult.Unavailable
        }
}

private fun readJson(stream: InputStream?): JSONObject? {
    val body = stream?.bufferedReader()?.use { it.readText() } ?: return null
    return try {
        val reader = JSONTokener(body)
        val parsed = reader.nextValue() as? JSONObject
        parsed?.takeIf { reader.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

private fun parseLoginResponse(body: JSONObject): LoginResponse? {
    val accountId = body.readId("account_id") ?: return null
    val token = (body.opt("token") as? String)?.takeIf { it.matches(TOKEN_PATTERN) } ?: return null
    return LoginResponse(accountId, token)
}

private fun parseSessionResponse(body: JSONObject): SessionResponse? {
    val accountId = body.readId("account_id") ?: return null
    val homeId = body.readId("home_id") ?: return null
    val role = AccountRole.entries.find { it.wireName == body.opt("role") } ?: return null
    val expiry = body.opt("expires_at") as? String ?: return null
    val expiresAt =
        try {
            Instant.parse(expiry)
        } catch (_: DateTimeParseException) {
            return null
        }
    return SessionResponse(accountId, homeId, role, expiresAt)
}

internal const val TOKEN_LENGTH = 43
internal val TOKEN_PATTERN = Regex("[A-Za-z0-9_-]{$TOKEN_LENGTH}")

private fun JSONObject.readId(field: String): Long? =
    when (val value = opt(field)) {
        is Int -> value.toLong().takeIf { it > 0 }
        is Long -> value.takeIf { it > 0 }
        else -> null
    }
