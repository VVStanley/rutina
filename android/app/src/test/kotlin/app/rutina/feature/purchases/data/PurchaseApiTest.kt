package app.rutina.feature.purchases.data

import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.finance.data.RefundChange
import app.rutina.feature.finance.data.RefundDraft
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

class PurchaseApiTest {
    @Test
    fun readsFinanceBalanceAboveLongRange() =
        runBlocking {
            PurchaseServer().use { server ->
                val month = YearMonth.from(DATE)
                val amount = "18446744073709551615"
                val purchases =
                    recentPurchaseMonths(month).joinToString {
                        """{"month":"$it","full":true,"purchases":[],"removed_ids":[]}"""
                    }
                val incomes =
                    recentPurchaseMonths(month).joinToString {
                        """{"month":"$it","full":true,"incomes":[],"removed_ids":[]}"""
                    }
                server.reply(
                    200,
                    """{"home_id":5,"generation":"${UUID(0, 1)}","revision":9,"refreshed_at":"2026-11-30T00:00:00Z",
                    "current_month":"$month","months":[$purchases],"plans":{"full":true,"purchases":[],"removed_ids":[]},
                    "finances":{"opening_kopecks":0,
                    "opening_version":1,"current_kopecks":"$amount","accounting_starts_on":"${month.atDay(1)}",
                    "today":"$DATE","can_manage":true,"months":[$incomes]}}""",
                )

                val exchange = PurchaseSyncRequest(emptyList(), emptyList(), null, incomeCursors = emptyList())
                val response = (server.client().sync(exchange) as PurchaseResult.Success).value
                assertTrue(exchange.accepts(response, 5))
                assertEquals(amount.toBigInteger(), response.finances?.balance?.current)
                assertEquals(0, JSONObject(server.request().body).getJSONArray("income_cursors").length())
            }
        }

    @Test
    fun jointExchangeSendsCategoryCursorAndRequiresTheMatchingCategoryPortion() =
        runBlocking {
            PurchaseServer().use { server ->
                val generation = UUID(0, 1)
                val month = YearMonth.from(DATE)
                val periods =
                    recentPurchaseMonths(month).joinToString {
                        """{"month":"$it","full":true,"purchases":[],"removed_ids":[]}"""
                    }
                val payload =
                    JSONObject(
                        """{"home_id":5,"generation":"$generation","revision":9,"refreshed_at":"2026-11-30T00:00:00Z",
                           "current_month":"$month","months":[$periods],"plans":{"full":true,"purchases":[],"removed_ids":[]}}""",
                    )
                val categories =
                    JSONObject(
                        """{"cursor":{"home_id":5,"generation":"$generation","revision":9},"full":false,
                           "categories":[{"id":2,"parent_id":null,"name":"Category","version":1}],"removed_ids":[3]}""",
                    )
                val exchange =
                    PurchaseSyncRequest(
                        emptyList(),
                        emptyList(),
                        null,
                        includeCategories = true,
                        categoryCursor = CategoryCursor(5, generation, 8),
                    )
                server.reply(200, payload.toString())
                val incomplete = (server.client().sync(exchange) as PurchaseResult.Success).value
                assertFalse(exchange.accepts(incomplete, 5))
                val sent = JSONObject(server.request().body).getJSONObject("categories").getJSONObject("cursor")
                assertEquals(8L, sent.getLong("revision"))
                assertEquals(generation.toString(), sent.getString("generation"))

                payload.put("categories", categories)
                server.reply(200, payload.toString())
                val valid = (server.client().sync(exchange) as PurchaseResult.Success).value
                assertTrue(exchange.accepts(valid, 5))
                assertFalse(exchange.copy(categoryCursor = null).accepts(valid, 5))
                assertEquals(listOf(CategoryEntry(2, null, "Category", 1)), valid.categories?.entries)
                assertEquals(listOf(3L), valid.categories?.removedIds)

                categories.getJSONObject("cursor").put("revision", 10)
                server.reply(200, payload.toString())
                val mismatched = (server.client().sync(exchange) as PurchaseResult.Success).value
                assertFalse(exchange.accepts(mismatched, 5))
            }
        }

