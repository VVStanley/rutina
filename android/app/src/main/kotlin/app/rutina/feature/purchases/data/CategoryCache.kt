package app.rutina.feature.purchases.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import java.util.UUID

@Entity(tableName = "cached_categories", primaryKeys = ["account_id", "home_id", "category_id"])
internal data class CachedCategory(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "category_id") val id: Long,
    @ColumnInfo(name = "parent_id") val parentId: Long?,
    val name: String,
    val version: Long,
) {
    fun entry(): CategoryEntry = CategoryEntry(id, parentId, name, version)
}

@Entity(tableName = "category_sync_position", primaryKeys = ["account_id", "home_id"])
internal data class CategorySyncPosition(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    val generation: String,
    val revision: Long,
) {
    fun cursor(): CategoryCursor = CategoryCursor(homeId, UUID.fromString(generation), revision)
}

internal data class CategoryCatalog(
    val cursor: CategoryCursor,
    val entries: List<CategoryEntry>,
) {
    fun path(id: Long): String? {
        val entry = entries.find { it.id == id } ?: return null
        val parent = entries.find { it.id == entry.parentId } ?: return entry.name
        return "${parent.name} → ${entry.name}"
    }
}

@Dao
internal interface CategoryCache {
    @Query("SELECT * FROM category_sync_position WHERE account_id = :account AND home_id = :home")
    suspend fun position(
        account: Long,
        home: Long,
    ): CategorySyncPosition?

    @Query("SELECT * FROM cached_categories WHERE account_id = :account AND home_id = :home ORDER BY name, category_id")
    suspend fun entries(
        account: Long,
        home: Long,
    ): List<CachedCategory>

    @Query("DELETE FROM cached_categories WHERE account_id = :account AND home_id = :home")
    suspend fun clear(
        account: Long,
        home: Long,
    )

    @Query("DELETE FROM cached_categories WHERE account_id = :account AND home_id = :home AND category_id = :id")
    suspend fun remove(
        account: Long,
        home: Long,
        id: Long,
    )

    @Upsert
    suspend fun save(rows: List<CachedCategory>)

    @Upsert
    suspend fun savePosition(position: CategorySyncPosition)

    @Transaction
    suspend fun catalog(
        account: Long,
        home: Long,
    ): CategoryCatalog? {
        val cursor = position(account, home)?.cursor() ?: return null
        return CategoryCatalog(cursor, entries(account, home).map(CachedCategory::entry))
    }

    @Transaction
    suspend fun apply(
        account: Long,
        sync: CategorySync,
    ): CategoryCatalog {
        val (home, generation, revision) = sync.cursor
        if (sync.full) clear(account, home)
        sync.removedIds.forEach { remove(account, home, it) }
        save(sync.entries.map { CachedCategory(account, home, it.id, it.parentId, it.name, it.version) })
        savePosition(CategorySyncPosition(account, home, generation.toString(), revision))
        return CategoryCatalog(sync.cursor, entries(account, home).map(CachedCategory::entry))
    }
}
