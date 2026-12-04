package app.rutina.feature.purchases.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCommand
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.CategoryRepository
import app.rutina.feature.purchases.data.PurchaseResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

internal data class CategoryDraft(
    val name: String = "",
    val parentId: Long? = null,
    val original: CategoryEntry? = null,
    val generation: UUID? = null,
    val previousInput: String? = null,
)

internal data class CategoryPending(
    val id: UUID,
    val command: CategoryCommand,
)

internal data class CategoryState(
    val open: Boolean = false,
    val catalog: CategoryCatalog? = null,
    val selected: Long? = null,
    val draft: CategoryDraft? = null,
    val confirmation: CategoryCommand.Change? = null,
    val pending: CategoryPending? = null,
    val busy: Boolean = false,
    val online: Boolean = false,
    val error: ErrorCode? = null,
    val resultUnavailable: Boolean = false,
    val draftIssue: ErrorCode? = null,
    val savedAwaitingRefresh: Boolean = false,
) {
    val entries: List<CategoryEntry> get() = catalog?.entries.orEmpty()
    val current: CategoryEntry? get() = entries.find { it.id == selected }
    val editable: Boolean get() = online && !busy && pending == null
}

internal class CategoryViewModel(
    private val repository: CategoryRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(CategoryState())
    val state: StateFlow<CategoryState> = mutableState.asStateFlow()
    private var work: Job? = null

    fun invalidate() {
        work?.cancel()
        mutableState.value = CategoryState()
    }

    fun open() {
        mutableState.value = state.value.copy(open = true, error = null, resultUnavailable = false)
        refresh()
    }

    fun refresh() =
        runBusy {
            if (state.value.catalog == null) mutableState.value = state.value.copy(catalog = repository.cached())
            load()
        }

    fun back() {
        val current = state.value
        if (current.busy) return
        mutableState.value =
            when {
                current.draft != null || current.confirmation != null || current.pending != null -> {
                    current.copy(
                        draft = null,
                        confirmation = null,
                        pending = null,
                        error = null,
                        resultUnavailable = false,
                        draftIssue = null,
                    )
                }

                current.selected != null -> {
                    current.copy(selected = null, error = null, resultUnavailable = false, draftIssue = null)
                }

                else -> {
                    current.copy(open = false, savedAwaitingRefresh = false)
                }
            }
        if (current.pending != null) refresh()
    }

    fun select(id: Long) {
        mutableState.value = state.value.copy(selected = id, error = null, resultUnavailable = false, draftIssue = null)
    }

    fun add(parentId: Long?) {
        if (!state.value.editable) return
        mutableState.value =
            state.value.copy(draft = CategoryDraft(parentId = parentId), error = null, resultUnavailable = false, draftIssue = null)
    }

    fun rename(entry: CategoryEntry) {
        val current = state.value
        val generation = current.catalog?.cursor?.generation ?: return
        if (!current.editable) return
        mutableState.value =
            current.copy(
                draft = CategoryDraft(entry.name, entry.parentId, entry, generation),
                error = null,
                resultUnavailable = false,
                draftIssue = null,
            )
    }

    fun edit(name: String) {
        val current = state.value
        val draft = current.draft ?: return
        if (!current.busy && current.pending == null) mutableState.value = current.copy(draft = draft.copy(name = name))
    }

    fun rebase(useInput: Boolean) {
        val current = state.value
        val draft = current.draft ?: return
        val actual = current.current
        val generation = current.catalog?.cursor?.generation ?: return
        val updated =
            when {
                !useInput -> {
                    null
                }

                actual == null && current.online -> {
                    CategoryDraft(draft.name, draft.parentId)
                }

                actual != null && (actual.version != draft.original?.version || generation != draft.generation) -> {
                    CategoryDraft(draft.name, actual.parentId, actual, generation, previousInput = draft.name)
                }

                else -> {
                    return
                }
            }
        mutableState.value = current.copy(draft = updated, error = null, resultUnavailable = false, draftIssue = null)
    }

    fun confirmDelete(entry: CategoryEntry) {
        val current = state.value
        val generation = current.catalog?.cursor?.generation ?: return
        if (!current.editable) return
        mutableState.value =
            current.copy(confirmation = CategoryCommand.Change(entry, generation, null), error = null, resultUnavailable = false)
    }

    fun cancelDelete() {
        mutableState.value = state.value.copy(confirmation = null)
    }

    fun delete() {
        val command = state.value.confirmation ?: return
        cancelDelete()
        submit(command)
    }

    fun save() {
        val draft = state.value.draft ?: return
        val name = draft.name.trim()
        if (name.isEmpty() || state.value.draftIssue != null || state.value.resultUnavailable) return
        val original = draft.original
        val command =
            if (original == null) {
                CategoryCommand.Create(draft.parentId, name)
            } else {
                CategoryCommand.Change(original, checkNotNull(draft.generation), name)
            }
        submit(command)
    }

    fun createAsNew() {
        val current = state.value
        val draft = current.draft ?: return
        if (draft.original != null || !current.resultUnavailable || !current.editable) return
        mutableState.value = current.copy(resultUnavailable = false, error = null)
        save()
    }

    fun checkResult() {
        val pending = state.value.pending ?: return
        runBusy { send(pending) }
    }

    private fun submit(command: CategoryCommand) {
        if (!state.value.editable) return
        runBusy {
            when (val result = repository.issue()) {
                is PurchaseResult.Success -> send(CategoryPending(result.value, command))
                is PurchaseResult.Rejected -> mutableState.value = state.value.copy(error = result.code, online = false)
                else -> mutableState.value = state.value.copy(online = false)
            }
        }
    }

    private suspend fun send(pending: CategoryPending) {
        when (val result = repository.mutate(pending.id, pending.command)) {
            is PurchaseResult.Success -> {
                val removed = (pending.command as? CategoryCommand.Change)?.let { it.name == null } == true
                mutableState.value =
                    state.value.copy(
                        draft = null,
                        pending = null,
                        error = null,
                        resultUnavailable = false,
                        draftIssue = null,
                        selected = if (removed) null else result.value,
                        savedAwaitingRefresh = true,
                    )
                load()
            }

            is PurchaseResult.Rejected -> {
                val needsReload =
                    result.code == ErrorCode.CATEGORY_VERSION_CONFLICT || result.code == ErrorCode.CATEGORY_NOT_FOUND ||
                        result.code == ErrorCode.CATEGORY_PARENT_INVALID
                val resultUnavailable = result.code == ErrorCode.PURCHASE_RESULT_UNAVAILABLE
                if (needsReload || resultUnavailable) load()
                val draftIssue =
                    if (state.value.draft != null &&
                        result.code in listOf(ErrorCode.CATEGORY_VERSION_CONFLICT, ErrorCode.CATEGORY_NOT_FOUND)
                    ) {
                        result.code
                    } else {
                        state.value.draftIssue
                    }
                mutableState.value =
                    state.value.copy(pending = null, error = result.code, resultUnavailable = resultUnavailable, draftIssue = draftIssue)
            }

            PurchaseResult.Unknown -> {
                mutableState.value = state.value.copy(pending = pending, online = false, error = null)
            }

            PurchaseResult.Unavailable -> {
                mutableState.value = state.value.copy(online = false)
            }
        }
    }

    private suspend fun load() {
        val result = repository.refresh()
        mutableState.value =
            when (result) {
                is PurchaseResult.Success -> state.value.copy(catalog = result.value, online = true, savedAwaitingRefresh = false)
                is PurchaseResult.Rejected -> state.value.copy(online = false, error = result.code)
                else -> state.value.copy(online = false)
            }
    }

    private fun runBusy(action: suspend () -> Unit) {
        if (state.value.busy) return
        mutableState.value = state.value.copy(busy = true, error = null)
        work =
            viewModelScope.launch {
                try {
                    action()
                } finally {
                    mutableState.value = state.value.copy(busy = false)
                }
            }
    }

    companion object {
        fun factory(repository: CategoryRepository): ViewModelProvider.Factory =
            viewModelFactory { initializer { CategoryViewModel(repository) } }
    }
}
