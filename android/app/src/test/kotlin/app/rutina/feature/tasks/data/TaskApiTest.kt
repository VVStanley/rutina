package app.rutina.feature.tasks.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.core.network.TestHttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.UUID

class TaskApiTest {
    @Test
    fun oldServerRejectsRecurringWritesAndStillSavesOrdinaryTasks() =
        runBlocking {
            TestHttpServer().use { server ->
                val api = server.client()
                server.reply(404, MISSING_ROUTE)
                assertEquals(TaskResult.RepeatUnavailable, api.mutate("token", save(recurring), submission))
                assertEquals("POST /tasks/recurring/create", server.request().operation)

                server.reply(404, MISSING_ROUTE)
                assertEquals(TaskResult.RepeatUnavailable, api.mutate("token", save(ordinary, record), submission))
                val clear = server.request()
                assertEquals("POST /tasks/7/recurring/edit", clear.operation)
                val clearBody = JSONObject(clear.body)
                assertTrue(clearBody.has("repeat"))
                assertTrue(clearBody.isNull("repeat"))

                server.reply(404, MISSING_ROUTE)
                val mark = TaskAction(generation, record, TaskChange.Mark(false, null))
                assertEquals(TaskResult.RepeatUnavailable, api.mutate("token", mark, submission))
                assertEquals("POST /tasks/7/recurring/mark", server.request().operation)

                server.reply(201, """{"id":1}""")
                assertEquals(TaskResult.Success(TaskMutation(1, false)), api.mutate("token", save(ordinary), submission))
                val create = server.request()
                assertEquals("POST /tasks", create.operation)
                assertFalse(JSONObject(create.body).has("repeat"))

                server.reply(200, """{"id":7}""")
                assertEquals(
                    TaskResult.Success(TaskMutation(7, false)),
                    api.mutate("token", save(ordinary, record.copy(fields = ordinary)), submission),
                )
                assertEquals("POST /tasks/7/edit", server.request().operation)
            }
        }

    @Test
    fun newServerDistinguishesRepeatConflictFromMissingTask() =
        runBlocking {
            TestHttpServer().use { server ->
                val api = server.client()
                server.reply(201, """{"id":1}""")
                assertEquals(TaskResult.Success(TaskMutation(1, false)), api.mutate("token", save(recurring), submission))
                assertEquals("one_month", JSONObject(server.request().body).getString("repeat"))

                server.reply(404, """{"code":"task_not_found"}""")
                val missing = api.mutate("token", save(recurring, record), submission)
                assertEquals(TaskResult.Rejected(ErrorCode.TASK_NOT_FOUND), missing)
                assertEquals("POST /tasks/7/recurring/edit", server.request().operation)

                server.reply(409, """{"code":"task_next_repeat_changed"}""")
                val mark = TaskAction(generation, record, TaskChange.Mark(false, null))
                assertEquals(TaskResult.Rejected(ErrorCode.TASK_NEXT_REPEAT_CHANGED), api.mutate("token", mark, submission))
                val rejected = server.request()
                assertEquals("POST /tasks/7/recurring/mark", rejected.operation)
                assertTrue(JSONObject(rejected.body).getBoolean("supports_repeat_conflict"))
            }
        }

    private fun TestHttpServer.client(): TaskApi = TaskApi(ApiClient("http://127.0.0.1:$port"), { _, _ -> }, {})

    private fun save(
        fields: TaskFields,
        task: TaskRecord? = null,
    ): TaskAction = TaskAction(generation, task, TaskChange.Save(fields))

    private companion object {
        const val MISSING_ROUTE = """{"detail":"Not Found"}"""
        val generation: UUID = UUID(0, 1)
        val submission: UUID = UUID(0, 2)
        val ordinary = TaskFields("Replace filter", plannedOn = LocalDate.of(2026, 12, 11))
        val recurring = ordinary.copy(repeat = TaskRepeat.ONE_MONTH)
        val record = TaskRecord(7, 3, recurring, null, null)
    }
}
