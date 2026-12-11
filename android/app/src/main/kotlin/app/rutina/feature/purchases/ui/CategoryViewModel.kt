package app.rutina.feature.purchases.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCommand
import app.rutina.feature.purchases.data.CategoryData
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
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
    val generation: UUID,
)

internal data class CategoryState(
    val epoch: PurchaseAccessEpoch? = null,
    val session: SessionAccess? = null,
    val open: Boolean = false,
    val returnAfterCreate: Boolean = false,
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
    private val repository: CategoryData,
    private val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val sessionAccess: StateFlow<SessionAccess>,
    private val replacementGeneration: StateFlow<UUID?>? = null,
) : ViewModel() {
    private var epoch = homeAccess.value.epoch
    private var session = sessionAccess.value
    private val mutableState = MutableStateFlow(CategoryState(epoch, session))
    val state: StateFlow<CategoryState> = mutableState.asStateFlow()
    private var work: Job? = null
    private var operation: Any? = null

    init {
        if (replacementGeneration != null) {
            viewModelScope.launch { replacementGeneration.collect { discardRetiredCatalog() } }
        }
        viewModelScope.launch {
            var wasBlocked = homeAccess.value.blocked
            combine(homeAccess, sessionAccess) { _, _ -> Unit }.collect {
                val blocked = homeAccess.value.blocked
                val changed = synchronizeAccess()
                if (!blocked && (changed || wasBlocked)) refresh()
                wasBlocked = blocked
            }
        }
    }

    private fun discardRetiredCatalog() {
        val generation = replacementGeneration?.value ?: return
        val value = state.value
        if (value.catalog == null || value.catalog.cursor.generation == generation) return
        val draft = value.draft
        mutableState.value =
            value.copy(
                catalog = null,
                selected = null,
                confirmation = null,
                online = false,
                savedAwaitingRefresh = false,
                draftIssue =
                    when {
                        draft?.original != null -> ErrorCode.CATEGORY_NOT_FOUND
                        draft?.parentId != null -> ErrorCode.CATEGORY_PARENT_INVALID
                        else -> value.draftIssue
                    },
            )
    }

    private fun hasAccess(
        home: PurchaseHomeAccess,
        currentSession: SessionAccess,
    ): Boolean = home.epoch === epoch && !home.blocked && currentSession === session && currentSession.rejection == null

    private fun synchronizeAccess(): Boolean {
        val home = homeAccess.value
        val currentSession = sessionAccess.value
        if (home.epoch === epoch && currentSession === session) return false
        epoch = home.epoch
        session = currentSession
        operation = null
        work?.cancel()
        mutableState.value = CategoryState(epoch, session)
        return true
    }

    fun open() = open(draft = null)

    fun openCreate() = open(draft = CategoryDraft())

    private fun open(draft: CategoryDraft?) {
        synchronizeAccess()
        if (!hasAccess(homeAccess.value, sessionAccess.value)) return
        mutableState.value =
            state.value.copy(
                open = true,
                returnAfterCreate = draft != null,
                selected = null,
                draft = draft,
                error = null,
                resultUnavailable = false,
                draftIssue = null,
                savedAwaitingRefresh = false,
            )
        refresh()
    }

    fun refresh() =
        runBusy {
            if (state.value.catalog == null) {
                val cached = repository.cached()
                ensureAccess()
                mutableState.value = state.value.copy(catalog = cached?.takeIf(::currentGeneration))
            }
            load()
        }

    fun refreshAfterExchange(position: PurchaseCachePosition) {
        val startedHome = homeAccess.value.epoch
        val startedSession = sessionAccess.value
        viewModelScope.launch {
            while (homeAccess.value.epoch === startedHome && sessionAccess.value === startedSession) {
                val inFlight = work?.takeUnless { it.isCompleted }
                if (inFlight == null) {
                    runBusy { load(position) }
                    return@launch
                }
                inFlight.join()
            }
        }
    }

    fun back() {
        val current = state.value
        if (current.busy) return
        mutableState.value =
            when {
                current.returnAfterCreate -> {
                    current.copy(
                        open = false,
                        returnAfterCreate = false,
                        selected = null,
                        draft = null,
                        pending = null,
                        error = null,
                        resultUnavailable = false,
                        draftIssue = null,
                        savedAwaitingRefresh = false,
                    )
                }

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
        val current = state.value
        val catalog = current.catalog ?: return
        if (!current.editable) return
        val generation = catalog.cursor.generation.takeIf { parentId != null }
        mutableState.value =
            current.copy(
                draft = CategoryDraft(parentId = parentId, generation = generation),
                error = null,
                resultUnavailable = false,
                draftIssue = null,
            )
    }

    fun selectParent(parent: CategoryEntry) {
        val current = state.value
        val draft = current.draft ?: return
        val catalog = current.catalog ?: return
        if (!current.editable || current.draftIssue != ErrorCode.CATEGORY_PARENT_INVALID ||
            parent.parentId != null || parent !in catalog.entries
        ) {
            return
        }
        mutableState.value =
            current.copy(
                draft = draft.copy(parentId = parent.id, generation = catalog.cursor.generation),
                error = null,
                draftIssue = null,
            )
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
                    CategoryDraft(draft.name, draft.parentId, generation = draft.generation)
                }

                actual != null && (actual.version != draft.original?.version || generation != draft.generation) -> {
                    CategoryDraft(draft.name, actual.parentId, actual, generation, previousInput = draft.name)
                }

                else -> {
                    return
                }
            }
        mutableState.value =
            current.copy(
                draft = updated,
                error = null,
                resultUnavailable = false,
                draftIssue = parentIssue(updated, current.catalog),
            )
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
                CategoryCommand.Create(draft.parentId, name, draft.generation.takeIf { draft.parentId != null })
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
        synchronizeAccess()
        val pending = state.value.pending ?: return
        runBusy { send(pending, it) }
    }

    private fun submit(command: CategoryCommand) {
        synchronizeAccess()
        val value = state.value
        if (!value.editable) return
        val generation = value.catalog?.cursor?.generation ?: return
        runBusy { epoch ->
            val result = repository.issue(epoch, generation)
            ensureAccess()
            if (!currentGeneration(generation)) {
                discardRetiredCatalog()
                return@runBusy
            }
            when (result) {
                is PurchaseResult.Success -> send(CategoryPending(result.value, command, generation), epoch)
                is PurchaseResult.Rejected -> mutableState.value = state.value.copy(error = result.code, online = false)
                else -> mutableState.value = state.value.copy(online = false)
            }
        }
    }

    private suspend fun send(
        pending: CategoryPending,
        epoch: PurchaseAccessEpoch,
    ) {
        if (!currentGeneration(pending.generation)) {
            retireMutation()
            return
        }
        val result = repository.mutate(pending.id, pending.command, epoch, pending.generation)
        ensureAccess()
        if (!currentGeneration(pending.generation)) {
            retireMutation()
            return
        }
        when (result) {
            is PurchaseResult.Success -> {
                load {
                    if (currentGeneration(pending.generation)) {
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
                    } else {
                        retireMutation()
                    }
                }
            }

            is PurchaseResult.Rejected -> {
                val needsReload =
                    result.code == ErrorCode.CATEGORY_VERSION_CONFLICT || result.code == ErrorCode.CATEGORY_NOT_FOUND ||
                        result.code == ErrorCode.CATEGORY_PARENT_INVALID
                val resultUnavailable = result.code == ErrorCode.PURCHASE_RESULT_UNAVAILABLE
                if (needsReload || resultUnavailable) load()
                if (!currentGeneration(pending.generation)) {
                    retireMutation()
                    return
                }
                val draftIssue =
                    if (state.value.draft != null &&
                        result.code in
                        listOf(ErrorCode.CATEGORY_VERSION_CONFLICT, ErrorCode.CATEGORY_NOT_FOUND, ErrorCode.CATEGORY_PARENT_INVALID)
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

    private fun retireMutation() {
        discardRetiredCatalog()
        mutableState.value =
            state.value.copy(
                pending = null,
                selected = null,
                error = ErrorCode.PURCHASE_RESULT_UNAVAILABLE,
                resultUnavailable = true,
                savedAwaitingRefresh = false,
            )
    }

    private suspend fun load(
        through: PurchaseCachePosition? = null,
        beforePublish: () -> Unit = {},
    ) {
        val result = repository.refresh(through)
        ensureAccess()
        discardRetiredCatalog()
        beforePublish()
        mutableState.value =
            when (result) {
                is PurchaseResult.Success -> {
                    if (!currentGeneration(result.value)) return
                    val closeAfterCreate = state.value.returnAfterCreate && state.value.savedAwaitingRefresh
                    state.value.copy(
                        catalog = result.value,
                        open = state.value.open && !closeAfterCreate,
                        returnAfterCreate = state.value.returnAfterCreate && !closeAfterCreate,
                        selected = state.value.selected.takeUnless { closeAfterCreate },
                        online = true,
                        savedAwaitingRefresh = false,
                        draftIssue = state.value.draftIssue ?: parentIssue(state.value.draft, result.value),
                    )
                }

                is PurchaseResult.Rejected -> {
                    state.value.copy(online = false, error = result.code)
                }

                else -> {
                    state.value.copy(online = false)
                }
            }
    }

    private fun currentGeneration(catalog: CategoryCatalog): Boolean = currentGeneration(catalog.cursor.generation)

    private fun currentGeneration(generation: UUID): Boolean = replacementGeneration?.value?.let { generation == it } ?: true

    private fun parentIssue(
        draft: CategoryDraft?,
        catalog: CategoryCatalog?,
    ): ErrorCode? {
        if (draft?.parentId == null || draft.original != null || catalog == null) return null
        return ErrorCode.CATEGORY_PARENT_INVALID.takeIf {
            draft.generation != catalog.cursor.generation || catalog.entries.none { it.id == draft.parentId && it.parentId == null }
        }
    }

    private suspend fun ensureAccess() {
        currentCoroutineContext().ensureActive()
        if (!hasAccess(homeAccess.value, sessionAccess.value)) throw CancellationException("Category access changed")
    }

    private fun runBusy(action: suspend (PurchaseAccessEpoch) -> Unit) {
        synchronizeAccess()
        if (state.value.busy || !hasAccess(homeAccess.value, sessionAccess.value)) return
        val attempt = Any()
        val startedEpoch = epoch
        operation = attempt
        mutableState.value = state.value.copy(busy = true, error = null)
        work =
            viewModelScope.launch {
                try {
                    ensureAccess()
                    action(startedEpoch)
                } finally {
                    if (operation === attempt && hasAccess(homeAccess.value, sessionAccess.value)) {
                        mutableState.value = state.value.copy(busy = false)
                    }
                }
            }
    }

    companion object {
        fun factory(
            repository: CategoryData,
            homeAccess: StateFlow<PurchaseHomeAccess>,
            sessionAccess: StateFlow<SessionAccess>,
            replacementGeneration: StateFlow<UUID?>,
        ): ViewModelProvider.Factory =
            viewModelFactory { initializer { CategoryViewModel(repository, homeAccess, sessionAccess, replacementGeneration) } }
    }
}
