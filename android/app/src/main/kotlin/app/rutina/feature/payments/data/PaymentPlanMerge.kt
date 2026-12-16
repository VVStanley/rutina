package app.rutina.feature.payments.data

import java.time.LocalDate
import java.time.YearMonth

internal data class DownloadedPaymentPlan(
    val window: PaymentWindow,
    val snapshot: PaymentSnapshot,
) {
    fun contains(payment: Payment): Boolean = window.contains(payment.dueOn) || window.contains(payment.displayDate)
}

internal fun mergePaymentPlans(
    window: PaymentWindow,
    downloaded: List<DownloadedPaymentPlan>,
): PaymentSnapshot? {
    val ordered = downloaded.sortedByDescending { it.snapshot.plan.revision }
    val latest = ordered.firstOrNull() ?: return null
    val covering = ordered.filter { it.snapshot.complete && it.window.first.year == window.first.year }
    val baseline = covering.firstOrNull { it.window.yearly || it.window.key == window.key }
    val months = covering.filterNot { it.window.yearly }
    val firstMonth = months.firstOrNull()
    val fullYearRevision =
        firstMonth?.snapshot?.plan?.revision?.takeIf { revision ->
            window.yearly && months.size == 12 && months.all { it.snapshot.plan.revision == revision }
        }

    val catalog =
        latest.snapshot.plan.schedules
            .orEmpty()
    val relevantSchedules = catalog.filter { it.occursBetween(window.first.atDay(1), window.last) }
    val coveredRevision = baseline?.snapshot?.plan?.revision ?: fullYearRevision
    val coveringCatalog = baseline?.snapshot?.plan?.schedules ?: firstMonth?.snapshot?.plan?.schedules
    val coveringIds = coveringCatalog.orEmpty().map(PaymentSchedule::id).toSet()
    val completeCoverage = coveredRevision != null && relevantSchedules.all { it.id in coveringIds }

    // A newer complete window can disprove a cached occurrence at its previous date.
    // If the due date is outside that window, its new state may still be unknown.
    val processed = mutableSetOf<Pair<Long, YearMonth>>()
    val payments = mutableListOf<Payment>()
    val revisions = mutableMapOf<Pair<Long, YearMonth>, Long>()
    val catalogIds = catalog.map(PaymentSchedule::id).toSet()
    var missingDuePayment = false
    for ((index, source) in ordered.withIndex()) {
        for (payment in source.snapshot.plan.payments
            .orEmpty()) {
            val key = payment.occurrence
            if (payment.scheduleId !in catalogIds || !processed.add(key)) continue
            val superseded =
                (0 until index).any { newerIndex ->
                    val newer = ordered[newerIndex]
                    newer.snapshot.complete && newer.snapshot.plan.revision > source.snapshot.plan.revision && newer.contains(payment)
                }
            if (superseded) {
                if (window.contains(payment.dueOn)) missingDuePayment = true
            } else if (window.contains(payment.dueOn) || window.contains(payment.displayDate)) {
                payments.add(payment)
                revisions[key] = source.snapshot.plan.revision
            }
        }
    }
    val complete = completeCoverage && !missingDuePayment
    return PaymentSnapshot(
        latest.snapshot.plan.copy(payments = payments),
        complete,
        coveredRevision.takeIf { complete },
        revisions,
    )
}

internal val Payment.occurrence: Pair<Long, YearMonth>
    get() = scheduleId to month

internal fun PaymentSchedule.occursBetween(
    first: LocalDate,
    last: LocalDate,
): Boolean {
    var month = YearMonth.from(maxOf(first, firstOn))
    val end = minOf(last, endsOn ?: last)
    while (month.atDay(1) <= end) {
        val due = month.atDay(minOf(firstOn.dayOfMonth, month.lengthOfMonth()))
        if (due >= first && due >= firstOn && due <= end &&
            (cadence == PaymentCadence.MONTHLY || month.month == firstOn.month)
        ) {
            return true
        }
        month = month.plusMonths(1)
    }
    return false
}
