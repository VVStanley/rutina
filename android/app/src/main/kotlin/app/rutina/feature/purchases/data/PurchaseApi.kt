package app.rutina.feature.purchases.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.JSON_TYPE
import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.core.network.readJson
import app.rutina.feature.finance.data.FinanceBalance
import app.rutina.feature.finance.data.FinanceChange
import app.rutina.feature.finance.data.FinanceSync
import app.rutina.feature.finance.data.Income
import app.rutina.feature.finance.data.IncomeMonth
import app.rutina.feature.finance.data.Refund
import app.rutina.feature.finance.data.RefundChange
import app.rutina.feature.finance.data.RefundMonth
import app.rutina.feature.finance.data.body
import app.rutina.feature.finance.data.path
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.UUID

internal data class PurchaseOption(
    val id: Long,
    val name: String,
)

internal data class Purchase(
    val id: Long,
    val name: String,
    val amountKopecks: Long?,
    val purchasedOn: LocalDate?,
    val category: PurchaseOption,
    val recipient: PurchaseOption?,
    val comment: String?,
    val dueOn: LocalDate? = null,
    val refundId: Long? = null,
    val taskId: Long? = null,
    val scheduleId: Long? = null,
) {
    val planned: Boolean get() = purchasedOn == null
}

internal data class PurchaseDetails(
    val purchase: Purchase,
    val version: Long,
    val canDelete: Boolean,
    val generation: UUID? = null,
    val taskName: String? = null,
)

internal data class EditedPurchase(
    val details: PurchaseDetails?,
    val alreadyPurchased: Boolean = false,
)

internal data class PurchaseOptions(
    val accountingStartsOn: LocalDate,
    val today: LocalDate,
    val categories: List<PurchaseOption>,
    val recipients: List<PurchaseOption>,
)

internal data class NewPurchase(
    val name: String,
    val amountKopecks: Long?,
    val purchasedOn: LocalDate?,
    val categoryId: Long,
    val recipientId: Long?,
    val comment: String,
    val categoryGeneration: UUID? = null,
    val dueOn: LocalDate? = null,
    val linkedTask: PurchaseTask? = null,
)

internal data class PurchaseTask(
    val task: PurchaseOption,
    val generation: UUID,
)

internal data class TaskPurchases(
    val target: PurchaseTask,
    val purchases: List<Purchase>,
    val choices: List<PurchaseDetails>,
    val complete: Boolean = true,
    val digest: String? = null,
    val unchanged: Boolean = false,
)

internal data class PurchaseChoices(
    val generation: UUID,
    val choices: List<PurchaseDetails>,
    val nextAfter: Long?,
)

internal data class TaskLinkCursor(
    val taskId: Long,
    val digest: String?,
)

internal data class TaskLinkSnapshot(
    val taskId: Long,
    val taskName: String?,
    val digest: String?,
    val purchases: List<Purchase>,
)

internal data class PurchaseVersion(
    val id: Long,
    val version: Long,
)

internal data class PurchaseLinkChange(
    val target: PurchaseTask,
    val purchases: List<PurchaseVersion>,
    val attach: Boolean,
)

internal data class ConfirmPurchase(
    val amountKopecks: Long,
    val purchasedOn: LocalDate,
)

internal sealed interface PurchaseResult<out T> {
    data class Success<T>(
        val value: T,
    ) : PurchaseResult<T>

    data class Rejected(
        val code: ErrorCode,
        val routeMissing: Boolean = false,
    ) : PurchaseResult<Nothing>

    data object Unavailable : PurchaseResult<Nothing>

    data object Unknown : PurchaseResult<Nothing>
}

internal interface PurchaseRemote {
    suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse>

    suspend fun form(): PurchaseResult<PurchaseOptions>

    suspend fun issueSubmission(): PurchaseResult<UUID>

    suspend fun incomeDetails(
        id: Long,
        generation: UUID,
    ): PurchaseResult<Income> = PurchaseResult.Unavailable

    suspend fun mutateFinance(
        id: UUID,
        change: FinanceChange,
    ): PurchaseResult<Unit> = PurchaseResult.Unavailable

