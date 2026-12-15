package app.rutina.feature.notes.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.notes.data.Note
import app.rutina.feature.notes.data.NoteAction
import app.rutina.feature.notes.data.NoteDraft
import app.rutina.feature.notes.data.NoteList
import app.rutina.feature.notes.data.NoteRepository
import app.rutina.feature.notes.data.NoteResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class NoteProblem { CONNECTION, UNKNOWN, CONFLICT, DELETED, UNVERIFIED, GENERATION_CHANGED }

internal data class NoteEditor(
    val original: Note?,
    val draft: NoteDraft,
    val previousDraft: NoteDraft? = null,
)

internal data class NoteState(
    val generation: UUID? = null,
    val list: NoteList? = null,
    val selected: Long? = null,
    val editor: NoteEditor? = null,
    val latest: Note? = null,
    val pending: NoteAction? = null,
    val problem: NoteProblem? = null,
    val loading: Boolean = false,
    val writing: Boolean = false,
    val online: Boolean = false,
    val reviewingList: Boolean = false,
)

internal class NoteViewModel(
    private val repository: NoteRepository,
) : ViewModel() {
    var state by mutableStateOf(NoteState())
        private set
    private var refresh: Job? = null
    private var refreshGeneration: UUID? = null
    private var operation: Job? = null

    fun reset() {
        refresh?.cancel()
        operation?.cancel()
        state = NoteState()
    }

    fun refresh() {
        val generation = repository.homeGeneration
        if (reconcileGeneration(generation)) operation?.cancel()
        if (state.writing || (refresh?.isActive == true && refreshGeneration == generation)) return
        refresh?.cancel()
        refreshGeneration = generation
        refresh =
            viewModelScope.launch {
                state = state.copy(loading = true)
                publishList(repository.read())
                val online = repository.refresh()
                publishList(repository.read())
                state = state.copy(loading = false, online = online && state.list != null)
            }
    }

    private fun publishList(list: NoteList?) {
        val generation = repository.homeGeneration
        reconcileGeneration(generation)
        state = state.copy(list = list?.takeIf { it.generation == generation })
    }

    private fun reconcileGeneration(generation: UUID?): Boolean {
        if (generation == null || state.generation == generation) return false
        if (state.generation == null) {
            state = state.copy(generation = generation)
            return false
        }
        val editor = state.editor
        val draft =
            editor?.let {
                val original = it.original
                if (original != null && it.draft == NoteDraft(original.text, original.date)) it.previousDraft else it.draft
            }
        val problem =
            if (state.pending != null || (state.writing && state.problem != NoteProblem.CONFLICT) ||
                state.problem == NoteProblem.UNVERIFIED
            ) {
                NoteProblem.UNVERIFIED
            } else if (state.selected != null || editor != null) {
                NoteProblem.GENERATION_CHANGED
            } else {
                null
            }
        state =
            NoteState(
                generation = generation,
                editor = draft?.let { NoteEditor(null, it, editor.previousDraft?.takeUnless { previous -> previous == it }) },
                problem = problem,
                loading = state.loading,
            )
        return true
    }

    fun open(id: Long) {
        state =
            if (state.reviewingList) {
                state.copy(selected = id)
            } else {
                state.copy(selected = id, editor = null, latest = null, pending = null, problem = null)
            }
    }

    fun create() {
        state = state.copy(selected = null, editor = NoteEditor(null, NoteDraft("", null)), problem = null)
    }

    fun edit(note: Note) {
        state = state.copy(editor = NoteEditor(note, NoteDraft(note.text, note.date)), problem = null)
    }

    fun update(draft: NoteDraft) {
        val editor = state.editor ?: return
        state = state.copy(editor = editor.copy(draft = draft))
    }

    fun save(generation: UUID) {
        val editor = state.editor ?: return
        val text = editor.draft.text.trim()
        if (text.isNotEmpty()) start(generation, editor.original, editor.draft.copy(text = text))
    }

    fun delete(
        generation: UUID,
        note: Note,
    ) = start(generation, note, null)

    private fun start(
        generation: UUID,
        note: Note?,
        draft: NoteDraft?,
    ) {
        if (generation != state.generation || generation != repository.homeGeneration ||
            state.writing || state.loading || state.pending != null ||
            state.problem in setOf(NoteProblem.UNVERIFIED, NoteProblem.CONFLICT, NoteProblem.GENERATION_CHANGED)
        ) {
            return
        }
        state = state.copy(writing = true, problem = null)
        operation =
            viewModelScope.launch {
                val result = repository.issue(generation)
                if (reconcileGeneration(repository.homeGeneration)) return@launch
                when (result) {
                    is NoteResult.Success -> submit(NoteAction(generation, note, draft, result.value))
                    else -> state = state.copy(writing = false, problem = NoteProblem.CONNECTION)
                }
            }
    }

    fun retry() {
        val action = state.pending ?: return
        if (state.writing || state.loading || action.generation != repository.homeGeneration) return
        state = state.copy(writing = true)
        operation = viewModelScope.launch { submit(action) }
    }

    private suspend fun submit(action: NoteAction) {
        val result = repository.mutate(action)
        if (reconcileGeneration(repository.homeGeneration)) return
        when (result) {
            is NoteResult.Success -> {
                val online = repository.refresh()
                val list = repository.read()
                if (reconcileGeneration(repository.homeGeneration)) return
                state =
                    state.copy(
                        list = list?.takeIf { it.generation == state.generation },
                        selected = result.value.takeIf { online && action.draft != null },
                        editor = null,
                        pending = null,
                        latest = null,
                        problem = if (online) null else NoteProblem.CONNECTION,
                        online = online,
                        writing = false,
                    )
            }

            NoteResult.Unknown -> {
                failed(NoteProblem.UNKNOWN, action)
            }

            NoteResult.Unavailable, NoteResult.Unsupported -> {
                val pending = state.pending
                failed(if (pending == null) NoteProblem.CONNECTION else NoteProblem.UNKNOWN, pending)
            }

            is NoteResult.Rejected -> {
                val problem =
                    when (result.code) {
                        ErrorCode.NOTE_NOT_FOUND -> NoteProblem.DELETED
                        ErrorCode.NOTE_VERSION_CONFLICT -> NoteProblem.CONFLICT
                        ErrorCode.PURCHASE_RESULT_UNAVAILABLE -> NoteProblem.UNVERIFIED
                        else -> NoteProblem.CONNECTION
                    }
                failed(problem)
            }
        }
    }

    private fun failed(
        problem: NoteProblem,
        pending: NoteAction? = null,
    ) {
        state = state.copy(problem = problem, writing = false, pending = pending)
    }

    fun compare(generation: UUID) {
        val note = state.editor?.original ?: state.list?.entries?.firstOrNull { it.id == state.selected } ?: return
        if (state.writing || state.loading || generation != repository.homeGeneration) return
        state = state.copy(writing = true)
        operation =
            viewModelScope.launch {
                val result = repository.details(note, generation)
                if (reconcileGeneration(repository.homeGeneration)) return@launch
                when (result) {
                    is NoteResult.Success -> {
                        state = state.copy(latest = result.value, writing = false)
                    }

                    is NoteResult.Rejected -> {
                        if (result.code == ErrorCode.NOTE_NOT_FOUND) failed(NoteProblem.DELETED) else failed(NoteProblem.CONFLICT)
                    }

                    else -> {
                        failed(NoteProblem.CONFLICT)
                    }
                }
            }
    }

    fun resolve(edit: Boolean) {
        val latest = state.latest ?: return
        val editor = state.editor
        if (edit) {
            state =
                state.copy(
                    latest = null,
                    editor = NoteEditor(latest, NoteDraft(latest.text, latest.date), editor?.draft),
                    problem = null,
                )
        } else {
            state = state.copy(latest = null, editor = null, problem = null)
            refresh()
        }
    }

    fun reviewList() {
        if (state.problem != NoteProblem.UNVERIFIED || state.editor == null || state.writing) return
        state = state.copy(selected = null, reviewingList = true)
        refresh()
    }

    fun copyToNew() {
        val draft = state.editor?.draft ?: return
        state = state.copy(selected = null, editor = NoteEditor(null, draft), problem = null, reviewingList = false)
    }

    fun back(): Boolean {
        if (state.writing) return true
        if (state.reviewingList) {
            state =
                if (state.selected != null) {
                    state.copy(selected = null)
                } else {
                    state.copy(selected = state.editor?.original?.id, reviewingList = false)
                }
            return true
        }
        if (state.editor == null && state.selected == null) return false
        state =
            state.copy(
                selected = state.selected.takeIf { state.editor != null },
                editor = null,
                latest = null,
                pending = null,
                problem = null,
            )
        return true
    }

    companion object {
        fun factory(repository: NoteRepository): ViewModelProvider.Factory = viewModelFactory { initializer { NoteViewModel(repository) } }
    }
}
