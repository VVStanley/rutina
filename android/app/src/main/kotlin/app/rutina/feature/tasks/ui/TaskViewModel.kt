package app.rutina.feature.tasks.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.tasks.data.RelatedTaskTarget
import app.rutina.feature.tasks.data.TaskAction
import app.rutina.feature.tasks.data.TaskChange
import app.rutina.feature.tasks.data.TaskFields
import app.rutina.feature.tasks.data.TaskList
import app.rutina.feature.tasks.data.TaskRecord
import app.rutina.feature.tasks.data.TaskRepository
import app.rutina.feature.tasks.data.TaskResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID

internal enum class TaskNotice {
    REFRESH_FAILED,
    CONNECTION_REQUIRED,
    UNKNOWN_RESULT,
    RESULT_UNAVAILABLE,
    INVALID_FIELDS,
    RECIPIENT_MISSING,
    DATE_INVALID,
    REPEAT_DATE_REQUIRED,
    NEXT_REPEAT_CHANGED,
    REPEAT_UNAVAILABLE,
    ALREADY_COMPLETED,
    CONFLICT,
    GENERATION_CHANGED,
    REMOVED,
    REJECTED,
}

internal data class TaskEditor(
    val draft: TaskFields,
    val original: TaskRecord?,
    val generation: UUID,
)

internal data class TaskComparison(
    val entered: TaskAction,
    val current: TaskRecord,
)

internal data class TaskScreenState(
    val list: TaskList? = null,
    val completed: Boolean = false,
    val month: YearMonth? = null,
    val selected: TaskRecord? = null,
    val editor: TaskEditor? = null,
    val comparison: TaskComparison? = null,
    val previousEntry: TaskAction? = null,
    val conflicted: TaskAction? = null,
    val pending: TaskAction? = null,
    val notice: TaskNotice? = null,
    val online: Boolean = false,
    val loading: Boolean = false,
    val saving: Boolean = false,
)

