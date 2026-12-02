package app.rutina.feature.purchases.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

internal data class PurchaseOption(
    val id: Long,
    val name: String,
)

internal data class Purchase(
    val id: Long,
    val name: String,
    val amountKopecks: Long,
    val purchasedOn: LocalDate,
    val category: PurchaseOption,
    val recipient: PurchaseOption?,
    val comment: String?,
)

internal data class PurchaseDetails(
    val purchase: Purchase,
    val version: Long,
    val canDelete: Boolean,
)

internal data class EditedPurchase(
    val details: PurchaseDetails?,
)

internal data class PurchaseOptions(
    val accountingStartsOn: LocalDate,
    val today: LocalDate,
    val categories: List<PurchaseOption>,
    val recipients: List<PurchaseOption>,
)

internal data class NewPurchase(
    val name: String,
    val amountKopecks: Long,
    val purchasedOn: LocalDate,
    val categoryId: Long,
    val recipientId: Long?,
    val comment: String,
)

internal sealed interface PurchaseResult<out T> {
    data class Success<T>(
        val value: T,
    ) : PurchaseResult<T>

    data class Rejected(
        val code: ErrorCode,
    ) : PurchaseResult<Nothing>

    data object Unavailable : PurchaseResult<Nothing>

    data object Unknown : PurchaseResult<Nothing>
}

internal interface PurchaseRemote {
    suspend fun list(): PurchaseResult<List<Purchase>>

    suspend fun form(): PurchaseResult<PurchaseOptions>

    suspend fun issueSubmission(): PurchaseResult<UUID>

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<Purchase>

    suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails>

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<EditedPurchase>

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
    ): PurchaseResult<Unit>
}

internal class PurchaseApi(
    private val api: ApiClient,
    private val storedToken: suspend () -> String?,
    private val recheckSession: suspend (String) -> Unit,
    private val onRejected: (String, ErrorCode) -> Unit,
) : PurchaseRemote {
    override suspend fun list(): PurchaseResult<List<Purchase>> =
        request("/purchases") { it.optJSONArray("purchases")?.readObjects(::parsePurchase) }

    override suspend fun form(): PurchaseResult<PurchaseOptions> = request("/purchases/form", parse = ::parseOptions)

    override suspend fun issueSubmission(): PurchaseResult<UUID> =
        request("/purchases/submissions", JSONObject(), expectedStatus = HttpURLConnection.HTTP_CREATED) {
            val value = it.opt("submission_id") as? String ?: return@request null
            try {
                UUID.fromString(value).takeIf { id -> id.toString() == value }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

    override suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<Purchase> =
        request(
            path = "/purchases",
            body = purchase.body(id),
            parse = ::parsePurchase,
        )

    override suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails> =
        request("/purchases/$purchaseId") { parseDetails(it, purchaseId) }

    override suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<EditedPurchase> =
        request("/purchases/$purchaseId/edit", purchase.body(id).put("expected_version", expectedVersion)) { response ->
            when (val details = response.opt("details")) {
                JSONObject.NULL -> EditedPurchase(null)
                is JSONObject -> parseDetails(details, purchaseId)?.let(::EditedPurchase)
                else -> null
            }
        }

    override suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
    ): PurchaseResult<Unit> =
        request(
            "/purchases/$purchaseId/delete",
            JSONObject().put("submission_id", id.toString()).put("expected_version", expectedVersion),
        ) { if (it.opt("deleted") == true) Unit else null }

    private suspend fun <T> request(
        path: String,
        body: JSONObject? = null,
        expectedStatus: Int = HttpURLConnection.HTTP_OK,
        parse: (JSONObject) -> T?,
    ): PurchaseResult<T> {
        val token = storedToken() ?: return PurchaseResult.Unavailable
        var sendingBody = false
        var recheckUnauthorized = false
        val result =
            try {
                api.request<PurchaseResult<T>>(path) { connection ->
                    connection.setRequestProperty("Accept", JSON_TYPE)
                    connection.setRequestProperty("Authorization", "Bearer $token")
                    if (body != null) {
                        val bytes = body.toString().toByteArray()
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", JSON_TYPE)
                        connection.setFixedLengthStreamingMode(bytes.size)
                        connection.connect()
                        sendingBody = true
                        connection.outputStream.use { it.write(bytes) }
                    }
                    val status = connection.responseCode
                    if (!connection.contentType
                            ?.substringBefore(';')
                            ?.trim()
                            .equals(JSON_TYPE, ignoreCase = true)
                    ) {
                        PurchaseResult.Unknown
                    } else if (status == expectedStatus) {
                        val value = readJson(connection.inputStream)?.let(parse)
                        if (value == null) PurchaseResult.Unknown else PurchaseResult.Success(value)
                    } else {
                        val errorBody = readJson(connection.errorStream)
                        // Some HTTP runtimes hide the 401 body after a streamed POST.
                        recheckUnauthorized = body != null && status == HttpURLConnection.HTTP_UNAUTHORIZED && errorBody == null
                        val code = errorBody?.opt("code")
                        val error = ErrorCode.entries.find { it.wireName == code }
                        if (error != null && status == purchaseStatus(error)) {
                            onRejected(token, error)
                            PurchaseResult.Rejected(error)
                        } else {
                            PurchaseResult.Unknown
                        }
                    }
                }
            } catch (_: IOException) {
                if (sendingBody) PurchaseResult.Unknown else PurchaseResult.Unavailable
            }
        if (recheckUnauthorized) recheckSession(token)
        return result
    }
}

private fun NewPurchase.body(id: UUID): JSONObject =
    JSONObject()
        .put("submission_id", id.toString())
        .put("name", name)
        .put("amount_kopecks", amountKopecks)
        .put("purchased_on", purchasedOn.toString())
        .put("category_id", categoryId)
        .put("recipient_id", recipientId ?: JSONObject.NULL)
        .put("comment", comment)

private fun purchaseStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_INVALID_SESSION -> HttpURLConnection.HTTP_UNAUTHORIZED

        ErrorCode.AUTH_INACTIVE_ACCOUNT,
        ErrorCode.PURCHASE_HOME_NOT_CONFIGURED,
        ErrorCode.PURCHASE_DELETE_FORBIDDEN,
        -> HttpURLConnection.HTTP_FORBIDDEN

        ErrorCode.PURCHASE_NOT_FOUND -> HttpURLConnection.HTTP_NOT_FOUND

        ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE,
        ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE,
        ErrorCode.PURCHASE_RESULT_UNAVAILABLE,
        ErrorCode.PURCHASE_VERSION_CONFLICT,
        -> HttpURLConnection.HTTP_CONFLICT

        ErrorCode.INVALID_REQUEST, ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> 422

        else -> null
    }

