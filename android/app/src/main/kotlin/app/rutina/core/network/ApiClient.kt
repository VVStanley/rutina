package app.rutina.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI

private const val CONNECTION_TIMEOUT_MILLIS = 5000
private const val READ_TIMEOUT_MILLIS = 5000

class ApiClient internal constructor(
    private val baseUrl: String,
    private val openConnection: (URI) -> HttpURLConnection,
) {
    constructor(baseUrl: String) : this(baseUrl, { it.toURL().openConnection() as HttpURLConnection })

    suspend fun <Result> request(
        path: String,
        call: (HttpURLConnection) -> Result,
    ): Result =
        withContext(Dispatchers.IO) {
            val connection = openConnection(URI("$baseUrl$path"))
            try {
                connection.connectTimeout = CONNECTION_TIMEOUT_MILLIS
                connection.readTimeout = READ_TIMEOUT_MILLIS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                call(connection)
            } finally {
                connection.disconnect()
            }
        }
}