internal class TaskViewModel(
    private val repository: TaskRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(TaskScreenState())
    val state = mutableState.asStateFlow()
    private var refreshJob: Job? = null
    private var actionJob: Job? = null
    private var relatedJob: Job? = null
    private var relatedTarget: RelatedTaskTarget? = null
    private var zone: ZoneId? = null
    private var startNewOnLoad = false
    private var active = false

    init {
        viewModelScope.launch {
            repository.replacementGeneration.collect { generation ->
                val current = state.value
                if (generation != null && (
                        current.list?.generation?.let { it != generation } == true ||
                            relatedTarget?.generation?.let { it != generation } == true
                    )
                ) {
                    cancelRelated()
                    mutableState.value =
                        current.copy(
                            list = null,
                            selected = null,
                            pending = null,
                            comparison = null,
                            conflicted = null,
                            previousEntry = null,
                            loading = refreshJob?.isActive == true,
                            online = false,
                            notice = if (current.editor != null || current.selected != null) TaskNotice.GENERATION_CHANGED else null,
                        )
                    refresh()
                }
            }
        }
    }

    fun open(
        zone: ZoneId?,
        add: Boolean = false,
    ) {
        this.zone = zone
        active = true
        startNewOnLoad = startNewOnLoad || add
        refresh()
    }

    fun close() {
        cancelRelated()
        refreshJob?.cancel()
        actionJob?.cancel()
        refreshJob = null
        actionJob = null
        startNewOnLoad = false
        active = false
        mutableState.value = TaskScreenState()
    }

    fun refresh() {
        if (!active || refreshJob?.isActive == true || actionJob?.isActive == true || relatedJob?.isActive == true) return
        refreshJob = viewModelScope.launch { refreshCurrent() }
    }

    fun refreshCached() {
        if (active) {
            refresh()
        } else {
            viewModelScope.launch { repository.refreshInBackground() }
        }
    }

    fun selectTab(completed: Boolean) {
        mutableState.value = state.value.copy(completed = completed, notice = null)
        refreshForSelection()
    }

    fun selectMonth(month: YearMonth?) {
        mutableState.value = state.value.copy(month = month, notice = null, list = null)
        refreshForSelection()
    }

    private fun refreshForSelection() {
        cancelRelated()
        refreshJob?.cancel()
        refreshJob = null
        refresh()
    }

    private suspend fun refreshCurrent() {
        val old = state.value
        val date = today()
        val month = old.month.takeIf { old.completed }
        val before = repository.read(month, old.completed)?.takeIf { repository.isCurrentGeneration(it.generation) }
        mutableState.value = state.value.copy(list = before, loading = true)
        val result = repository.refresh(date, month)
        val loaded = repository.read(month, old.completed)?.takeIf { repository.isCurrentGeneration(it.generation) }
        val current = state.value
        val previousGeneration = current.list?.generation ?: before?.generation
        val generationChanged = previousGeneration != null && loaded?.generation != previousGeneration
        val visibleSelection =
            if (generationChanged || loaded == null) {
                null
            } else {
                current.selected?.let { selected ->
                    loaded.pending.firstOrNull { it.id == selected.id } ?: loaded.completed.firstOrNull { it.id == selected.id }
                        ?: selected.takeUnless { anyCoveredLocation(it, loaded, month) }
                }
            }
        mutableState.value =
            current.copy(
                list = loaded,
                selected = visibleSelection,
                comparison = if (generationChanged) null else current.comparison,
                conflicted = if (generationChanged) null else current.conflicted,
                pending = if (generationChanged) null else current.pending,
                loading = false,
                online = result is TaskResult.Success && loaded != null,
                notice =
                    when {
                        generationChanged && (current.selected != null || current.editor != null) -> TaskNotice.GENERATION_CHANGED
                        result !is TaskResult.Success && current.notice == null -> TaskNotice.REFRESH_FAILED
                        result is TaskResult.Success && current.notice == TaskNotice.REFRESH_FAILED -> null
                        else -> current.notice
                    },
            )
        if (startNewOnLoad && result is TaskResult.Success) {
            startNewOnLoad = false
            startNew()
        }
    }

    fun startNew() {
        val current = state.value
        val generation = current.list?.generation ?: return
        if (!current.online || current.saving) return
        mutableState.value = current.copy(editor = TaskEditor(TaskFields(""), null, generation), notice = null)
    }

    fun openDetails(task: TaskRecord) {
        val current = state.value
        val list = current.list ?: return
        if (!repository.isCurrentGeneration(list.generation) || (task !in list.pending && task !in list.completed)) return
        cancelRelated()
        mutableState.value = current.copy(selected = task, notice = null, loading = refreshJob?.isActive == true)
    }

    fun openCalendar(
        target: RelatedTaskTarget,
        zone: ZoneId,
    ) {
        this.zone = zone
        active = true
        mutableState.value =
            TaskScreenState(
                list = TaskList(target.generation, zone, emptyList(), emptyList(), false, java.time.Instant.now()),
            )
        openRelated(target)
    }

    fun openRelated(target: RelatedTaskTarget) {
        if (!active || actionJob?.isActive == true) return
        if (state.value.list?.generation != target.generation || !repository.isCurrentGeneration(target.generation)) {
            mutableState.value = state.value.copy(notice = TaskNotice.GENERATION_CHANGED)
            return
        }
        cancelRelated()
        refreshJob?.cancel()
        relatedTarget = target
        val session = repository.sessionAccess.value
        val epoch = repository.homeAccess.value.epoch

        fun currentRoute(): Boolean =
            relatedTarget === target && repository.isCurrentGeneration(target.generation) &&
                repository.sessionAccess.value === session && repository.homeAccess.value.epoch === epoch &&
                !repository.homeAccess.value.blocked

        mutableState.value = state.value.copy(selected = null, editor = null, loading = true, notice = null)
        relatedJob =
            viewModelScope.launch {
                repository.relatedDetails(target, today(), onCached = { cached ->
                    if (currentRoute()) mutableState.value = state.value.copy(selected = cached)
                }) { result ->
                    if (!currentRoute()) return@relatedDetails
                    mutableState.value =
                        state.value.copy(
                            selected = result.record,
                            online = result.online,
                            loading = false,
                            notice =
                                when {
                                    result.removed -> TaskNotice.REMOVED
                                    result.online -> null
                                    else -> TaskNotice.REFRESH_FAILED
                                },
                        )
                }
            }
    }

    private fun cancelRelated() {
        relatedJob?.cancel()
        relatedJob = null
        relatedTarget = null
    }

    fun startEdit() {
        val current = state.value
        val record = current.selected ?: return
        val generation = current.list?.generation ?: return
        if (!current.online || current.saving) return
        mutableState.value = current.copy(editor = TaskEditor(record.fields, record, generation), notice = null)
    }

    fun changeDraft(draft: TaskFields) {
        val current = state.value
        val editor = current.editor ?: return
        if (current.saving || current.pending != null) return
        mutableState.value =
            current.copy(
                editor = editor.copy(draft = draft),
                notice = current.notice.takeIf { it == TaskNotice.REMOVED || it == TaskNotice.RESULT_UNAVAILABLE },
            )
    }

    fun save() {
        val current = state.value
        val editor = current.editor ?: return
        if (current.notice == TaskNotice.REMOVED || current.notice == TaskNotice.RESULT_UNAVAILABLE) return
        val fields = editor.draft.copy(name = editor.draft.name.trim())
        if (fields.repeat != null && fields.plannedOn == null) {
            mutableState.value = state.value.copy(notice = TaskNotice.REPEAT_DATE_REQUIRED)
            return
        }
        if (fields.name.isBlank()) {
            mutableState.value = state.value.copy(notice = TaskNotice.INVALID_FIELDS)
            return
        }
        submit(TaskAction(editor.generation, editor.original, TaskChange.Save(fields)))
    }

    fun copyToNew() {
        val current = state.value
        val editor = current.editor ?: return
        val generation = current.list?.generation ?: return
        if (!current.online || current.saving || current.loading) return
        mutableState.value = current.copy(editor = TaskEditor(editor.draft, null, generation), selected = null, notice = null)
    }

    fun complete(date: LocalDate) = changeSelected(TaskChange.Mark(true, date))

    fun uncomplete() = changeSelected(TaskChange.Mark(false, null))

    fun delete() = changeSelected(TaskChange.Delete)

    private fun changeSelected(change: TaskChange) {
        val current = state.value
        val record = current.selected ?: return
        val generation = current.list?.generation ?: return
        submit(TaskAction(generation, record, change))
    }

    fun retry() {
        val action = state.value.pending ?: return
        submit(action)
    }

    private fun submit(action: TaskAction) {
        val current = state.value
        if (current.saving || current.loading || current.conflicted != null) return
        if (current.list?.generation != action.generation) {
            mutableState.value = current.copy(notice = TaskNotice.GENERATION_CHANGED)
            return
        }
        if (!current.online && action.submission == null) {
            mutableState.value = current.copy(notice = TaskNotice.CONNECTION_REQUIRED)
            return
        }
        mutableState.value = current.copy(saving = true, notice = null)
        actionJob =
            viewModelScope.launch {
                val submission =
                    action.submission ?: when (val issued = repository.issue()) {
                        is TaskResult.Success -> {
                            issued.value
                        }

                        else -> {
                            mutableState.value = state.value.copy(saving = false, notice = TaskNotice.CONNECTION_REQUIRED)
                            return@launch
                        }
                    }
                val attempted = action.copy(submission = submission)
                val result = repository.mutate(attempted, submission)
                if (!repository.isCurrentGeneration(action.generation)) {
                    mutableState.value = state.value.copy(saving = false, notice = TaskNotice.GENERATION_CHANGED)
                    refreshCurrent()
                    return@launch
                }
                when (result) {
                    is TaskResult.Success -> {
                        mutableState.value =
                            state.value.copy(
                                saving = false,
                                editor = null,
                                selected = null,
                                pending = null,
                                comparison = null,
                                conflicted = null,
                                previousEntry = null,
                                notice = TaskNotice.ALREADY_COMPLETED.takeIf { result.value.alreadyCompleted },
                            )
                        refreshCurrent()
                    }

                    is TaskResult.Rejected -> {
                        onRejected(attempted, result.code)
                    }

                    TaskResult.RepeatUnavailable -> {
                        mutableState.value = state.value.copy(saving = false, notice = TaskNotice.REPEAT_UNAVAILABLE)
                    }

                    TaskResult.Unavailable, TaskResult.Unknown -> {
                        val unknown = result == TaskResult.Unknown || action.submission != null
                        mutableState.value =
                            state.value.copy(
                                saving = false,
                                pending = attempted.takeIf { unknown },
                                notice = if (unknown) TaskNotice.UNKNOWN_RESULT else TaskNotice.CONNECTION_REQUIRED,
                            )
                    }
                }
            }
    }

    private suspend fun onRejected(
        action: TaskAction,
        code: ErrorCode,
    ) {
        val notice =
            when (code) {
                ErrorCode.TASK_VERSION_CONFLICT -> TaskNotice.CONFLICT
                ErrorCode.TASK_NOT_FOUND -> TaskNotice.REMOVED
                ErrorCode.TASK_RECIPIENT_UNAVAILABLE -> TaskNotice.RECIPIENT_MISSING
                ErrorCode.TASK_DATE_OUT_OF_RANGE -> TaskNotice.DATE_INVALID
                ErrorCode.TASK_NEXT_REPEAT_CHANGED -> TaskNotice.NEXT_REPEAT_CHANGED
                ErrorCode.INVALID_REQUEST -> TaskNotice.INVALID_FIELDS
                ErrorCode.DATABASE_UNAVAILABLE -> TaskNotice.UNKNOWN_RESULT
                ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> TaskNotice.RESULT_UNAVAILABLE
                else -> TaskNotice.REJECTED
            }
        val current = state.value
        mutableState.value =
            current.copy(
                notice = notice,
                pending = action.takeIf { notice == TaskNotice.UNKNOWN_RESULT },
                saving = false,
                conflicted = action.takeIf { notice == TaskNotice.CONFLICT && it.record != null },
            )
        if ((notice == TaskNotice.CONFLICT && action.record == null) || notice == TaskNotice.REMOVED ||
            notice == TaskNotice.RESULT_UNAVAILABLE
        ) {
            refreshCurrent()
        }
    }

    fun viewLatest() {
        val action = state.value.conflicted ?: return
        val record = action.record ?: return
        if (state.value.saving || state.value.loading) return
        mutableState.value = state.value.copy(saving = true)
        actionJob =
            viewModelScope.launch {
                val result = repository.details(record.id, action.generation)
                if (!repository.isCurrentGeneration(action.generation)) {
                    mutableState.value = state.value.copy(saving = false, notice = TaskNotice.GENERATION_CHANGED)
                    refreshCurrent()
                    return@launch
                }
                when (result) {
                    is TaskResult.Success -> {
                        mutableState.value =
                            state.value.copy(
                                comparison = TaskComparison(action, result.value),
                                saving = false,
                                notice = null,
                            )
                    }

                    is TaskResult.Rejected -> {
                        onRejected(action, result.code)
                    }

                    else -> {
                        mutableState.value = state.value.copy(saving = false, notice = TaskNotice.CONNECTION_REQUIRED)
                    }
                }
                if (state.value.notice == TaskNotice.CONFLICT && state.value.comparison == null) refreshCurrent()
            }
    }

    fun resolveConflict(edit: Boolean) {
        val current = state.value
        val comparison = current.comparison ?: return
        val latest = comparison.current
        val generation = comparison.entered.generation
        mutableState.value =
            current.copy(
                comparison = null,
                conflicted = null,
                selected = latest,
                pending = null,
                previousEntry = comparison.entered.takeIf { edit },
                editor =
                    if (edit && comparison.entered.change is TaskChange.Save) {
                        TaskEditor(latest.fields, latest, generation)
                    } else {
                        null
                    },
                notice = null,
            )
    }

    fun closeLayer(): Boolean {
        val current = state.value
        if (current.saving) return true
        if (relatedJob?.isActive == true) {
            cancelRelated()
            mutableState.value = current.copy(selected = null, loading = false)
            return true
        }
        if (current.pending != null || current.conflicted != null || current.editor != null || current.selected != null) {
            mutableState.value =
                current.copy(
                    editor = null,
                    selected = current.selected.takeIf { current.editor != null },
                    notice = null,
                    comparison = null,
                    pending = null,
                    conflicted = null,
                    previousEntry = null,
                )
            if (current.pending != null || current.conflicted != null) refresh()
            return true
        }
        return false
    }

    fun today(): LocalDate = (zone ?: state.value.list?.homeZone)?.let { LocalDate.now(it) } ?: LocalDate.now()

    private fun anyCoveredLocation(
        record: TaskRecord,
        list: TaskList,
        archive: YearMonth?,
    ): Boolean {
        val date = record.completedOn ?: return true
        val month = YearMonth.from(date)
        val now = YearMonth.from(today())
        return list.completedCovered && (month == archive || (archive == null && month in now.minusMonths(2)..now))
    }

    companion object {
        fun factory(repository: TaskRepository): ViewModelProvider.Factory =
            viewModelFactory {
                initializer { TaskViewModel(repository) }
            }
    }
}
