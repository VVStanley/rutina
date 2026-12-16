package app.rutina.feature.payments.data

import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.room.withTransaction
import app.rutina.app.RutinaDatabase
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.PurchaseResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal data class PaymentSnapshot(
    val plan: PaymentPlan,
    val complete: Boolean,
)

internal class PaymentRepository(
    private val api: PaymentApi,
    private val auth: AuthRepository,
    private val database: RutinaDatabase,
) {
    private val cache = database.payments()
    private val exchange = Mutex()

    private data class Access(
        val binding: LocalSession,
        val epoch: PurchaseAccessEpoch,
        val session: SessionAccess,
        val token: String,
        val account: Long,
        val home: Long,
    ) {
        val digest: String =
            MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private suspend fun access(): Access? {
        val home = auth.purchaseHomeAccess.value
        val session = auth.sessionAccess.value
        val binding = auth.purchaseSession() ?: return null
        if (home.blocked || session.rejection != null) return null
        return Access(
            binding,
            home.epoch,
            session,
            binding.token ?: return null,
            binding.accountId ?: return null,
            binding.homeId ?: return null,
        ).takeIf(::current)
    }

    private fun current(access: Access): Boolean =
        auth.sessionAccess.value === access.session && auth.sessionAccess.value.rejection == null &&
            !auth.purchaseHomeAccess.value.blocked && auth.purchaseHomeAccess.value.epoch === access.epoch

    private fun valid(
        access: Access,
        row: CachedPaymentPlan,
    ): Boolean = row.accessDigest == access.digest && row.generation == auth.homeGeneration.value?.toString()

    private fun decode(row: CachedPaymentPlan): PaymentSnapshot? =
        try {
            parsePaymentPlan(JSONObject(row.document))?.let { plan ->
                if (plan.schedules == null || plan.payments == null) null else PaymentSnapshot(plan, row.complete)
            }
        } catch (_: JSONException) {
            null
        }

    suspend fun read(window: PaymentWindow): PaymentSnapshot? =
        stored(null) {
            val access = access() ?: return@stored null
            val exact = cache.plan(access.account, access.home, window.key)?.takeIf { valid(access, it) }?.let(::decode)
            val result =
                exact?.takeIf { it.complete }
                    ?: readFromOtherWindows(access, window)
                    ?: exact
            result?.takeIf { current(access) && it.plan.generation == auth.homeGeneration.value }
        }

    private suspend fun readFromOtherWindows(
        access: Access,
        window: PaymentWindow,
    ): PaymentSnapshot? {
        if (!window.yearly) {
            val row =
                cache
                    .plan(access.account, access.home, PaymentWindow(window.month, true).key)
                    ?.takeIf { valid(access, it) && it.complete } ?: return null
            val snapshot = decode(row) ?: return null
            val payments =
                snapshot.plan.payments
                    .orEmpty()
                    .filter { window.contains(it.dueOn) || window.contains(it.displayDate) }
            return snapshot.copy(plan = snapshot.plan.copy(payments = payments))
        }
        val snapshots =
            database.withTransaction {
                (1..12).mapNotNull { month ->
                    val key = PaymentWindow(window.month.withMonth(month)).key
                    cache.plan(access.account, access.home, key)?.takeIf { valid(access, it) }?.let(::decode)
                }
            }
        val latest = snapshots.maxByOrNull { it.plan.revision } ?: return null
        val schedules = snapshots.flatMap { it.plan.schedules.orEmpty() }.distinctBy(PaymentSchedule::id)
        val payments =
            snapshots
                .flatMap { it.plan.payments.orEmpty() }
                .groupBy { it.scheduleId to it.month }
                .values
                .mapNotNull { entries -> entries.maxByOrNull(Payment::version) }
        return PaymentSnapshot(
            latest.plan.copy(schedules = schedules, payments = payments),
            snapshots.size == 12 && snapshots.all { it.complete && it.plan.revision == latest.plan.revision },
        )
    }

    suspend fun refresh(window: PaymentWindow): PurchaseResult<PaymentSnapshot> =
        exchange.withLock { stored(PurchaseResult.Unavailable) { refreshLocked(window) } }

    private suspend fun refreshLocked(window: PaymentWindow): PurchaseResult<PaymentSnapshot> {
        val access = access() ?: return PurchaseResult.Unavailable
        val row = cache.plan(access.account, access.home, window.key)?.takeIf { valid(access, it) }
        val old = row?.takeIf { decode(it) != null }
        val response = api.load(access.token, window, old)
        if (response !is PurchaseResult.Success) return failure(response)
        val payload = response.value
        val plan = payload.plan
        if (plan.homeId != access.home || !current(access) ||
            !auth.confirmGeneration(access.binding, access.epoch, plan.generation)
        ) {
            return PurchaseResult.Unavailable
        }
        val document =
            if (plan.payments != null) {
                payload.document
            } else {
                if (old == null || old.digest != plan.digest || old.generation != plan.generation.toString()) {
                    return PurchaseResult.Unknown
                }
                JSONObject(old.document).put("today", plan.today.toString()).put("revision", plan.revision)
            }
        val updated =
            CachedPaymentPlan(
                access.account,
                access.home,
                window.key,
                window.first.atDay(1).toString(),
                window.last.toString(),
                plan.generation.toString(),
                access.digest,
                plan.digest,
                true,
                document.toString(),
                System.currentTimeMillis(),
            )
        database.withTransaction {
            cache.removeOtherGenerations(access.account, access.home, updated.generation)
            cache.write(updated)
        }
        val snapshot = decode(updated) ?: return PurchaseResult.Unknown
        return if (current(access) && auth.homeGeneration.value == plan.generation) {
            PurchaseResult.Success(snapshot)
        } else {
            PurchaseResult.Unavailable
        }
    }

    suspend fun refreshInBackground(): Boolean =
        exchange.withLock {
            stored(false) {
                val access = access() ?: return@stored false
                val retained =
                    cache
                        .plans(access.account, access.home)
                        .filter { valid(access, it) }
                        .minByOrNull(CachedPaymentPlan::refreshedAt) ?: return@stored false
                val window = PaymentWindow(YearMonth.from(LocalDate.parse(retained.first)), retained.period.contains('/'))
                val result = refreshLocked(window)
                result == PurchaseResult.Unavailable || result == PurchaseResult.Unknown
            }
        }

    suspend fun issue(generation: UUID): PurchaseResult<UUID> {
        val access = access() ?: return PurchaseResult.Unavailable
        if (generation != auth.homeGeneration.value) return PurchaseResult.Unavailable
        val result = api.issue(access.token)
        return if (current(access) && generation == auth.homeGeneration.value) result else PurchaseResult.Unavailable
    }

    suspend fun create(
        generation: UUID,
        submission: UUID,
        draft: ScheduleDraft,
    ): PurchaseResult<PaymentSchedule> =
        exchange.withLock {
            val access = access() ?: return@withLock PurchaseResult.Unavailable
            if (generation != auth.homeGeneration.value) return@withLock PurchaseResult.Unavailable
            val result = api.create(access.token, generation, submission, draft)
            if (!current(access) || generation != auth.homeGeneration.value) return@withLock PurchaseResult.Unavailable
            if (result is PurchaseResult.Success) {
                stored(Unit) {
                    database.withTransaction {
                        cache.plans(access.account, access.home).filter { valid(access, it) }.forEach { row ->
                            val first = LocalDate.parse(row.first)
                            val last = LocalDate.parse(row.last)
                            if (draft.first <= last && (draft.ends == null || draft.ends >= first)) {
                                cache.write(row.copy(digest = null, complete = false))
                            }
                        }
                    }
                }
            }
            result
        }

    suspend fun change(
        generation: UUID,
        submission: UUID,
        payment: Payment,
        draft: PayDraft?,
    ): PurchaseResult<PaymentChange> =
        exchange.withLock {
            val access = access() ?: return@withLock PurchaseResult.Unavailable
            if (generation != auth.homeGeneration.value) return@withLock PurchaseResult.Unavailable
            val result = api.change(access.token, generation, submission, payment, draft)
            if (!current(access) || generation != auth.homeGeneration.value) return@withLock PurchaseResult.Unavailable
            if (result is PurchaseResult.Success) {
                if (result.value.generation != generation) return@withLock PurchaseResult.Unknown
                if (!result.value.confirmAdvance) stored(Unit) { replacePayment(access, result.value) }
            }
            result
        }

    private suspend fun replacePayment(
        access: Access,
        result: PaymentChange,
    ) = database.withTransaction {
        for (row in cache.plans(access.account, access.home).filter { valid(access, it) }) {
            val first = LocalDate.parse(row.first)
            val last = LocalDate.parse(row.last)
            val payment = result.payment
            val document = JSONObject(row.document)
            val items = document.optJSONArray("payments") ?: continue
            val hasSchedule =
                decode(row)
                    ?.plan
                    ?.schedules
                    .orEmpty()
                    .any { it.id == payment.scheduleId }
            if (!hasSchedule) continue
            val updated = JSONArray()
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                if (item.readPaymentKey() != (payment.scheduleId to payment.month.atDay(1).toString())) updated.put(item)
            }
            if (payment.dueOn in first..last || payment.displayDate in first..last) updated.put(result.document)
            if (updated.toString() != items.toString()) {
                cache.write(row.copy(digest = null, document = document.put("payments", updated).toString()))
            }
        }
    }

    private suspend fun <T> stored(
        fallback: T,
        call: suspend () -> T,
    ): T =
        try {
            call()
        } catch (_: SQLiteException) {
            Log.e("RutinaPayments", "Payment cache unavailable")
            fallback
        }
}

private fun JSONObject.readPaymentKey(): Pair<Long, String> = getLong("schedule_id") to getString("month")

private fun failure(input: PurchaseResult<PaymentPayload>): PurchaseResult<Nothing> =
    when (input) {
        is PurchaseResult.Rejected -> input
        PurchaseResult.Unavailable -> PurchaseResult.Unavailable
        PurchaseResult.Unknown, is PurchaseResult.Success -> PurchaseResult.Unknown
    }
