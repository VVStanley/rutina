package app.rutina.core.network

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class TestHttpServer : AutoCloseable {
    private val listener = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    private val executor = Executors.newSingleThreadExecutor()
    private val requests = ArrayDeque<Future<RecordedRequest>>()

    val port: Int get() = listener.localPort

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

internal data class RecordedRequest(
    val operation: String,
    val authorization: String?,
    val contentType: String?,
    val body: String,
)
