package app.rutina.feature.home.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Entity(tableName = "cached_home_cards", primaryKeys = ["account_id", "home_id", "card_id"])
internal data class CachedFamilyCard(
    @ColumnInfo(name = "account_id") val accountId: Long,
    @ColumnInfo(name = "home_id") val homeId: Long,
    @ColumnInfo(name = "card_id") val cardId: Long,
    val name: String,
    val kind: FamilyCardKind?,
    @ColumnInfo(name = "has_account") val hasAccount: Boolean,
) {
    fun toCard(): FamilyCard = FamilyCard(cardId, name, kind, hasAccount)
}

@Dao
internal interface HomeCache {
    @Query("SELECT * FROM cached_home_cards WHERE account_id = :accountId AND home_id = :homeId ORDER BY name, card_id")
    suspend fun cards(
        accountId: Long,
        homeId: Long,
    ): List<CachedFamilyCard>

    @Query("DELETE FROM cached_home_cards WHERE account_id = :accountId AND home_id = :homeId")
    suspend fun deleteCards(
        accountId: Long,
        homeId: Long,
    )

    @Query("DELETE FROM cached_home_cards WHERE account_id = :accountId AND home_id = :homeId AND card_id = :cardId")
    suspend fun deleteCard(
        accountId: Long,
        homeId: Long,
        cardId: Long,
    )

    @Upsert
    suspend fun saveCards(cards: List<CachedFamilyCard>)

    @Transaction
    suspend fun replaceCards(
        accountId: Long,
        homeId: Long,
        cards: List<CachedFamilyCard>,
    ) {
        deleteCards(accountId, homeId)
        saveCards(cards)
    }
}
