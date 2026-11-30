package app.rutina.core.network

import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.InputStream

internal const val JSON_TYPE = "application/json"

internal fun readJson(stream: InputStream?): JSONObject? {
    val body = stream?.bufferedReader()?.use { it.readText() } ?: return null
    return try {
        val reader = JSONTokener(body)
        val parsed = reader.nextValue() as? JSONObject
        parsed?.takeIf { reader.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

internal fun JSONObject.readId(field: String): Long? = readInteger(field)?.takeIf { it > 0 }

internal fun JSONObject.readInteger(field: String): Long? =
    when (val value = opt(field)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }
