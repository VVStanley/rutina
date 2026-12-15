package app.rutina.feature.calendar.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.PurchaseResult
import app.rutina.feature.purchases.data.PurchaseSnapshot
import app.rutina.feature.tasks.data.CalendarTasks
import app.rutina.feature.tasks.data.TaskRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.YearMonth
import java.util.UUID

internal data class CalendarState(
    val month: YearMonth? = null,
    val tasks: CalendarTasks? = null,
    val purchases: PurchaseSnapshot? = null,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal class CalendarViewModel(
    private val tasks: TaskRepository,
    private val purchases: PurchaseRepository,
) : ViewModel() {
    var state by mutableStateOf(CalendarState())
        private set
    private var loading: Job? = null
    private var loadingGeneration: UUID? = null

    fun clear() {
        loading?.cancel()
        state = CalendarState()
    }

    fun refresh(month: YearMonth) {
        val generation = tasks.replacementGeneration.value
        if (state.month == month && loading?.isActive == true && loadingGeneration == generation) return
        loading?.cancel()
        loadingGeneration = generation
        state = if (state.month == month) state.copy(loading = true) else CalendarState(month = month, loading = true)
        loading =
            viewModelScope.launch {
                val cachedTasks = tasks.readCalendar(month)
                state = state.copy(tasks = cachedTasks)
                var boughtOnline = false
                purchases.refresh(
                    loadCached = true,
                    onCached = { state = state.copy(purchases = it) },
                    requestedMonth = month,
                    onResult = { result ->
                        (result.result as? PurchaseResult.Success)?.value?.let {
                            state = state.copy(purchases = it)
                            boughtOnline = true
                        }
                    },
                )
                val tasksOnline = tasks.refreshCalendar(month)
                state = state.copy(tasks = tasks.readCalendar(month), loading = false, failed = !boughtOnline || !tasksOnline)
            }
    }

    companion object {
        fun factory(
            tasks: TaskRepository,
            purchases: PurchaseRepository,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { CalendarViewModel(tasks, purchases) } }
    }
}