    suspend fun refundDetails(
        purchaseId: Long,
        refundId: Long,
        generation: UUID,
    ): PurchaseResult<Refund> = PurchaseResult.Unavailable

    suspend fun mutateRefund(
        id: UUID,
        change: RefundChange,
    ): PurchaseResult<Long> = PurchaseResult.Unavailable

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<Purchase>

    suspend fun taskPurchases(
        taskId: Long,
        digest: String? = null,
    ): PurchaseResult<TaskPurchases> = PurchaseResult.Unavailable

    suspend fun taskPurchaseChoices(
        taskId: Long,
        after: Long,
    ): PurchaseResult<PurchaseChoices> = PurchaseResult.Unavailable

    suspend fun changeTaskLinks(
        id: UUID,
        change: PurchaseLinkChange,
    ): PurchaseResult<Unit> = PurchaseResult.Unavailable

    suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails>

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
        expectedGeneration: UUID? = null,
    ): PurchaseResult<EditedPurchase>

    suspend fun transition(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        generation: UUID,
        confirmation: ConfirmPurchase?,
    ): PurchaseResult<EditedPurchase> = PurchaseResult.Unavailable

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        expectedGeneration: UUID? = null,
    ): PurchaseResult<Unit>
}

internal class PurchaseApi(
    private val api: ApiClient,
    private val storedToken: suspend () -> String?,
    private val recheckSession: suspend (String) -> Unit,
    private val onRejected: (String, ErrorCode) -> Unit,
) : PurchaseRemote {
    override suspend fun sync(sync: PurchaseSyncRequest): PurchaseResult<PurchaseSyncResponse> =
        request("/purchases/sync", sync.body(), parse = ::parseSync)

    override suspend fun form(): PurchaseResult<PurchaseOptions> = request("/purchases/form", parse = ::parseOptions)

    override suspend fun issueSubmission(): PurchaseResult<UUID> =
        request("/purchases/submissions", JSONObject(), expectedStatus = HttpURLConnection.HTTP_CREATED) {
            val value = it.opt("submission_id") as? String ?: return@request null
            parseUuid(value)
        }

    suspend fun issueCategorySubmission(token: String): PurchaseResult<UUID> =
        request("/purchases/submissions", JSONObject(), HttpURLConnection.HTTP_CREATED, sessionToken = token) {
            (it.opt("submission_id") as? String)?.let(::parseUuid)
        }

    suspend fun mutateCategory(
        token: String,
        id: UUID,
        command: CategoryCommand,
    ): PurchaseResult<Long> = request("/categories/mutations", command.body(id), sessionToken = token) { it.readId("id") }

    override suspend fun incomeDetails(
        id: Long,
        generation: UUID,
    ): PurchaseResult<Income> = request("/finance/incomes/$id?generation=$generation") { parseIncome(it)?.takeIf { item -> item.id == id } }

    override suspend fun mutateFinance(
        id: UUID,
        change: FinanceChange,
    ): PurchaseResult<Unit> {
        val status =
            if (change is FinanceChange.Save && change.income == null) {
                HttpURLConnection.HTTP_CREATED
            } else {
                HttpURLConnection.HTTP_OK
            }
        return request(change.path(), change.body(id), status) {
            val field = if (change is FinanceChange.Opening) "version" else "id"
            it.readId(field)?.let { Unit }
        }
    }

    override suspend fun refundDetails(
        purchaseId: Long,
        refundId: Long,
        generation: UUID,
    ): PurchaseResult<Refund> =
        request("/finance/purchases/$purchaseId/refunds/$refundId?generation=$generation") {
            parseRefund(it)?.takeIf { refund -> refund.id == refundId && refund.purchaseId == purchaseId }
        }

    override suspend fun mutateRefund(
        id: UUID,
        change: RefundChange,
    ): PurchaseResult<Long> =
        request(
            change.path(),
            change.body(id),
            if (change.refundId == null) HttpURLConnection.HTTP_CREATED else HttpURLConnection.HTTP_OK,
        ) { it.readId("id") }

    override suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<Purchase> {
        val body = purchase.body(id).put("category_generation", purchase.categoryGeneration?.toString())
        val target = purchase.linkedTask
        return if (target == null) {
            request("/purchases?include_plans=true", body, parse = ::parsePurchase)
        } else {
            request("/purchases/linked", target.body().put("purchase", body), linkedRoute = true, parse = ::parsePurchase)
        }
    }

    override suspend fun taskPurchases(
        taskId: Long,
        digest: String?,
    ): PurchaseResult<TaskPurchases> {
        val query = digest?.let { "?known_digest=$it" }.orEmpty()
        return request("/purchases/by-task/$taskId$query", linkedRoute = true) { body ->
            val task = body.optJSONObject("task")?.let(::parseOption)?.takeIf { it.id == taskId } ?: return@request null
            val generation = (body.opt("generation") as? String)?.let(::parseUuid) ?: return@request null
            val purchases = body.optJSONArray("purchases")?.readObjects(::parsePurchase) ?: return@request null
            val choices =
                body.optJSONArray("choices")?.readObjects { details ->
                    val id = details.optJSONObject("purchase")?.readId("id") ?: return@readObjects null
                    parseDetails(details, id)?.takeIf { it.generation == generation && it.purchase.taskId == null }
                } ?: return@request null
            if (purchases.any { it.taskId != task.id }) return@request null
            val receivedDigest = if (body.isNull("digest")) null else body.readDigest("digest") ?: return@request null
            val unchanged = body.optBoolean("unchanged")
            if (unchanged && (receivedDigest == null || receivedDigest != digest || purchases.isNotEmpty())) return@request null
            TaskPurchases(PurchaseTask(task, generation), purchases, choices, digest = receivedDigest, unchanged = unchanged)
        }
    }

    override suspend fun taskPurchaseChoices(
        taskId: Long,
        after: Long,
    ): PurchaseResult<PurchaseChoices> =
        request("/purchases/by-task/$taskId/choices?after=$after", linkedRoute = true) { body ->
            val generation = (body.opt("generation") as? String)?.let(::parseUuid) ?: return@request null
            val next = if (body.isNull("next_after")) null else body.readId("next_after") ?: return@request null
            val choices =
                body.optJSONArray("choices")?.readObjects { detail ->
                    val id = detail.optJSONObject("purchase")?.readId("id") ?: return@readObjects null
                    parseDetails(detail, id)?.takeIf { id > after && it.generation == generation && it.purchase.taskId == null }
                } ?: return@request null
            val ids = choices.map { it.purchase.id }
            if (ids.zipWithNext().any { (a, b) -> a >= b } || (next != null && next != ids.lastOrNull())) return@request null
            PurchaseChoices(generation, choices, next)
        }

    override suspend fun changeTaskLinks(
        id: UUID,
        change: PurchaseLinkChange,
    ): PurchaseResult<Unit> {
        val purchases = change.purchases.map { JSONObject().put("id", it.id).put("version", it.version) }
        val body =
            change.target
                .body()
                .put("submission_id", id.toString())
                .put("attach", change.attach)
                .put("purchases", JSONArray(purchases))
        return request("/purchases/task-links", body, linkedRoute = true) { if (it.opt("applied") == true) Unit else null }
    }

    override suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails> =
        request("/purchases/$purchaseId?include_plans=true") { parseDetails(it, purchaseId) }

    override suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
        expectedGeneration: UUID?,
    ): PurchaseResult<EditedPurchase> =
        request(
            "/purchases/$purchaseId/edit?include_plans=true",
            purchase.body(id).put("expected_version", expectedVersion).put("expected_generation", expectedGeneration?.toString()),
        ) { response ->
            when (val details = response.opt("details")) {
                JSONObject.NULL -> EditedPurchase(null)
                is JSONObject -> parseDetails(details, purchaseId)?.let(::EditedPurchase)
                else -> null
            }
        }

    override suspend fun transition(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        generation: UUID,
        confirmation: ConfirmPurchase?,
    ): PurchaseResult<EditedPurchase> {
        val action = if (confirmation == null) "unconfirm" else "confirm"
        val body =
            JSONObject()
                .put("submission_id", id.toString())
                .put("expected_version", expectedVersion)
                .put("expected_generation", generation.toString())
        if (confirmation != null) {
            body
                .put("amount_kopecks", confirmation.amountKopecks)
                .put("purchased_on", confirmation.purchasedOn.toString())
        }
        return request("/purchases/$purchaseId/$action", body) { response ->
            val alreadyPurchased = response.opt("already_purchased") as? Boolean ?: return@request null
            when (val details = response.opt("details")) {
                JSONObject.NULL -> EditedPurchase(null, alreadyPurchased)
                is JSONObject -> parseDetails(details, purchaseId)?.let { EditedPurchase(it, alreadyPurchased) }
                else -> null
            }
        }
    }

    override suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        expectedGeneration: UUID?,
    ): PurchaseResult<Unit> =
        request(
            "/purchases/$purchaseId/delete?include_plans=true",
            JSONObject()
                .put(
                    "submission_id",
                    id.toString(),
                ).put("expected_version", expectedVersion)
                .put("expected_generation", expectedGeneration?.toString()),
        ) { if (it.opt("deleted") == true) Unit else null }

    internal suspend fun <T> request(
        path: String,
        body: JSONObject? = null,
        expectedStatus: Int = HttpURLConnection.HTTP_OK,
        sessionToken: String? = null,
        linkedRoute: Boolean = false,
        parse: (JSONObject) -> T?,
    ): PurchaseResult<T> {
        val token = sessionToken ?: storedToken() ?: return PurchaseResult.Unavailable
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
                        val expectedErrorStatus =
                            error?.let {
                                if (path == "/categories/mutations") categoryMutationStatus(it) else purchaseStatus(it)
                            }
                        if (error != null && status == expectedErrorStatus) {
                            onRejected(token, error)
                            PurchaseResult.Rejected(error)
                        } else if (linkedRoute && status == HttpURLConnection.HTTP_NOT_FOUND &&
                            errorBody?.optString("detail") == "Not Found"
                        ) {
                            PurchaseResult.Rejected(ErrorCode.INVALID_REQUEST, routeMissing = true)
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

private fun PurchaseSyncRequest.body(): JSONObject {
    fun encode(values: List<PurchaseSyncCursor>) =
        values.map { cursor ->
            JSONObject()
                .put("home_id", cursor.homeId)
                .put("month", cursor.month.toString())
                .put("generation", cursor.generation.toString())
                .put("revision", cursor.revision)
        }
    return JSONObject()
        .put("cursors", JSONArray(encode(cursors)))
        .put("income_cursors", incomeCursors?.let { JSONArray(encode(it)) })
        .put("refund_cursors", refundCursors?.let { JSONArray(encode(it)) })
        .put("retained_months", JSONArray(retainedMonths.map(YearMonth::toString)))
        .put("requested_month", requestedMonth?.toString() ?: JSONObject.NULL)
        .put("requested_range", requestedRange?.let { JSONObject().put("first", it.first.toString()).put("last", it.last.toString()) })
        .put("categories", if (includeCategories) JSONObject().put("cursor", categoryCursor?.body()) else null)
        .put("include_plans", true)
        .put(
            "task_links",
            taskLinks.takeIf { it.isNotEmpty() }?.let { links ->
                JSONArray(links.map { JSONObject().put("task_id", it.taskId).put("digest", it.digest) })
            },
        ).put(
            "plans_cursor",
            plansCursor?.let { cursor ->
                JSONObject()
                    .put("home_id", cursor.homeId)
                    .put("generation", cursor.generation.toString())
                    .put("revision", cursor.revision)
            },
        )
}

private fun parseSync(body: JSONObject): PurchaseSyncResponse? {
    val homeId = body.readId("home_id") ?: return null
    val currentMonth = body.readMonth("current_month") ?: return null
    val generation = (body.opt("generation") as? String)?.let(::parseUuid) ?: return null
    val revision = body.readInteger("revision")?.takeIf { it >= 0 } ?: return null
    val stamp = body.opt("refreshed_at") as? String ?: return null
    val refreshedAt =
        try {
            Instant.parse(stamp)
        } catch (_: DateTimeParseException) {
            return null
        }
    val months = body.optJSONArray("months")?.readObjects(::parseSyncMonth) ?: return null
    val plans = body.optJSONObject("plans")?.let(::parseSyncBucket) ?: return null
    if (plans.purchases.any { !it.planned }) return null
    val ids = months.flatMap { it.purchases }.map(Purchase::id) + plans.purchases.map(Purchase::id)
    if (ids.toSet().size != ids.size) return null
    val finances = if (body.has("finances")) body.optJSONObject("finances")?.let(::parseFinance) ?: return null else null
    if (finances != null && YearMonth.from(finances.balance.today) != currentMonth) return null
    val zone =
        if (body.has("time_zone")) {
            val id = body.opt("time_zone") as? String ?: return null
            try {
                ZoneId.of(id).takeIf { YearMonth.from(refreshedAt.atZone(it)) == currentMonth } ?: return null
            } catch (_: DateTimeException) {
                return null
            }
        } else {
            null
        }
    val categories = if (body.has("categories")) body.optJSONObject("categories")?.let(::parseCategorySync) ?: return null else null
    val taskLinks =
        if (body.has("task_links")) {
            body.optJSONArray("task_links")?.readObjects(::parseTaskLinkSnapshot) ?: return null
        } else {
            null
        }
    return PurchaseSyncResponse(
        homeId,
        currentMonth,
        generation,
        revision,
        refreshedAt,
        months,
        plans,
        finances,
        zone,
        categories,
        taskLinks,
    )
}

private val LINK_DIGEST = Regex("[a-f0-9]{64}")

private fun JSONObject.readDigest(key: String): String? = (opt(key) as? String)?.takeIf(LINK_DIGEST::matches)

private fun parseTaskLinkSnapshot(body: JSONObject): TaskLinkSnapshot? {
    val taskId = body.readId("task_id") ?: return null
    val name = if (body.isNull("task_name")) null else body.opt("task_name") as? String ?: return null
    val digest = if (body.isNull("digest")) null else body.readDigest("digest") ?: return null
    val items = body.optJSONArray("purchases")?.readObjects(::parsePurchase) ?: return null
    if ((name == null) != (digest == null) || (name == null && items.isNotEmpty()) ||
        items.any { it.taskId != taskId } || items.map(Purchase::id).distinct().size != items.size
    ) {
        return null
    }
    return TaskLinkSnapshot(taskId, name, digest, items)
}

private fun parseFinance(body: JSONObject): FinanceSync? {
    val opening = body.readInteger("opening_kopecks") ?: return null
    val version = body.readId("opening_version") ?: return null
    val current = (body.opt("current_kopecks") as? String)?.toBigIntegerOrNull() ?: return null
    val start = body.readDate("accounting_starts_on") ?: return null
    val today = body.readDate("today")?.takeIf { it >= start } ?: return null
    val canManage = body.opt("can_manage") as? Boolean ?: return null
    val months = body.optJSONArray("months")?.readObjects(::parseIncomeMonth) ?: return null
    val ids = months.flatMap { it.incomes }.map(Income::id)
    if (ids.size != ids.toSet().size) return null
    val refunds =
        if (body.has("refund_months")) {
            body.optJSONArray("refund_months")?.readObjects(::parseRefundMonth) ?: return null
        } else {
            null
        }
    val refundIds = refunds.orEmpty().flatMap { it.refunds }.map(Refund::id)
    if (refundIds.size != refundIds.toSet().size) return null
    return FinanceSync(FinanceBalance(opening, version, current, start, today, canManage), months, refunds)
}

private fun parseRefundMonth(body: JSONObject): RefundMonth? {
    val month = body.readMonth("month") ?: return null
    val full = body.opt("full") as? Boolean ?: return null
    val refunds = body.optJSONArray("refunds")?.readObjects(::parseRefund) ?: return null
    val removed = body.optJSONArray("removed_ids") ?: return null
    val ids =
        List(removed.length()) { index ->
            val value =
                when (val id = removed.opt(index)) {
                    is Int -> id.toLong()
                    is Long -> id
                    else -> return null
                }
            value.takeIf { it > 0 } ?: return null
        }
    if ((full && ids.isNotEmpty()) || refunds.any { YearMonth.from(it.date) != month || it.id in ids }) return null
    return RefundMonth(month, full, refunds, ids)
}

private fun parseRefund(body: JSONObject): Refund? {
    val id = body.readId("id") ?: return null
    val purchaseId = body.readId("purchase_id") ?: return null
    val name = body.opt("purchase_name") as? String ?: return null
    val purchaseAmount = body.readId("purchase_kopecks") ?: return null
    val purchaseDate = body.readDate("purchased_on") ?: return null
    val category = body.readId("category_id") ?: return null
    val recipient = if (body.isNull("recipient_id")) null else body.readId("recipient_id") ?: return null
    val amount = body.readId("amount_kopecks")?.takeIf { it <= purchaseAmount } ?: return null
    val date = body.readDate("received_on")?.takeIf { it >= purchaseDate } ?: return null
    val version = body.readId("version") ?: return null
    val recipientName = if (body.isNull("recipient_name")) null else body.opt("recipient_name") as? String ?: return null
    return Refund(id, purchaseId, name, purchaseAmount, purchaseDate, category, recipient, amount, date, version, recipientName)
}

private fun parseIncomeMonth(body: JSONObject): IncomeMonth? {
    val month = body.readMonth("month") ?: return null
    val full = body.opt("full") as? Boolean ?: return null
    val incomes = body.optJSONArray("incomes")?.readObjects(::parseIncome) ?: return null
    val removed = body.optJSONArray("removed_ids") ?: return null
    val ids =
        (0 until removed.length()).map { index ->
            val value =
                when (val id = removed.opt(index)) {
                    is Int -> id.toLong()
                    is Long -> id
                    else -> return null
                }
            value.takeIf { it > 0 } ?: return null
        }
    if ((full && ids.isNotEmpty()) || incomes.any { YearMonth.from(it.date) != month || it.id in ids }) return null
    return IncomeMonth(month, full, incomes, ids)
}

private fun parseIncome(body: JSONObject): Income? {
    val id = body.readId("id") ?: return null
    val amount = body.readId("amount_kopecks") ?: return null
    val date = body.readDate("received_on") ?: return null
    val category = body.readId("category_id") ?: return null
    val version = body.readId("version") ?: return null
    val comment = if (body.isNull("comment")) null else body.opt("comment") as? String ?: return null
    return Income(id, amount, date, category, comment, version)
}

private fun parseSyncMonth(body: JSONObject): PurchaseSyncMonth? {
    val month = body.readMonth("month") ?: return null
    val bucket = parseSyncBucket(body) ?: return null
    if (bucket.purchases.any { it.purchasedOn?.let(YearMonth::from) != month }) return null
    return PurchaseSyncMonth(month, bucket.full, bucket.purchases, bucket.removedIds)
}

private fun parseSyncBucket(body: JSONObject): PurchaseSyncPlans? {
    val full = body.opt("full") as? Boolean ?: return null
    val purchases = body.optJSONArray("purchases")?.readObjects(::parsePurchase) ?: return null
    val removed = body.optJSONArray("removed_ids") ?: return null
    val removedIds =
        List(removed.length()) { index ->
            when (val id = removed.opt(index)) {
                is Int -> id.toLong()
                is Long -> id
                else -> return null
            }.takeIf { it > 0 } ?: return null
        }
    val purchaseIds = purchases.map(Purchase::id).toSet()
    if (purchaseIds.size != purchases.size) return null
    if ((full && removedIds.isNotEmpty()) || removedIds.any { it in purchaseIds }) return null
    return PurchaseSyncPlans(full, purchases, removedIds)
}

private fun JSONObject.readMonth(field: String): YearMonth? {
    val value = opt(field) as? String ?: return null
    return try {
        YearMonth.parse(value).takeIf { it.year in 1..9999 && it.toString() == value }
    } catch (_: DateTimeParseException) {
        null
    }
}

private fun parseUuid(value: String): UUID? =
    try {
        UUID.fromString(value).takeIf { id -> id.toString() == value }
    } catch (_: IllegalArgumentException) {
        null
    }

private fun PurchaseTask.body(): JSONObject = JSONObject().put("task_id", task.id).put("generation", generation.toString())

private fun NewPurchase.body(id: UUID): JSONObject =
    JSONObject()
        .put("submission_id", id.toString())
        .put("name", name)
        .put("amount_kopecks", amountKopecks ?: JSONObject.NULL)
        .apply {
            if (purchasedOn == null) {
                put("status", PurchaseStatus.PLANNED.wireName)
                put("due_on", dueOn?.toString() ?: JSONObject.NULL)
            } else {
                put("purchased_on", purchasedOn.toString())
            }
        }.put("category_id", categoryId)
        .put("recipient_id", recipientId ?: JSONObject.NULL)
        .put("comment", comment)

private fun purchaseStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_INVALID_SESSION -> HttpURLConnection.HTTP_UNAUTHORIZED

        ErrorCode.AUTH_INACTIVE_ACCOUNT,
        ErrorCode.AUTH_HOME_FORBIDDEN,
        ErrorCode.PURCHASE_HOME_NOT_CONFIGURED,
        ErrorCode.PURCHASE_DELETE_FORBIDDEN,
        -> HttpURLConnection.HTTP_FORBIDDEN

        ErrorCode.PURCHASE_NOT_FOUND, ErrorCode.INCOME_NOT_FOUND, ErrorCode.TASK_NOT_FOUND -> HttpURLConnection.HTTP_NOT_FOUND

        ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE,
        ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE,
        ErrorCode.PURCHASE_RESULT_UNAVAILABLE,
        ErrorCode.PURCHASE_VERSION_CONFLICT,
        ErrorCode.FINANCE_VERSION_CONFLICT,
        -> HttpURLConnection.HTTP_CONFLICT

        ErrorCode.INVALID_REQUEST, ErrorCode.PURCHASE_DATE_OUT_OF_RANGE -> 422

        else -> null
    }

private fun categoryMutationStatus(code: ErrorCode): Int? =
    when (code) {
        ErrorCode.AUTH_HOME_FORBIDDEN -> HttpURLConnection.HTTP_FORBIDDEN

        ErrorCode.CATEGORY_NOT_FOUND -> HttpURLConnection.HTTP_NOT_FOUND

        ErrorCode.CATEGORY_PARENT_INVALID,
        ErrorCode.CATEGORY_HAS_CHILDREN,
        ErrorCode.CATEGORY_IN_USE,
        ErrorCode.CATEGORY_VERSION_CONFLICT,
        -> HttpURLConnection.HTTP_CONFLICT

        else -> purchaseStatus(code)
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
    val generation = (body.opt("generation") as? String)?.let(::parseUuid) ?: return null
    val taskName = if (body.isNull("task_name")) null else body.opt("task_name") as? String ?: return null
    return PurchaseDetails(purchase, version, canDelete, generation, taskName)
}

private fun parsePurchase(body: JSONObject): Purchase? {
    val id = body.readId("id") ?: return null
    val name = body.opt("name") as? String ?: return null
    val status = PurchaseStatus.entries.find { it.wireName == body.opt("status") } ?: return null
    val amount =
        if (body.opt("amount_kopecks") == JSONObject.NULL) {
            null
        } else {
            body.readInteger("amount_kopecks")?.takeIf { it >= 0 } ?: return null
        }
    val date =
        if (body.opt("purchased_on") == JSONObject.NULL) {
            null
        } else {
            body.readDate("purchased_on") ?: return null
        }
    if (status == PurchaseStatus.PLANNED && date != null) return null
    if (status == PurchaseStatus.PURCHASED && (date == null || amount == null)) return null
    val due = if (body.isNull("due_on")) null else body.readDate("due_on") ?: return null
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
    val refund = if (body.isNull("refund_id")) null else body.readId("refund_id") ?: return null
    if (refund != null && status != PurchaseStatus.PURCHASED) return null
    val task = if (body.isNull("task_id")) null else body.readId("task_id") ?: return null
    val schedule = if (body.isNull("schedule_id")) null else body.readId("schedule_id") ?: return null
    return Purchase(id, name, amount, date, category, recipient, comment, due, refund, task, schedule)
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