    @Test
    fun refundCommandRetriesWithTheOriginalUuidAndPayload() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val generation = UUID(0, 1)
                val change = RefundChange(7, null, generation, 2, RefundDraft(150, DATE))
                server.reply(201, """{"unexpected":19}""")
                assertEquals(PurchaseResult.Unknown, client.mutateRefund(SUBMISSION_ID, change))
                val first = server.request()
                server.reply(201, """{"id":19}""")
                assertEquals(PurchaseResult.Success(19L), client.mutateRefund(SUBMISSION_ID, change))
                val repeated = server.request()
                assertEquals("POST /finance/purchases/7/refunds", first.operation)
                val fields = JSONObject(first.body)
                assertEquals(SUBMISSION_ID.toString(), fields.getString("submission_id"))
                assertEquals(generation.toString(), fields.getString("generation"))
                assertEquals(2L, fields.getLong("version"))
                assertEquals(150L, fields.getLong("amount_kopecks"))
                assertEquals(DATE.toString(), fields.getString("received_on"))
                assertEquals(first.body, repeated.body)
            }
        }

    @Test
    fun readsPurchaseExchangeFormAndServerSubmissionId() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val month = YearMonth.from(DATE)
                val generation = UUID(0, 1)
                val stamp = Instant.parse("2026-11-30T00:00:00Z")
                server.reply(
                    200,
                    """{"home_id":5,"generation":"$generation","revision":9,"refreshed_at":"$stamp",
                    "current_month":"$month","months":[{"month":"$month","full":false,"purchases":[$PURCHASE_JSON],"removed_ids":[2]}],
                    "plans":{"full":true,"purchases":[],"removed_ids":[]}}""",
                )
                val exchange = PurchaseSyncRequest(listOf(PurchaseSyncCursor(5, month, generation, 8)), emptyList(), null)
                val result =
                    PurchaseSyncResponse(
                        5,
                        month,
                        generation,
                        9,
                        stamp,
                        listOf(PurchaseSyncMonth(month, false, listOf(PURCHASE), listOf(2))),
                        PurchaseSyncPlans(true, emptyList(), emptyList()),
                    )
                assertEquals(PurchaseResult.Success(result), client.sync(exchange))
                val request = server.request()
                assertEquals("POST /purchases/sync", request.operation)
                val payload = JSONObject(request.body)
                assertEquals(true, payload.getBoolean("include_plans"))
                val cursor = payload.getJSONArray("cursors").getJSONObject(0)
                assertEquals(month.toString(), cursor.getString("month"))
                assertEquals(8, cursor.getInt("revision"))

                server.reply(
                    200,
                    """{"accounting_starts_on":"2026-11-01","today":"$DATE",
                       "categories":[{"id":7,"name":"Хозтовары"}],"recipients":[]}""",
                )
                val options = PurchaseOptions(LocalDate.of(2026, 11, 1), DATE, listOf(CATEGORY), emptyList())
                assertEquals(PurchaseResult.Success(options), client.form())
                assertEquals("GET /purchases/form", server.request().operation)

                server.reply(201, """{"submission_id":"$SUBMISSION_ID"}""")
                assertEquals(PurchaseResult.Success(SUBMISSION_ID), client.issueSubmission())
                assertEquals("POST /purchases/submissions", server.request().operation)
            }
        }

    @Test
    fun sendsPurchaseFieldsAndReadsNullableResponseFields() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                server.reply(200, PURCHASE_JSON)
                assertEquals(PurchaseResult.Success(PURCHASE), client.create(SUBMISSION_ID, DRAFT))

                val request = server.request()
                assertEquals("POST /purchases?include_plans=true", request.operation)
                assertEquals("Bearer $TOKEN", request.authorization)
                assertEquals("application/json", request.contentType)
                val body = JSONObject(request.body)
                assertEquals(SUBMISSION_ID.toString(), body.get("submission_id"))
                assertEquals(DRAFT.name, body.get("name"))
                assertEquals(DRAFT.amountKopecks, (body.get("amount_kopecks") as Number).toLong())
                assertEquals(DATE.toString(), body.get("purchased_on"))
                assertEquals(CATEGORY.id, (body.get("category_id") as Number).toLong())
                assertEquals(JSONObject.NULL, body.get("recipient_id"))
                assertEquals(DRAFT.comment, body.get("comment"))

                val recipient = PurchaseOption(9, "Марина")
                val generation = UUID(0, 3)
                val response = JSONObject(PURCHASE_JSON).put("recipient", JSONObject().put("id", 9).put("name", "Марина"))
                server.reply(200, response.toString())
                assertEquals(
                    PurchaseResult.Success(PURCHASE.copy(recipient = recipient)),
                    client.create(SUBMISSION_ID, DRAFT.copy(recipientId = 9, categoryGeneration = generation)),
                )
                val newBody = JSONObject(server.request().body)
                assertEquals(9, newBody.get("recipient_id"))
                assertEquals(generation.toString(), newBody.getString("category_generation"))
            }
        }

    @Test
    fun sendsThePlanWithAnExplicitUnknownPriceAndParsesItsDeadline() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val payload =
                    JSONObject(PURCHASE_JSON)
                        .put("status", "planned")
                        .put("amount_kopecks", JSONObject.NULL)
                        .put("purchased_on", JSONObject.NULL)
                        .put("due_on", DATE.toString())
                server.reply(200, payload.toString())

                val plan = DRAFT.copy(amountKopecks = null, purchasedOn = null, dueOn = DATE)
                val expected = PURCHASE.copy(amountKopecks = null, purchasedOn = null, dueOn = DATE)
                assertEquals(PurchaseResult.Success(expected), client.create(SUBMISSION_ID, plan))
                val request = JSONObject(server.request().body)
                assertEquals("planned", request.getString("status"))
                assertEquals(JSONObject.NULL, request.get("amount_kopecks"))
                assertEquals(DATE.toString(), request.getString("due_on"))
                assertFalse(request.has("purchased_on"))
            }
        }

    @Test
    fun failedConnectionBeforeSendingIsUnavailable() =
        runBlocking {
            val port =
                ServerSocket().use { socket ->
                    socket.bind(InetSocketAddress("127.0.0.1", 0))
                    socket.localPort
                }
            val client = purchaseClient(port)
            assertEquals(PurchaseResult.Unavailable, client.create(SUBMISSION_ID, DRAFT))
            assertEquals(PurchaseResult.Unavailable, client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT))
            assertEquals(PurchaseResult.Unavailable, client.delete(PURCHASE.id, 1, SUBMISSION_ID))
        }

    @Test
    fun lostResponseAfterReceivingPostBodyIsUnknown() =
        runBlocking {
            PurchaseServer().use { server ->
                server.dropResponse()
                assertEquals(PurchaseResult.Unknown, server.client().create(SUBMISSION_ID, DRAFT))
                val request = server.request()
                assertEquals("POST /purchases?include_plans=true", request.operation)
                assertEquals(SUBMISSION_ID.toString(), JSONObject(request.body).get("submission_id"))
            }
        }

    @Test
    fun editRetrySendsTheSameVersionAndSubmissionAndReadsTheCurrentPurchase() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val details = PurchaseDetails(PURCHASE, 2, true, UUID(0, 1))
                val detailsBody =
                    """
                    {"purchase":$PURCHASE_JSON,"version":2,"can_delete":true,"generation":"${details.generation}"}
                    """.trimIndent()

                server.reply(200, detailsBody)
                assertEquals(PurchaseResult.Success(details), client.details(PURCHASE.id))
                assertEquals("GET /purchases/${PURCHASE.id}?include_plans=true", server.request().operation)

                server.dropResponse()
                assertEquals(PurchaseResult.Unknown, client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT, details.generation))
                val original = server.request()
                assertEquals("POST /purchases/${PURCHASE.id}/edit?include_plans=true", original.operation)
                val body = JSONObject(original.body)
                assertEquals(1L, body.getLong("expected_version"))
                assertEquals(details.generation.toString(), body.getString("expected_generation"))
                assertEquals(SUBMISSION_ID.toString(), body.getString("submission_id"))

                server.reply(200, """{"details":$detailsBody}""")
                assertEquals(
                    PurchaseResult.Success(EditedPurchase(details)),
                    client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT, details.generation),
                )
                assertEquals(original, server.request())

                server.reply(200, """{"details":null}""")
                assertEquals(
                    PurchaseResult.Success(EditedPurchase(null)),
                    client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT, details.generation),
                )
                assertEquals(original, server.request())

                server.reply(409, """{"code":"purchase_version_conflict"}""")
                assertEquals(
                    PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT),
                    client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT, details.generation),
                )
            }
        }

    @Test
    fun deleteNeedsAConfirmedResponseAndRetriesTheSameCommand() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                server.reply(403, """{"code":"purchase_delete_forbidden"}""")
                assertEquals(PurchaseResult.Rejected(ErrorCode.PURCHASE_DELETE_FORBIDDEN), client.delete(PURCHASE.id, 2, SUBMISSION_ID))
                val original = server.request()
                assertEquals("POST /purchases/${PURCHASE.id}/delete?include_plans=true", original.operation)
                val body = JSONObject(original.body)
                assertEquals(2L, body.getLong("expected_version"))
                assertEquals(SUBMISSION_ID.toString(), body.getString("submission_id"))

                server.dropResponse()
                assertEquals(PurchaseResult.Unknown, client.delete(PURCHASE.id, 2, SUBMISSION_ID))
                assertEquals(original, server.request())

                server.reply(200, """{"deleted":true}""")
                assertEquals(PurchaseResult.Success(Unit), client.delete(PURCHASE.id, 2, SUBMISSION_ID))
                assertEquals(original, server.request())
            }
        }

    @Test
    fun untrustworthySaveResponsesLeaveTheResultUnknown() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val missingField = JSONObject(PURCHASE_JSON).apply { remove("recipient") }
                val invalidAmount = JSONObject(PURCHASE_JSON).put("amount_kopecks", "12540")
                for ((status, body) in listOf(
                    200 to "{",
                    200 to missingField.toString(),
                    200 to invalidAmount.toString(),
                    500 to """{"code":"internal_error"}""",
                    503 to """{"code":"database_unavailable"}""",
                )) {
                    server.reply(status, body)
                    assertEquals("HTTP $status $body", PurchaseResult.Unknown, client.create(SUBMISSION_ID, DRAFT))
                }
            }
        }

    @Test
    fun categoryRetrySendsTheSameCommandAfterAnUnknownResponse() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                val command = CategoryCommand.Change(CategoryEntry(7, null, "Дом", 2), UUID(0, 1), null)
                server.reply(503, """{"code":"database_unavailable"}""")
                assertEquals(PurchaseResult.Unknown, client.mutateCategory(TOKEN, SUBMISSION_ID, command))
                val original = server.request()

                server.reply(409, """{"code":"category_has_children"}""")
                assertEquals(PurchaseResult.Rejected(ErrorCode.CATEGORY_HAS_CHILDREN), client.mutateCategory(TOKEN, SUBMISSION_ID, command))
                assertEquals(original, server.request())
            }
        }

    @Test
    fun onlyRecognizedStatusAndErrorPairsRejectTheSave() =
        runBlocking {
            PurchaseServer().use { server ->
                val client = server.client()
                for ((status, error) in listOf(
                    403 to ErrorCode.AUTH_INACTIVE_ACCOUNT,
                    403 to ErrorCode.PURCHASE_HOME_NOT_CONFIGURED,
                    409 to ErrorCode.PURCHASE_CATEGORY_UNAVAILABLE,
                    409 to ErrorCode.PURCHASE_RECIPIENT_UNAVAILABLE,
                    409 to ErrorCode.PURCHASE_RESULT_UNAVAILABLE,
                    422 to ErrorCode.INVALID_REQUEST,
                    422 to ErrorCode.PURCHASE_DATE_OUT_OF_RANGE,
                )) {
                    server.reply(status, """{"code":"${error.wireName}"}""")
                    assertEquals(PurchaseResult.Rejected(error), client.create(SUBMISSION_ID, DRAFT))
                }

                server.reply(409, """{"code":"unknown_code"}""")
                assertEquals(PurchaseResult.Unknown, client.create(SUBMISSION_ID, DRAFT))
                server.reply(403, """{"code":"purchase_category_unavailable"}""")
                assertEquals(PurchaseResult.Unknown, client.create(SUBMISSION_ID, DRAFT))
            }
        }

    @Test
    fun streamedUnauthorizedMutationRechecksOriginalSessionWithoutRepeatingPost() =
        runBlocking {
            PurchaseServer().use { server ->
                val rejections = mutableListOf<Pair<String, ErrorCode>>()
                val client = server.client { token, code -> rejections.add(token to code) }
                for (operation in listOf("edit", "delete")) {
                    server.reply(401, "")
                    server.reply(401, """{"code":"auth_invalid_session"}""")
                    val response =
                        if (operation == "edit") {
                            client.edit(PURCHASE.id, 1, SUBMISSION_ID, DRAFT)
                        } else {
                            client.delete(PURCHASE.id, 1, SUBMISSION_ID)
                        }
                    assertEquals(PurchaseResult.Unknown, response)
                    assertEquals("POST /purchases/${PURCHASE.id}/$operation?include_plans=true", server.request().operation)
                    val sessionCheck = server.request()
                    assertEquals("GET /auth/session", sessionCheck.operation)
                    assertEquals("Bearer $TOKEN", sessionCheck.authorization)
                }
                assertEquals(List(2) { TOKEN to ErrorCode.AUTH_INVALID_SESSION }, rejections)
            }
        }

    @Test
    fun unconfirmedUnauthorizedMutationKeepsSessionAndUnknownResult() =
        runBlocking {
            PurchaseServer().use { server ->
                val rejections = mutableListOf<Pair<String, ErrorCode>>()
                val client = server.client { token, code -> rejections.add(token to code) }
                server.reply(401, "")
                server.reply(401, """{"code":"unknown_code"}""")

                assertEquals(PurchaseResult.Unknown, client.delete(PURCHASE.id, 1, SUBMISSION_ID))
                assertEquals("POST /purchases/${PURCHASE.id}/delete?include_plans=true", server.request().operation)
                assertEquals("GET /auth/session", server.request().operation)
                assertEquals(emptyList<Pair<String, ErrorCode>>(), rejections)
            }
        }

    @Test
    fun reportsConfirmedSessionOrMembershipRejection() =
        runBlocking {
            PurchaseServer().use { server ->
                val rejections = mutableListOf<Pair<String, ErrorCode>>()
                val client = server.client { token, code -> rejections.add(token to code) }
                server.reply(401, """{"code":"unknown_code"}""")
                assertEquals(PurchaseResult.Unknown, client.form())
                server.reply(403, """{"code":"auth_invalid_session"}""")
                assertEquals(PurchaseResult.Unknown, client.form())
                assertEquals(emptyList<Pair<String, ErrorCode>>(), rejections)

                server.reply(401, """{"code":"auth_invalid_session"}""")
                assertEquals(PurchaseResult.Rejected(ErrorCode.AUTH_INVALID_SESSION), client.form())
                server.reply(403, """{"code":"auth_inactive_account"}""")
                assertEquals(PurchaseResult.Rejected(ErrorCode.AUTH_INACTIVE_ACCOUNT), client.form())
                assertEquals(listOf(TOKEN to ErrorCode.AUTH_INVALID_SESSION, TOKEN to ErrorCode.AUTH_INACTIVE_ACCOUNT), rejections)
            }
        }
}

