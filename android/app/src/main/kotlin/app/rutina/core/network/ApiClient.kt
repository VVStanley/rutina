package app.rutina.core.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URI

private const val CONNECTION_TIMEOUT_MILLIS = 5000
private const val READ_TIMEOUT_MILLIS = 5000

class ApiClient(
    private val baseUrl: String,
) {
    suspend fun <Result> request(
        path: String,
        call: (HttpURLConnection) -> Result,
    ): Result =
        withContext(Dispatchers.IO) {
            val connection = URI("$baseUrl$path").toURL().openConnection() as HttpURLConnection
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
