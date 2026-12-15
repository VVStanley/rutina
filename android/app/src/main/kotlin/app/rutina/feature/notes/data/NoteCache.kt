package app.rutina.feature.notes.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "cached_notes", primaryKeys = ["account", "home", "id"])
internal data class CachedNote(
    val account: Long,
    val home: Long,
    val id: Long,
    val version: Long,
    val text: String,
    val date: String?,
    val author: String?,
)

@Entity(tableName = "note_positions", primaryKeys = ["account", "home"])
internal data class NotePosition(
    val account: Long,
    val home: Long,
    val accessDigest: String,
    val generation: String,
    val revision: Long,
    val refreshedAt: Long,
)

@Dao
internal interface NoteCache {
    @Query("SELECT * FROM note_positions WHERE account = :account AND home = :home")
    suspend fun position(
        account: Long,
        home: Long,
    ): NotePosition?

    @Query("SELECT * FROM cached_notes WHERE account = :account AND home = :home ORDER BY id")
    suspend fun read(
        account: Long,
        home: Long,
    ): List<CachedNote>

    @Query("DELETE FROM cached_notes WHERE account = :account AND home = :home")
    suspend fun clear(
        account: Long,
        home: Long,
    )

    @Query("DELETE FROM cached_notes WHERE account = :account AND home = :home AND id IN (:ids)")
    suspend fun remove(
        account: Long,
        home: Long,
        ids: List<Long>,
    )

    @Upsert
    suspend fun write(notes: List<CachedNote>)

    @Upsert
    suspend fun record(position: NotePosition)
}
