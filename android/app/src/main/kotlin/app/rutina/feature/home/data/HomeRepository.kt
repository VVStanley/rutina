package app.rutina.feature.home.data

import android.database.sqlite.SQLiteException
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal interface HomeData {
    suspend fun state(): HomeResult<ConfirmedHome>

    suspend fun setup(amount: Long): HomeResult<ConfirmedHome>

    suspend fun add(draft: FamilyCardDraft): HomeResult<FamilyCard>

    suspend fun remove(id: Long): HomeResult<Unit>

    suspend fun cachedFamily(): List<FamilyCard>

    suspend fun refreshFamily(home: ConfirmedHome): HomeResult<List<FamilyCard>>

    suspend fun refreshReportFamily(epoch: PurchaseAccessEpoch): HomeResult<List<FamilyCard>>
}

internal data class ConfirmedHome(
    val state: HomeState,
    val epoch: PurchaseAccessEpoch,
)

internal class HomeRepository(
    private val api: HomeApi,
    private val session: suspend () -> LocalSession?,
    private val cache: HomeCache,
    private val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val allowOfflineFamily: suspend (LocalSession, PurchaseAccessEpoch, () -> Boolean) -> Boolean,
    private val blockPurchases: (String) -> Unit,
    private val logError: () -> Unit,
    private val replacementGeneration: StateFlow<UUID?>? = null,
) : HomeData {
    private val familyRefresh = Mutex()

    @Volatile private var familySnapshotGeneration: UUID? = null

    override suspend fun state(): HomeResult<ConfirmedHome> = readState(api::state)

    override suspend fun setup(amount: Long): HomeResult<ConfirmedHome> = readState { api.setup(it, amount) }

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
        val generation = replacementGeneration?.value
        if (generation != null && familySnapshotGeneration != generation) return emptyList()
        return try {
            val cards = cache.cards(accountId, homeId).map(CachedFamilyCard::toCard)
            val latest = session()
            if (latest?.familyOfflineAllowed == true && latest.token == current.token &&
                latest.accountId == accountId && latest.homeId == homeId && replacementGeneration?.value == generation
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

    override suspend fun refreshFamily(home: ConfirmedHome): HomeResult<List<FamilyCard>> =
        familyRefresh.withLock { loadFamily(home.epoch, home.state.accountingStartsOn != null) }

    override suspend fun refreshReportFamily(epoch: PurchaseAccessEpoch): HomeResult<List<FamilyCard>> =
        familyRefresh.withLock {
            if (homeAccess.value.blocked) HomeResult.Unavailable else loadFamily(epoch, cacheOffline = true)
        }

    private suspend fun loadFamily(
        epoch: PurchaseAccessEpoch,
        cacheOffline: Boolean,
    ): HomeResult<List<FamilyCard>> {
        val current = session() ?: return HomeResult.Unavailable
        val accountId = current.accountId ?: return HomeResult.Unavailable
        val homeId = current.homeId ?: return HomeResult.Unavailable
        val token = current.token ?: return HomeResult.Unavailable
        if (homeAccess.value.epoch !== epoch) return HomeResult.Unavailable
        val generation = replacementGeneration?.value
        val result = api.family(token)
        if (session()?.token != token) return HomeResult.Unavailable
        if (result is HomeResult.Success) {
            if (homeAccess.value.epoch !== epoch || replacementGeneration?.value != generation) return HomeResult.Unavailable
            try {
                cache.replaceCards(accountId, homeId, result.value.map { it.cached(accountId, homeId) })
                if (replacementGeneration?.value == generation) {
                    familySnapshotGeneration = generation
                    if (cacheOffline) allowOfflineFamily(current, epoch) { replacementGeneration?.value == generation }
                }
            } catch (_: SQLiteException) {
                logError()
            }
            if (session()?.token != token || homeAccess.value.epoch !== epoch || replacementGeneration?.value != generation) {
                return HomeResult.Unavailable
            }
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
        val generation = replacementGeneration?.value

        suspend fun stillCurrent(): Boolean {
            val latest = session()
            return latest?.token == token && latest.accountId == accountId && latest.homeId == homeId &&
                homeAccess.value.epoch === epoch && replacementGeneration?.value == generation
        }
        return familyRefresh.withLock {
            if (!stillCurrent()) return@withLock HomeResult.Unavailable
            val result = request(token)
            if (!stillCurrent()) return@withLock HomeResult.Unavailable
            if (result is HomeResult.Success) {
                try {
                    updateCache(accountId, homeId, result.value)
                } catch (_: SQLiteException) {
                    logError()
                }
            }
            if (stillCurrent()) result else HomeResult.Unavailable
        }
    }

    private suspend fun readState(request: suspend (String) -> HomeResult<HomeState>): HomeResult<ConfirmedHome> {
        val token = session()?.token ?: return HomeResult.Unavailable
        val epoch = homeAccess.value.epoch
        val generation = replacementGeneration?.value
        val result = request(token)
        val current = session()
        val access = homeAccess.value
        if (current?.token != token || access.epoch !== epoch || replacementGeneration?.value != generation) {
            return HomeResult.Unavailable
        }
        return when (result) {
            is HomeResult.Success -> {
                val state = result.value
                if (state.accountingStartsOn == null && (!access.blocked || current.familyOfflineAllowed)) {
                    blockPurchases(token)
                    val restrictedEpoch = homeAccess.value.epoch
                    if (session()?.token != token) HomeResult.Unavailable else HomeResult.Success(ConfirmedHome(state, restrictedEpoch))
                } else {
                    HomeResult.Success(ConfirmedHome(state, epoch))
                }
            }

            is HomeResult.Rejected -> {
                result
            }

            HomeResult.Unavailable -> {
                HomeResult.Unavailable
            }
        }
    }
}

private fun FamilyCard.cached(
    accountId: Long,
    homeId: Long,
): CachedFamilyCard = CachedFamilyCard(accountId, homeId, id, name, kind, hasAccount)
