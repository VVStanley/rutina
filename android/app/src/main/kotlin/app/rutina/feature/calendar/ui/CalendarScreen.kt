package app.rutina.feature.calendar.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.rutina.R
import app.rutina.core.ui.formatMonth
import app.rutina.feature.notes.data.Note
import app.rutina.feature.notes.data.NoteList
import app.rutina.feature.notes.ui.noteDate
import app.rutina.feature.payments.data.Payment
import app.rutina.feature.payments.data.PaymentSnapshot
import app.rutina.feature.payments.data.occurrence
import app.rutina.feature.payments.ui.PaymentLoad
import app.rutina.feature.purchases.data.Purchase
import app.rutina.feature.tasks.data.TaskRecord
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.UUID

internal sealed interface DayEntry {
    val date: LocalDate
    val title: String

    data class Task(
        val record: TaskRecord,
        override val date: LocalDate,
    ) : DayEntry {
        override val title get() = record.fields.name
    }

    data class Shopping(
        val record: Purchase,
        override val date: LocalDate,
    ) : DayEntry {
        override val title get() = record.name
    }

    data class Scheduled(
        val record: Payment,
    ) : DayEntry {
        override val date get() = record.displayDate
        override val title get() = record.name
    }

    data class Memo(
        val record: Note,
        override val date: LocalDate,
    ) : DayEntry {
        override val title get() = record.text
    }
}

