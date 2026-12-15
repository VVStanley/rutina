package app.rutina.feature.notes

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rutina.app.RutinaDatabase
import app.rutina.core.network.ApiClient
import app.rutina.feature.auth.data.AuthApiResult
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.LoginResponse
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.data.TOKEN_LENGTH
import app.rutina.feature.notes.data.NoteApi
import app.rutina.feature.notes.data.NoteDraft
import app.rutina.feature.notes.data.NoteRepository
import app.rutina.feature.notes.ui.NoteProblem
import app.rutina.feature.notes.ui.NoteViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import javax.crypto.KeyGenerator

@RunWith(AndroidJUnit4::class)
class NotesReviewTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "test-notes-review-${UUID.randomUUID()}.db"
    private val database = RutinaDatabase.open(context, databaseName)
    private val replies = ConcurrentLinkedQueue<Reply>()

    @After
    fun closeDatabase() {
        database.close()
        context.deleteDatabase(databaseName)
    }

    @Test
    fun backgroundUpdatesPreviouslyOpenedNotesAndStopsRetryingOnAnOldServer() =
        runBlocking {
            val repository = repository()
            assertFalse(repository.retryBackgroundRefresh())
            replies.add(exchange(1, true, "Original"))
            assertTrue(repository.refresh())
            replies.add(exchange(2, false, "Changed in background"))
            assertFalse(repository.retryBackgroundRefresh())
            assertEquals(
                "Changed in background",
                repository
                    .read()
                    ?.entries
                    ?.single()
                    ?.text,
            )
            replies.add(Reply("/notes/sync", """{"detail":"Not Found"}""", 404))
            assertFalse(repository.retryBackgroundRefresh())
            assertEquals(
                "Changed in background",
                repository
                    .read()
                    ?.entries
                    ?.single()
                    ?.text,
            )
        }

    @Test
    fun expiredActionAllowsReviewingLatestNotesWithoutLosingOrAutomaticallyResendingDraft() =
        runBlocking(Dispatchers.Main) {
            val model = NoteViewModel(repository())
            try {
                replies.add(exchange(1, true, "Original"))
                model.refresh()
                withTimeout(5000) { while (!model.state.online) delay(10) }
                model.create()
                val draft = NoteDraft("Unsaved text", LocalDate.of(2026, 12, 15))
                model.update(draft)
                replies.add(Reply("/purchases/submissions", """{"submission_id":"${UUID(0, 5)}"}""", 201))
                replies.add(Reply("/notes", """{"code":"purchase_result_unavailable"}""", 409))
                model.save(GENERATION)
                withTimeout(5000) { while (model.state.problem != NoteProblem.UNVERIFIED) delay(10) }

                replies.add(exchange(2, false, "Updated on another phone"))
                model.reviewList()
                withTimeout(5000) { while (model.state.loading) delay(10) }
                assertTrue(model.state.reviewingList)
                assertEquals(
                    "Updated on another phone",
                    model.state.list
                        ?.entries
                        ?.single()
                        ?.text,
                )
                model.open(3)
                assertEquals(3L, model.state.selected)
                assertTrue(model.back())
                assertTrue(model.back())
                assertEquals(draft, model.state.editor?.draft)
                model.save(GENERATION)
                assertFalse(model.state.writing)

                replies.add(exchange(2, false, "Updated on another phone"))
                model.reviewList()
                withTimeout(5000) { while (model.state.loading) delay(10) }
                model.copyToNew()
                assertEquals(draft, model.state.editor?.draft)
                assertNull(model.state.problem)
                assertFalse(model.state.reviewingList)
                assertTrue(replies.isEmpty())
            } finally {
                model.reset()
            }
        }

    @Test
    fun temporaryRoomFailurePreservesOpenNoteAndOriginalCommandOrConflict() =
        runBlocking(Dispatchers.Main) {
            val model = NoteViewModel(repository())
            try {
                replies.add(exchange(1, true, "Original"))
                model.refresh()
                withTimeout(5000) { while (!model.state.online) delay(10) }
                val note = checkNotNull(model.state.list).entries.single()
                val draft = NoteDraft("Unsaved text", null)
                for (problem in listOf(null, NoteProblem.UNKNOWN, NoteProblem.CONFLICT)) {
                    model.open(note.id)
                    model.edit(note)
                    model.update(draft)
                    if (problem != null) {
                        replies.add(Reply("/purchases/submissions", """{"submission_id":"${UUID(0, 5)}"}""", 201))
                        replies.add(
                            if (problem == NoteProblem.UNKNOWN) {
                                Reply("/notes/3/edit", "{}", 200)
                            } else {
                                Reply("/notes/3/edit", """{"code":"note_version_conflict"}""", 409)
                            },
                        )
                        model.save(GENERATION)
                        withTimeout(5000) { while (model.state.writing) delay(10) }
                    }
                    if (problem == NoteProblem.CONFLICT) {
                        replies.add(Reply("/notes/3", """{"id":3,"version":2,"text":"Updated"}"""))
                        model.compare(GENERATION)
                        withTimeout(5000) { while (model.state.writing) delay(10) }
                        assertEquals("Updated", model.state.latest?.text)
                    }
                    assertEquals(problem, model.state.problem)
                    val before = model.state
                    withContext(Dispatchers.IO) {
                        database.openHelper.writableDatabase.execSQL("ALTER TABLE note_positions RENAME TO unavailable_positions")
                    }
                    model.refresh()
                    withTimeout(5000) { while (model.state.loading) delay(10) }
                    assertEquals(before.copy(list = null, online = false), model.state)
                    withContext(Dispatchers.IO) {
                        database.openHelper.writableDatabase.execSQL("ALTER TABLE unavailable_positions RENAME TO note_positions")
                    }
                    replies.add(exchange(1, false, "Original"))
                    model.refresh()
                    withTimeout(5000) { while (model.state.loading) delay(10) }
                    assertEquals(before.copy(list = model.state.list), model.state)
                    assertEquals(draft, model.state.editor?.draft)
                    assertTrue(replies.isEmpty())
                }
            } finally {
                model.reset()
            }
        }

    @Test
    fun replacementDetachesDraftAndPreventsRetryAgainstReusedNoteId() =
        runBlocking(Dispatchers.Main) {
            val model = NoteViewModel(repository())
            try {
                replies.add(exchange(1, true, "Original"))
                model.refresh()
                withTimeout(5000) { while (!model.state.online) delay(10) }
                val note = checkNotNull(model.state.list).entries.single()
                model.open(note.id)
                model.edit(note)
                val draft = NoteDraft("Unsaved text", null)
                model.update(draft)
                replies.add(Reply("/purchases/submissions", """{"submission_id":"${UUID(0, 5)}"}""", 201))
                replies.add(Reply("/notes/3/edit", "{}", 200))
                model.save(GENERATION)
                withTimeout(5000) { while (model.state.writing) delay(10) }
                assertEquals(NoteProblem.UNKNOWN, model.state.problem)

                val replacement = UUID(0, 4)
                replies.add(exchange(1, true, "Different note with the same ID", replacement))
                model.refresh()
                withTimeout(5000) { while (model.state.loading) delay(10) }
                assertEquals(replacement, model.state.list?.generation)
                assertEquals(NoteProblem.UNVERIFIED, model.state.problem)
                assertNull(model.state.selected)
                assertNull(model.state.pending)
                assertNull(model.state.editor?.original)
                assertEquals(draft, model.state.editor?.draft)
                model.retry()
                model.save(replacement)
                assertTrue(replies.isEmpty())
                assertFalse(model.state.writing)

                val replacementNote = checkNotNull(model.state.list).entries.single()
                model.open(replacementNote.id)
                model.edit(replacementNote)
                replies.add(exchange(1, true, "Another replacement", UUID(0, 6)))
                model.refresh()
                withTimeout(5000) { while (model.state.loading) delay(10) }
                assertEquals(NoteProblem.GENERATION_CHANGED, model.state.problem)
                assertNull(model.state.editor)
                assertNull(model.state.selected)
                assertTrue(replies.isEmpty())
            } finally {
                model.reset()
            }
        }

    private fun repository(): NoteRepository {
        val key = KeyGenerator.getInstance("AES").generateKey()
        val store = SessionStore(temporary.root.toPath().resolve("session"), { key }, { key }, { error("Unexpected key removal") })
        val token = "A".repeat(TOKEN_LENGTH)
        assertTrue(store.save(LoginResponse(1, token)))
        assertTrue(store.confirmHome(token, 1, 2))
        val auth = AuthRepository({ _, _ -> AuthApiResult.Unavailable }, { _, _ -> AuthApiResult.Unavailable }, store, { error(it) })
        val api =
            ApiClient("http://local-test.invalid") { uri ->
                val reply = checkNotNull(replies.poll()) { "Unexpected request to ${uri.path}" }
                assertEquals(reply.path, uri.path)
                object : HttpURLConnection(uri.toURL()) {
                    override fun connect() = Unit

                    override fun disconnect() = Unit

                    override fun usingProxy() = false

                    override fun getOutputStream() = ByteArrayOutputStream()

                    override fun getResponseCode() = reply.status

                    override fun getContentType() = "application/json"

                    override fun getInputStream() = reply.body.byteInputStream()

                    override fun getErrorStream() = reply.body.byteInputStream()
                }
            }
        return NoteRepository(NoteApi(api, auth::rejectSession, auth::recheckSession), auth, database)
    }

    private fun exchange(
        revision: Int,
        snapshot: Boolean,
        text: String,
        generation: UUID = GENERATION,
    ): Reply {
        val note = JSONObject().put("id", 3).put("version", revision).put("text", text)
        val body =
            JSONObject()
                .put("home_id", 2)
                .put("generation", generation.toString())
                .put("revision", revision)
                .put("snapshot", snapshot)
                .put("notes", JSONArray().put(note))
                .put("removed_ids", JSONArray())
        return Reply("/notes/sync", body.toString())
    }

    private data class Reply(
        val path: String,
        val body: String,
        val status: Int = 200,
    )

    private companion object {
        val GENERATION = UUID(0, 3)
    }
}
