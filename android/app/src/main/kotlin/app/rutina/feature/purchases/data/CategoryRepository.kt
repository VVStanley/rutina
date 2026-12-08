package app.rutina.feature.purchases.data

import android.database.sqlite.SQLiteException
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal interface CategoryData {
    suspend fun cached(): CategoryCatalog?

    suspend fun refresh(through: PurchaseCachePosition? = null): PurchaseResult<CategoryCatalog>

    suspend fun issue(epoch: PurchaseAccessEpoch): PurchaseResult<UUID>

    suspend fun mutate(
        id: UUID,
        command: CategoryCommand,
        epoch: PurchaseAccessEpoch,
    ): PurchaseResult<Long>
}

internal class CategoryRepository(
    private val api: PurchaseApi,
    private val cache: CategoryCache,
    private val session: suspend () -> LocalSession?,
    private val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val allowOffline: suspend (LocalSession, PurchaseAccessEpoch) -> Boolean,
    private val logCacheError: () -> Unit,
) : CategoryData {
    override suspend fun cached(): CategoryCatalog? =
        withAccess(null) { access ->
            if (access.session.categoryOfflineAllowed) cache.catalog(access.account, access.home) else null
        }

    private val refreshLock = Mutex()

    override suspend fun refresh(through: PurchaseCachePosition?): PurchaseResult<CategoryCatalog> =
        refreshLock.withLock {
            withAccess<PurchaseResult<CategoryCatalog>>(PurchaseResult.Unavailable) { access ->
                loadCatalog(access, through)
            }
        }

    private suspend fun loadCatalog(
        access: Access,
        through: PurchaseCachePosition?,
    ): PurchaseResult<CategoryCatalog> {
        val cursor = if (access.session.categoryOfflineAllowed) cache.position(access.account, access.home)?.cursor() else null
        val revision = through?.revision
        if (revision != null && cursor != null && cursor.generation == through.generation && cursor.revision >= revision) {
            cache.catalog(access.account, access.home)?.let { return PurchaseResult.Success(it) }
        }
        val sync =
            when (val result = api.syncCategories(access.token, cursor)) {
                is PurchaseResult.Success -> result.value
                is PurchaseResult.Rejected -> return result
                PurchaseResult.Unknown -> return PurchaseResult.Unknown
                PurchaseResult.Unavailable -> return PurchaseResult.Unavailable
            }
        val validDelta = cursor != null && cursor.generation == sync.cursor.generation && cursor.revision <= sync.cursor.revision
        if (sync.cursor.homeId != access.home || (!sync.full && !validDelta) || !current(access)) return PurchaseResult.Unavailable

        val catalog = cache.apply(access.account, sync)
        return if (allowOffline(access.session, access.epoch)) PurchaseResult.Success(catalog) else PurchaseResult.Unavailable
    }

    override suspend fun issue(epoch: PurchaseAccessEpoch): PurchaseResult<UUID> =
        withAccess(PurchaseResult.Unavailable, epoch) { api.issueCategorySubmission(it.token) }

    override suspend fun mutate(
        id: UUID,
        command: CategoryCommand,
        epoch: PurchaseAccessEpoch,
    ): PurchaseResult<Long> = withAccess(PurchaseResult.Unavailable, epoch) { api.mutateCategory(it.token, id, command) }

    private suspend fun current(access: Access): Boolean {
        val latest = session()
        val home = homeAccess.value
        return latest != null && latest.token == access.token && latest.accountId == access.account && latest.homeId == access.home &&
            !home.blocked && !latest.purchasesBlocked && home.epoch === access.epoch
    }

    private suspend fun <T> withAccess(
        fallback: T,
        expectedEpoch: PurchaseAccessEpoch? = null,
        action: suspend (Access) -> T,
    ): T {
        val local = session() ?: return fallback
        val token = local.token ?: return fallback
        val home = local.homeId ?: return fallback
        val account = local.accountId ?: return fallback
        val state = homeAccess.value
        if (state.blocked || local.purchasesBlocked || (expectedEpoch != null && expectedEpoch !== state.epoch)) return fallback
        val access = Access(local, token, account, home, state.epoch)
        return try {
            val result = action(access)
            if (current(access)) result else fallback
        } catch (_: SQLiteException) {
            logCacheError()
            fallback
        }
    }

    private data class Access(
        val session: LocalSession,
        val token: String,
        val account: Long,
        val home: Long,
        val epoch: PurchaseAccessEpoch,
    )
}
