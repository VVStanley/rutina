package app.rutina.feature.auth.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.time.Instant
import java.time.format.DateTimeParseException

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
    val code: ErrorCode,
) {
    INVALID_CREDENTIALS(HttpURLConnection.HTTP_UNAUTHORIZED, ErrorCode.AUTH_INVALID_CREDENTIALS),
    INVALID_SESSION(HttpURLConnection.HTTP_UNAUTHORIZED, ErrorCode.AUTH_INVALID_SESSION),
    INACTIVE_ACCOUNT(HttpURLConnection.HTTP_FORBIDDEN, ErrorCode.AUTH_INACTIVE_ACCOUNT),
    INVALID_REQUEST(HTTP_UNPROCESSABLE_CONTENT, ErrorCode.INVALID_REQUEST),
    RATE_LIMITED(HTTP_TOO_MANY_REQUESTS, ErrorCode.AUTH_RATE_LIMITED),
    INTERNAL_ERROR(HttpURLConnection.HTTP_INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR),
    DATABASE_UNAVAILABLE(HttpURLConnection.HTTP_UNAVAILABLE, ErrorCode.DATABASE_UNAVAILABLE),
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

    suspend fun session(
        token: String,
        onRejected: (String, ErrorCode) -> Unit,
    ): AuthApiResult<SessionResponse> =
        request(
            "/auth/session",
            ::parseSessionResponse,
            allowServerFailure = true,
            onRejected = { onRejected(token, it.code) },
        ) { connection ->
            connection.setRequestProperty("Authorization", "Bearer $token")
        }

    private suspend fun <Data> request(
        path: String,
        parse: (JSONObject) -> Data?,
        allowServerFailure: Boolean = false,
        onRejected: (AuthApiError) -> Unit = {},
        configure: (HttpURLConnection) -> Unit,
    ): AuthApiResult<Data> =
        try {
            api.request(path) { connection ->
                connection.setRequestProperty("Accept", JSON_TYPE)
                configure(connection)
                val status = connection.responseCode
                if (allowServerFailure && status in 500..599) {
                    AuthApiResult.Unavailable
                } else if (!connection.contentType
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
                    classifyAuthError(status, code).also { result ->
                        if (result is AuthApiResult.Rejected) onRejected(result.error)
                    }
                }
            }
        } catch (_: IOException) {
            AuthApiResult.Unavailable
        }
}

internal fun classifyAuthError(
    status: Int,
    wireCode: String?,
): AuthApiResult<Nothing> {
    val error = AuthApiError.entries.find { it.status == status && it.code.wireName == wireCode }
    return if (error == null) AuthApiResult.UnexpectedResponse else AuthApiResult.Rejected(error)
}

private fun parseLoginResponse(body: JSONObject): LoginResponse? =
    validateLoginResponse(body.readInteger("account_id"), body.opt("token") as? String)

internal fun validateLoginResponse(
    accountId: Long?,
    token: String?,
): LoginResponse? {
    if (accountId == null || accountId <= 0 || token == null || !token.matches(TOKEN_PATTERN)) return null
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