private class PurchaseServer : AutoCloseable {
    private val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    private val executor = Executors.newSingleThreadExecutor()
    private val requests = ArrayDeque<Future<RecordedRequest>>()

    fun client(onRejected: (String, ErrorCode) -> Unit = { _, _ -> }): PurchaseApi = purchaseClient(listener.localPort, onRejected)

    fun request(): RecordedRequest = requests.removeFirst().get(5, TimeUnit.SECONDS)

    fun reply(
        status: Int?,
        body: String,
    ) {
        requests.addLast(
            executor.submit<RecordedRequest> {
                listener.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = DataInputStream(socket.getInputStream().buffered())
                    val operation = input.readHttpLine().substringBeforeLast(' ')
                    val headers =
                        generateSequence(input::readHttpLine).takeWhile(String::isNotEmpty).associate { line ->
                            line.substringBefore(':').lowercase() to line.substringAfter(':').trim()
                        }
                    val payload = ByteArray(headers["content-length"]?.toInt() ?: 0)
                    input.readFully(payload)
                    if (status != null) {
                        val bytes = body.toByteArray()
                        val responseHeaders =
                            buildString {
                                append("HTTP/1.1 $status Fixture\r\n")
                                append("Content-Type: application/json; charset=utf-8\r\n")
                                append("Content-Length: ${bytes.size}\r\n")
                                if (status == 401) append("WWW-Authenticate: Bearer\r\n")
                                append("Connection: close\r\n\r\n")
                            }
                        socket.getOutputStream().apply {
                            write(responseHeaders.toByteArray())
                            write(bytes)
                            flush()
                        }
                    }
                    RecordedRequest(operation, headers["authorization"], headers["content-type"], payload.decodeToString())
                }
            },
        )
    }

    fun dropResponse() = reply(null, "")

    override fun close() {
        listener.close()
        executor.shutdownNow()
        while (requests.isNotEmpty()) request()
    }
}