private fun parseOption(body: JSONObject): PurchaseOption? {
    val id = body.readId("id") ?: return null
    val name = body.opt("name") as? String ?: return null
    return PurchaseOption(id, name)
}

private fun parseOptions(body: JSONObject): PurchaseOptions? {
    val start = body.readDate("accounting_starts_on") ?: return null
    val today = body.readDate("today") ?: return null
    val categories = body.optJSONArray("categories")?.readObjects(::parseOption) ?: return null
    val recipients = body.optJSONArray("recipients")?.readObjects(::parseOption) ?: return null
    return PurchaseOptions(start, today, categories, recipients)
}

private fun parseDetails(
    body: JSONObject,
    purchaseId: Long,
): PurchaseDetails? {
    val purchase = body.optJSONObject("purchase")?.let(::parsePurchase) ?: return null
    if (purchase.id != purchaseId) return null
    val version = body.readId("version") ?: return null
    val canDelete = body.opt("can_delete") as? Boolean ?: return null
    return PurchaseDetails(purchase, version, canDelete)
}

private fun parsePurchase(body: JSONObject): Purchase? {
    val id = body.readId("id") ?: return null
    val name = body.opt("name") as? String ?: return null
    if (body.opt("status") != PurchaseStatus.PURCHASED.wireName) return null
    val amount = body.readInteger("amount_kopecks")?.takeIf { it >= 0 } ?: return null
    val date = body.readDate("purchased_on") ?: return null
    val category = body.optJSONObject("category")?.let(::parseOption) ?: return null
    val recipient =
        if (body.opt("recipient") == JSONObject.NULL) {
            null
        } else {
            body.optJSONObject("recipient")?.let(::parseOption) ?: return null
        }
    val comment =
        if (body.opt("comment") == JSONObject.NULL) {
            null
        } else {
            body.opt("comment") as? String ?: return null
        }
    return Purchase(id, name, amount, date, category, recipient, comment)
}

private fun JSONObject.readDate(field: String): LocalDate? {
    val value = opt(field) as? String ?: return null
    return try {
        LocalDate.parse(value)
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun <T> JSONArray.readObjects(parse: (JSONObject) -> T?): List<T>? {
    val results = mutableListOf<T>()
    for (index in 0 until length()) {
        results.add(optJSONObject(index)?.let(parse) ?: return null)
    }
    return results
}