@Composable
internal fun CalendarScreen(
    selected: LocalDate,
    today: LocalDate,
    zone: ZoneId?,
    generation: UUID?,
    state: CalendarState,
    notes: NoteList?,
    notesLoading: Boolean,
    notesOnline: Boolean,
    paymentLoad: PaymentLoad?,
    changeDate: (LocalDate) -> Unit,
    refresh: () -> Unit,
    openNotes: () -> Unit,
    openSummary: () -> Unit,
    openSchedules: () -> Unit,
    addPurchase: () -> Unit,
    openPayment: (Payment) -> Unit,
    openTask: (TaskRecord, UUID) -> Unit,
    openPurchase: (Purchase, UUID) -> Unit,
    openNote: (Long) -> Unit,
) {
    val month = YearMonth.from(selected)
    val active = state.takeIf { it.month == month }
    val tasks = active?.tasks?.takeIf { it.generation == generation }
    val purchases = active?.purchases?.takeIf { it.position.generation == generation && generation != null }
    val memo = notes?.takeIf { it.generation == generation }
    val paymentPlan = paymentLoad?.takeIf { !it.window.yearly && it.window.month == month }
    val snapshot = paymentPlan?.snapshot?.takeIf { it.plan.generation == generation }
    val purchasePosition = purchases?.position
    val purchasePeriod = purchasePosition?.periods?.find { it.month == month }
    val future = zone != null && month > YearMonth.from(today)
    val purchaseCovered = purchasePosition?.plansRefreshedAt != null && (future || purchasePeriod != null)
    val byDate =
        buildList {
            tasks?.tasks?.forEach { task -> task.fields.plannedOn?.let { add(DayEntry.Task(task, it)) } }
            addAll(
                calendarPurchaseEntries(month, snapshot, purchases?.purchases.orEmpty(), purchasePosition?.revision ?: -1, purchaseCovered),
            )
            memo?.entries?.forEach { note -> note.date?.let { add(DayEntry.Memo(note, it)) } }
        }.filter { YearMonth.from(it.date) == month }.groupBy(DayEntry::date)
    val loading = active == null || active.loading || notesLoading
    val complete = tasks?.complete == true && purchaseCovered && memo != null
    val completePayments = snapshot?.complete == true || paymentPlan?.unsupported == true
    val updated =
        if (complete) {
            listOfNotNull(tasks.updatedAt, purchasePosition.plansRefreshedAt, purchasePeriod?.refreshedAt, memo.refreshedAt).minOrNull()
        } else {
            null
        }
    val entries = byDate[selected].orEmpty()

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.calendar_title), style = MaterialTheme.typography.titleLarge)
        if (updated != null && zone != null) Text(updated.label(zone), style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = openNotes) { Text(stringResource(R.string.notes_title)) }
            TextButton(onClick = refresh, enabled = !loading) { Text(stringResource(R.string.purchase_refresh)) }
        }
        Row {
            TextButton(onClick = openSummary) { Text(stringResource(R.string.payment_summary)) }
            TextButton(onClick = openSchedules) { Text(stringResource(R.string.payment_schedules)) }
        }
        TextButton(onClick = addPurchase) { Text(stringResource(R.string.purchase_add)) }
        if (loading || paymentPlan?.loading == true) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (!loading && (active.failed || !notesOnline)) Text(stringResource(R.string.purchase_refresh_failed))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            val previous = stringResource(R.string.purchase_previous_month)
            val next = stringResource(R.string.purchase_next_month)
            TextButton(
                onClick = { changeDate(selected.minusMonths(1)) },
                enabled = month > YearMonth.of(1, 1),
                modifier = Modifier.semantics { contentDescription = previous },
            ) { Text("‹") }
            Text(month.formatMonth(), style = MaterialTheme.typography.titleMedium)
            TextButton(
                onClick = { changeDate(selected.plusMonths(1)) },
                enabled = month < YearMonth.of(9999, 12),
                modifier = Modifier.semantics { contentDescription = next },
            ) { Text("›") }
        }
        MonthGrid(month, selected, today, byDate.keys, changeDate)
        Text(selected.noteDate(), style = MaterialTheme.typography.titleMedium)
        if (!loading && (!complete || (!completePayments && paymentPlan?.loading != true))) {
            Text(stringResource(R.string.calendar_incomplete))
        }
        if (complete && completePayments && entries.isEmpty()) Text(stringResource(R.string.calendar_empty))
        if (generation != null) {
            entries.forEach { entry ->
                OutlinedCard(
                    onClick = {
                        when (entry) {
                            is DayEntry.Task -> openTask(entry.record, generation)
                            is DayEntry.Shopping -> openPurchase(entry.record, generation)
                            is DayEntry.Memo -> openNote(entry.record.id)
                            is DayEntry.Scheduled -> openPayment(entry.record)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(entry.subtitle(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthGrid(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    occupied: Set<LocalDate>,
    select: (LocalDate) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val offset = month.atDay(1).dayOfWeek.value - 1
    Row(Modifier.fillMaxWidth()) {
        DayOfWeek.entries.forEach { day ->
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(day.getDisplayName(TextStyle.SHORT, locale), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    val cells = List(offset + month.lengthOfMonth()) { index -> (index + 1 - offset).takeIf { it > 0 } }
    cells.chunked(7).forEach { week ->
        Row(Modifier.fillMaxWidth()) {
            repeat(7) { index ->
                val day = week.getOrNull(index)
                if (day == null) {
                    Spacer(Modifier.weight(1f))
                } else {
                    val date = month.atDay(day)
                    DayCell(date, date == selected, date == today, date in occupied, Modifier.weight(1f)) { select(date) }
                }
            }
        }
    }
}

@Composable
private fun DayCell(
    date: LocalDate,
    chosen: Boolean,
    today: Boolean,
    occupied: Boolean,
    modifier: Modifier,
    select: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    val fullDate = date.noteDate()
    val label = if (occupied) stringResource(R.string.calendar_day_with_entries, fullDate) else fullDate
    Column(
        modifier
            .padding(1.dp)
            .heightIn(min = 44.dp)
            .background(if (chosen) colors.primary else Color.Transparent, shape)
            .border(1.dp, if (today) colors.primary else Color.Transparent, shape)
            .clickable(role = Role.Button, onClick = select)
            .semantics {
                contentDescription = label
                selected = chosen
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val color = if (chosen) colors.onPrimary else colors.onSurface
        Text(date.dayOfMonth.toString(), color = color)
        if (occupied) Text("•", color = color, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun DayEntry.subtitle(): String =
    when (this) {
        is DayEntry.Task -> {
            val label = stringResource(if (record.completedOn == null) R.string.calendar_task else R.string.calendar_task_done)
            val time = record.fields.plannedAt
            if (time == null) {
                label
            } else {
                val locale = LocalConfiguration.current.locales[0]
                "$label · ${time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))}"
            }
        }

        is DayEntry.Shopping -> {
            stringResource(if (record.planned) R.string.calendar_purchase_planned else R.string.calendar_purchase_done)
        }

        is DayEntry.Scheduled -> {
            stringResource(if (record.purchasedOn == null) R.string.payment_due else R.string.payment_paid)
        }

        is DayEntry.Memo -> {
            stringResource(R.string.note_title)
        }
    }

@Composable
private fun Instant.label(zone: ZoneId): String {
    val locale = LocalConfiguration.current.locales[0]
    val formatted =
        DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.SHORT)
            .withLocale(locale)
            .withZone(zone)
            .format(this)
    return stringResource(R.string.purchase_updated, formatted)
}

internal fun calendarPurchaseEntries(
    month: YearMonth,
    snapshot: PaymentSnapshot?,
    materialized: List<Purchase>,
    purchaseRevision: Long,
    purchaseCovered: Boolean,
): List<DayEntry> =
    buildList {
        val materializedOccurrences = materialized.mapNotNull(Purchase::scheduleOccurrence).toSet()
        materialized.forEach { purchase ->
            val planRevision = snapshot?.paymentRevisions?.get(purchase.scheduleOccurrence) ?: snapshot?.coverageRevision
            if (purchase.scheduleId != null && planRevision != null && planRevision >= purchaseRevision) return@forEach
            (purchase.purchasedOn ?: purchase.dueOn)?.let { add(DayEntry.Shopping(purchase, it)) }
        }
        snapshot?.plan?.payments.orEmpty().forEach { payment ->
            val purchasesNewer = purchaseRevision > (snapshot?.paymentRevisions?.get(payment.occurrence) ?: -1)
            val hasMatchingPurchase = payment.occurrence in materializedOccurrences
            val missingPaidPurchase =
                purchaseCovered && payment.purchaseId != null && payment.purchasedOn?.let(YearMonth::from) == month
            if (!purchasesNewer || (!hasMatchingPurchase && !missingPaidPurchase)) add(DayEntry.Scheduled(payment))
        }
    }

private val Purchase.scheduleOccurrence: Pair<Long, YearMonth>?
    get() = scheduleId?.let { id -> dueOn?.let { id to YearMonth.from(it) } }