private fun InputStream.readHttpLine(): String =
    buildString {
        var next = read()
        while (next != '\n'.code) {
            check(next != -1) { "Incomplete HTTP headers in test request" }
            if (next != '\r'.code) append(next.toChar())
            next = read()
        }
    }

private data class RecordedRequest(
    val operation: String,
    val authorization: String?,
    val contentType: String?,
    val body: String,
)

private fun purchaseClient(
    port: Int,
    onRejected: (String, ErrorCode) -> Unit = { _, _ -> },
): PurchaseApi {
    val api = ApiClient("http://127.0.0.1:$port")
    val auth = AuthApiClient(api)
    return PurchaseApi(api, { TOKEN }, { token -> auth.session(token, onRejected) }, onRejected)
}

private const val TOKEN = "demo-test-token"
private val SUBMISSION_ID = UUID.fromString("1186bde0-5fb2-4a84-855b-253683d9b17f")
private val DATE = LocalDate.of(2026, 11, 30)
private val CATEGORY = PurchaseOption(7, "Хозтовары")
private val DRAFT = NewPurchase("Покупка", 12_540, DATE, CATEGORY.id, null, "Для дома")
private val PURCHASE = Purchase(18, DRAFT.name, DRAFT.amountKopecks, DATE, CATEGORY, null, null)
private val PURCHASE_JSON =
    """{"id":18,"name":"Покупка","status":"purchased","amount_kopecks":12540,"purchased_on":"$DATE",
       "category":{"id":7,"name":"Хозтовары"},"recipient":null,"comment":null}"""
