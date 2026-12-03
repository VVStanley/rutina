package app.rutina.feature.home.data

import android.database.sqlite.SQLiteException
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.flow.StateFlow

internal interface HomeData {
    suspend fun state(): HomeResult<HomeState>

    suspend fun setup(amount: Long): HomeResult<HomeState>

    suspend fun add(draft: FamilyCardDraft): HomeResult<FamilyCard>

    suspend fun remove(id: Long): HomeResult<Unit>

    suspend fun cachedFamily(): List<FamilyCard>

    suspend fun refreshFamily(configured: Boolean): HomeResult<List<FamilyCard>>
}

internal class HomeRepository(
    private val api: HomeApi,
    private val session: suspend () -> LocalSession?,
    private val database: RoomDatabase,
    private val cache: HomeCache,
    private val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val allowOfflineFamily: suspend (LocalSession, PurchaseAccessEpoch) -> Boolean,
    private val blockPurchases: (String) -> Unit,
    private val logError: () -> Unit,
) : HomeData {
    override suspend fun state(): HomeResult<HomeState> =
        call { token ->
            api.state(token).also {
                if (it is HomeResult.Success && it.value.accountingStartsOn == null &&
                    (!homeAccess.value.blocked || session()?.familyOfflineAllowed == true)
                ) {
                    blockPurchases(token)
                }
            }
        }

    override suspend fun setup(amount: Long): HomeResult<HomeState> = call { api.setup(it, amount) }

    override suspend fun add(draft: FamilyCardDraft): HomeResult<FamilyCard> =
        change({ api.add(it, draft) }) { accountId, homeId, card ->
            cache.saveCards(listOf(card.cached(accountId, homeId)))
        }

    override suspend fun remove(id: Long): HomeResult<Unit> =
        change({ api.remove(it, id) }) { accountId, homeId, _ -> cache.deleteCard(accountId, homeId, id) }

    override suspend fun cachedFamily(): List<FamilyCard> {
        val current = session() ?: return emptyList()
        val accountId = current.accountId ?: return emptyList()
        val homeId = current.homeId ?: return emptyList()
        if (!current.familyOfflineAllowed) return emptyList()
        return try {
            val cards = cache.cards(accountId, homeId).map(CachedFamilyCard::toCard)
            val latest = session()
            if (latest?.familyOfflineAllowed == true && latest.token == current.token &&
                latest.accountId == accountId && latest.homeId == homeId
            ) {
                cards
            } else {
                emptyList()
            }
        } catch (_: SQLiteException) {
            logError()
            emptyList()
        }
    }

    override suspend fun refreshFamily(configured: Boolean): HomeResult<List<FamilyCard>> {
        val current = session() ?: return HomeResult.Unavailable
        val accountId = current.accountId ?: return HomeResult.Unavailable
        val homeId = current.homeId ?: return HomeResult.Unavailable
        val token = current.token ?: return HomeResult.Unavailable
        val epoch = homeAccess.value.epoch
        val result = api.family(token)
        if (session()?.token != token) return HomeResult.Unavailable
        if (result is HomeResult.Success) {
            if (homeAccess.value.epoch !== epoch) return HomeResult.Unavailable
            try {
                database.withTransaction {
                    cache.deleteCards(accountId, homeId)
                    cache.saveCards(
                        result.value.map {
                            it.cached(accountId, homeId)
                        },
                    )
                }
                if (configured) allowOfflineFamily(current, epoch)
            } catch (_: SQLiteException) {
                logError()
            }
            if (homeAccess.value.epoch !== epoch || session()?.token != token) return HomeResult.Unavailable
        }
        return result
    }

    private suspend fun <T> change(
        request: suspend (String) -> HomeResult<T>,
        updateCache: suspend (Long, Long, T) -> Unit,
    ): HomeResult<T> {
        val current = session() ?: return HomeResult.Unavailable
        val accountId = current.accountId ?: return HomeResult.Unavailable
        val homeId = current.homeId ?: return HomeResult.Unavailable
        val token = current.token ?: return HomeResult.Unavailable
        val epoch = homeAccess.value.epoch
        val result = request(token)
        if (session()?.token != token || homeAccess.value.epoch !== epoch) return HomeResult.Unavailable
        if (result is HomeResult.Success) {
            try {
                updateCache(accountId, homeId, result.value)
            } catch (_: SQLiteException) {
                logError()
            }
        }
        return if (homeAccess.value.epoch === epoch && session()?.token == token) result else HomeResult.Unavailable
    }

    private suspend fun <T> call(request: suspend (String) -> HomeResult<T>): HomeResult<T> {
        val token = session()?.token ?: return HomeResult.Unavailable
        val result = request(token)
        return if (session()?.token == token) result else HomeResult.Unavailable
    }
}

private fun FamilyCard.cached(
    accountId: Long,
    homeId: Long,
): CachedFamilyCard = CachedFamilyCard(accountId, homeId, id, name, kind, hasAccount)
