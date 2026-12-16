package app.rutina.feature.payments.data

import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseResult
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class PaymentWindow(
    val month: YearMonth,
    val yearly: Boolean = false,
) {
    val first: YearMonth get() = if (yearly) month.withMonth(1) else month
    val last: LocalDate get() = if (yearly) month.withMonth(12).atEndOfMonth() else month.atEndOfMonth()
    val key: String get() = if (yearly) first.toString() + "/" + last else month.toString()

    fun contains(date: LocalDate): Boolean = date >= first.atDay(1) && date <= last
}

internal data class PaymentSchedule(
    val id: Long,
    val name: String,
    val cadence: PaymentCadence,
    val firstOn: LocalDate,
    val endsOn: LocalDate?,
    val amount: Long?,
    val category: String,
    val recipient: String?,
)

internal data class Payment(
    val scheduleId: Long,
    val month: YearMonth,
    val dueOn: LocalDate,
    val name: String,
    val amount: Long?,
    val category: String,
    val recipient: String?,
    val purchasedOn: LocalDate?,
    val purchaseId: Long?,
    val version: Long,
    val refundId: Long?,
) {
    val displayDate: LocalDate get() = purchasedOn ?: dueOn

    fun overdue(today: LocalDate): Boolean = purchasedOn == null && dueOn < today
}

internal data class ScheduleDraft(
    val name: String,
    val cadence: PaymentCadence,
    val first: LocalDate,
    val ends: LocalDate?,
    val amount: Long?,
    val categoryId: Long,
    val recipientId: Long?,
)

internal data class PayDraft(
    val amount: Long,
    val actualOn: LocalDate,
    val advanceDueOn: LocalDate? = null,
)

internal data class PaymentChange(
    val payment: Payment,
    val generation: UUID,
    val confirmAdvance: Boolean,
    val alreadyPaid: Boolean,
    val document: JSONObject,
)

internal data class PaymentPlan(
    val homeId: Long,
    val generation: UUID,
    val revision: Long,
    val digest: String,
    val today: LocalDate,
    val schedules: List<PaymentSchedule>?,
    val payments: List<Payment>?,
)

internal data class PaymentPayload(
    val plan: PaymentPlan,
    val document: JSONObject,
)

internal class PaymentApi(
    private val purchases: PurchaseApi,
) {
    suspend fun load(
        token: String,
        window: PaymentWindow,
        cached: CachedPaymentPlan?,
    ): PurchaseResult<PaymentPayload> =
        purchases.request(
            "/payments/plan",
            JSONObject()
                .put("first", window.first.toString())
                .put("last", window.last.toString())
                .put("generation", cached?.generation)
                .put("digest", cached?.digest),
            sessionToken = token,
            linkedRoute = true,
        ) { body -> parsePaymentPlan(body)?.let { PaymentPayload(it, body) } }

    suspend fun issue(token: String): PurchaseResult<UUID> =
        purchases.request("/purchases/submissions", JSONObject(), expectedStatus = 201, sessionToken = token) {
            (it.opt("submission_id") as? String)?.let(::parseUuid)
        }

    suspend fun create(
        token: String,
        generation: UUID,
        submission: UUID,
        draft: ScheduleDraft,
    ): PurchaseResult<PaymentSchedule> =
        purchases.request(
            "/payments/schedules",
            JSONObject()
                .put("generation", generation.toString())
                .put("submission_id", submission.toString())
                .put("name", draft.name)
                .put("cadence", draft.cadence.wireName)
                .put("first_on", draft.first.toString())
                .put("ends_on", draft.ends?.toString())
                .put("amount_kopecks", draft.amount)
                .put("category_id", draft.categoryId)
                .put("recipient_id", draft.recipientId),
            201,
            token,
            linkedRoute = true,
            parse = ::parseSchedule,
        )

    suspend fun change(
        token: String,
        generation: UUID,
        submission: UUID,
        payment: Payment,
        value: PayDraft?,
    ): PurchaseResult<PaymentChange> =
        purchases.request(
            "/payments/transition",
            JSONObject()
                .put("generation", generation.toString())
                .put("submission_id", submission.toString())
                .put("version", payment.version)
                .put("schedule_id", payment.scheduleId)
                .put("month", payment.month.toString())
                .put(
                    "confirmation",
                    value?.let {
                        JSONObject()
                            .put("amount_kopecks", it.amount)
                            .put("purchased_on", it.actualOn.toString())
                            .put("advance_due_on", it.advanceDueOn?.toString())
                    },
                ),
            sessionToken = token,
            linkedRoute = true,
        ) { body ->
            val updated = body.optJSONObject("payment")?.let(::parsePayment) ?: return@request null
            if (updated.scheduleId != payment.scheduleId || updated.month != payment.month) return@request null
            PaymentChange(
                updated,
                (body.opt("generation") as? String)?.let(::parseUuid) ?: return@request null,
                body.opt("confirm_advance") as? Boolean ?: return@request null,
                body.opt("already_paid") as? Boolean ?: return@request null,
                body.optJSONObject("payment") ?: return@request null,
            )
        }
}

