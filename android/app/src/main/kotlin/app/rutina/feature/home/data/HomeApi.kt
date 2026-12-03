package app.rutina.feature.home.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

internal data class HomeState(
    val timeZone: String?,
    val openingBalanceKopecks: Long?,
    val accountingStartsOn: LocalDate?,
    val canManage: Boolean,
)

internal data class FamilyCard(
    val id: Long,
    val name: String,
    val kind: FamilyCardKind?,
    val hasAccount: Boolean,
)

internal data class FamilyCardDraft(
    val requestId: UUID,
    val name: String,
    val kind: FamilyCardKind,
)

internal sealed interface HomeResult<out T> {
    data class Success<T>(
        val value: T,
    ) : HomeResult<T>

    data class Rejected(
        val code: ErrorCode,
    ) : HomeResult<Nothing>

    data object Unavailable : HomeResult<Nothing>
}

internal class HomeApi(
    private val api: ApiClient,
    private val rejectSession: (String, ErrorCode) -> Unit,
    private val denyOfflineFamily: (String) -> Unit,
) {
    suspend fun state(token: String): HomeResult<HomeState> = request(token, "/home", parse = { it.parseHome() })

    suspend fun setup(
        token: String,
        amount: Long,
    ): HomeResult<HomeState> = request(token, "/home/setup", "PUT", JSONObject().put("opening_balance_kopecks", amount)) { it.parseHome() }

    suspend fun family(token: String): HomeResult<List<FamilyCard>> =
        request(token, "/home/family", onForbidden = { denyOfflineFamily(token) }, parse = { it.parseCards() })

    suspend fun add(
        token: String,
        draft: FamilyCardDraft,
    ): HomeResult<FamilyCard> =
        request(
            token,
            "/home/family",
            "POST",
            JSONObject().put("name", draft.name).put("kind", draft.kind.wireName).put("request_id", draft.requestId.toString()),
        ) { it.parseCard() }

    suspend fun remove(
        token: String,
        id: Long,
    ): HomeResult<Unit> = request(token, "/home/family/$id", "DELETE") { Unit }

    private suspend fun <T> request(
        token: String,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        onForbidden: () -> Unit = {},
        parse: (JSONObject) -> T?,
    ): HomeResult<T> =
        try {
            api.request(path) { connection ->
                connection.requestMethod = method
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Accept", JSON_TYPE)
                if (body != null) {
                    connection.setRequestProperty("Content-Type", JSON_TYPE)
                    connection.doOutput = true
                    connection.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val status = connection.responseCode
                when (status) {
                    HttpURLConnection.HTTP_OK -> {
                        readJson(connection.inputStream)?.let(parse)?.let { HomeResult.Success(it) }
                    }

                    HttpURLConnection.HTTP_NO_CONTENT -> {
                        if (method ==
                            "DELETE"
                        ) {
                            parse(JSONObject())?.let { HomeResult.Success(it) }
                        } else {
                            null
                        }
                    }

                    else -> {
                        val name = readJson(connection.errorStream)?.opt("code") as? String
                        val error = ErrorCode.entries.firstOrNull { it.wireName == name && homeErrorStatus(it) == status }
                        error?.let {
                            if (it == ErrorCode.AUTH_HOME_FORBIDDEN) onForbidden()
                            rejectSession(token, it)
                            HomeResult.Rejected(it)
                        }
                    }
                } ?: HomeResult.Unavailable
            }
        } catch (_: IOException) {
            HomeResult.Unavailable
        }
}

private fun homeErrorStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_INVALID_SESSION -> 401
        ErrorCode.AUTH_INACTIVE_ACCOUNT, ErrorCode.AUTH_HOME_FORBIDDEN -> 403
        ErrorCode.FAMILY_CARD_NOT_FOUND -> 404
        ErrorCode.HOME_TIME_ZONE_MISSING, ErrorCode.FAMILY_CARD_IN_USE, ErrorCode.FAMILY_CARD_SUBMISSION_CONFLICT -> 409
        ErrorCode.INVALID_REQUEST -> 422
        else -> null
    }

private fun JSONObject.parseHome(): HomeState? {
    val timeZone = nullableString("time_zone")
    if (timeZone == null && !isExplicitNull("time_zone")) return null
    val balance = readInteger("opening_balance_kopecks")
    if (balance == null && !isExplicitNull("opening_balance_kopecks")) return null
    val start = nullableString("accounting_starts_on")
    if (start == null && !isExplicitNull("accounting_starts_on")) return null
    if ((balance == null) != (start == null) || (start != null && timeZone == null)) return null
    val date =
        try {
            start?.let(LocalDate::parse)
        } catch (_: DateTimeParseException) {
            return null
        }
    val canManage = opt("can_manage") as? Boolean ?: return null
    return HomeState(timeZone, balance, date, canManage)
}

private fun JSONObject.nullableString(name: String): String? = opt(name) as? String

private fun JSONObject.isExplicitNull(name: String): Boolean = has(name) && isNull(name)

private fun JSONObject.parseCards(): List<FamilyCard>? {
    val cards = optJSONArray("cards") ?: return null
    return (0 until cards.length()).map { cards.optJSONObject(it)?.parseCard() ?: return null }
}

private fun JSONObject.parseCard(): FamilyCard? {
    val id = readId("id") ?: return null
    val name = (opt("name") as? String)?.takeIf { it.isNotBlank() } ?: return null
    val kind = FamilyCardKind.entries.firstOrNull { it.wireName == opt("kind") }
    if (kind == null && !isExplicitNull("kind")) return null
    val hasAccount = opt("has_account") as? Boolean ?: return null
    return FamilyCard(id, name, kind, hasAccount)
}
