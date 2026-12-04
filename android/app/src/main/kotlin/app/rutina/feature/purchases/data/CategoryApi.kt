package app.rutina.feature.purchases.data

import app.rutina.core.network.readId
import app.rutina.core.network.readInteger
import org.json.JSONObject
import java.util.UUID

internal data class CategoryEntry(
    val id: Long,
    val parentId: Long?,
    val name: String,
    val version: Long,
)

internal data class CategoryCursor(
    val homeId: Long,
    val generation: UUID,
    val revision: Long,
) {
    fun body(): JSONObject = JSONObject().put("home_id", homeId).put("generation", generation.toString()).put("revision", revision)
}

internal data class CategorySync(
    val cursor: CategoryCursor,
    val full: Boolean,
    val entries: List<CategoryEntry>,
    val removedIds: List<Long>,
)

internal sealed interface CategoryCommand {
    fun body(submission: UUID): JSONObject

    data class Create(
        val parentId: Long?,
        val name: String,
        val generation: UUID?,
    ) : CategoryCommand {
        override fun body(submission: UUID): JSONObject =
            JSONObject()
                .put("action", "create")
                .put("submission_id", submission.toString())
                .put("parent_id", parentId ?: JSONObject.NULL)
                .put("generation", generation?.toString())
                .put("name", name)
    }

    data class Change(
        val entry: CategoryEntry,
        val generation: UUID,
        val name: String?,
    ) : CategoryCommand {
        override fun body(submission: UUID): JSONObject =
            JSONObject()
                .put("action", if (name == null) "delete" else "rename")
                .put("submission_id", submission.toString())
                .put("id", entry.id)
                .put("version", entry.version)
                .put("generation", generation.toString())
                .put("name", name)
    }
}

internal fun parseCategorySync(body: JSONObject): CategorySync? {
    val cursor = body.optJSONObject("cursor") ?: return null
    val homeId = cursor.readId("home_id") ?: return null
    val generation =
        try {
            UUID.fromString(cursor.opt("generation") as? String ?: return null)
        } catch (_: IllegalArgumentException) {
            return null
        }
    val revision = cursor.readInteger("revision")?.takeIf { it >= 0 } ?: return null
    val full = body.opt("full") as? Boolean ?: return null
    val rows = body.optJSONArray("categories") ?: return null
    val deleted = body.optJSONArray("removed_ids") ?: return null
    val entries =
        List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: return null
            val id = row.readId("id") ?: return null
            val version = row.readId("version") ?: return null
            val parent = if (row.opt("parent_id") == JSONObject.NULL) null else row.readId("parent_id") ?: return null
            val name = (row.opt("name") as? String)?.takeIf(String::isNotBlank) ?: return null
            CategoryEntry(id, parent, name, version)
        }
    val removedIds =
        List(deleted.length()) { index ->
            val id =
                when (val value = deleted.opt(index)) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> return null
                }
            id.takeIf { it > 0 } ?: return null
        }
    val ids = entries.map(CategoryEntry::id).toSet()
    if (ids.size != entries.size || removedIds.any { it in ids } || (full && removedIds.isNotEmpty())) return null
    return CategorySync(CategoryCursor(homeId, generation, revision), full, entries, removedIds)
}