private val digestPattern = Regex("[a-f0-9]{64}")

internal fun parsePaymentPlan(body: JSONObject): PaymentPlan? {
    val schedules = body.optJSONArray("schedules")?.readItems(::parseSchedule)
    val payments = body.optJSONArray("payments")?.readItems(::parsePayment)
    if ((!body.isNull("schedules") && schedules == null) || (!body.isNull("payments") && payments == null)) return null
    if ((schedules == null) != (payments == null)) return null
    if (schedules != null && payments != null) {
        val ids = schedules.map(PaymentSchedule::id).toSet()
        if (ids.size != schedules.size || payments.any { it.scheduleId !in ids } ||
            payments.distinctBy { it.scheduleId to it.month }.size != payments.size
        ) {
            return null
        }
    }
    return PaymentPlan(
        body.readId("home_id") ?: return null,
        (body.opt("generation") as? String)?.let(::parseUuid) ?: return null,
        body.readInteger("revision")?.takeIf { it >= 0 } ?: return null,
        (body.opt("digest") as? String)?.takeIf(digestPattern::matches) ?: return null,
        body.date("today") ?: return null,
        schedules,
        payments,
    )
}

internal fun PaymentSchedule.document(): JSONObject =
    JSONObject()
        .put("id", id)
        .put("name", name)
        .put("cadence", cadence.wireName)
        .put("first_on", firstOn.toString())
        .put("ends_on", endsOn?.toString())
        .put("amount_kopecks", amount)
        .put("category", category)
        .put("recipient", recipient)

private fun parseSchedule(body: JSONObject): PaymentSchedule? {
    return PaymentSchedule(
        body.readId("id") ?: return null,
        body.text("name") ?: return null,
        PaymentCadence.entries.find { it.wireName == body.opt("cadence") } ?: return null,
        body.date("first_on") ?: return null,
        if (body.isNull("ends_on")) null else body.date("ends_on") ?: return null,
        if (body.isNull("amount_kopecks")) null else body.amount() ?: return null,
        body.text("category") ?: return null,
        if (body.isNull("recipient")) null else body.text("recipient") ?: return null,
    )
}

private fun parsePayment(body: JSONObject): Payment? {
    return Payment(
        body.readId("schedule_id") ?: return null,
        body.date("month")?.takeIf { it.dayOfMonth == 1 }?.let(YearMonth::from) ?: return null,
        body.date("due_on") ?: return null,
        body.text("name") ?: return null,
        if (body.isNull("amount_kopecks")) null else body.amount() ?: return null,
        body.text("category") ?: return null,
        if (body.isNull("recipient")) null else body.text("recipient") ?: return null,
        if (body.isNull("purchased_on")) null else body.date("purchased_on") ?: return null,
        if (body.isNull("purchase_id")) null else body.readId("purchase_id") ?: return null,
        body.readInteger("version")?.takeIf { it >= 0 } ?: return null,
        if (body.isNull("refund_id")) null else body.readId("refund_id") ?: return null,
    )
}

private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }

private fun JSONObject.date(key: String): LocalDate? = text(key)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

private fun JSONObject.amount(): Long? = readInteger("amount_kopecks")?.takeIf { it >= 0 }

private fun parseUuid(input: String): UUID? = runCatching { UUID.fromString(input) }.getOrNull()

private fun <T> JSONArray.readItems(parse: (JSONObject) -> T?): List<T>? =
    List(length()) { parse(optJSONObject(it) ?: return null) ?: return null }
