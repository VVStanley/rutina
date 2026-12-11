package app.rutina.feature.purchases.data

import android.database.sqlite.SQLiteException
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

internal interface CategoryData {
    suspend fun cached(): CategoryCatalog?

    suspend fun refresh(through: PurchaseCachePosition? = null): PurchaseResult<CategoryCatalog>

    suspend fun issue(
        epoch: PurchaseAccessEpoch,
        generation: UUID,
    ): PurchaseResult<UUID>

    suspend fun mutate(
        id: UUID,
        command: CategoryCommand,
        epoch: PurchaseAccessEpoch,
        generation: UUID,
    ): PurchaseResult<Long>
}

internal class CategoryRepository(
    private val api: PurchaseApi,
    private val cache: CategoryCache,
    private val session: suspend () -> LocalSession?,
    private val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val replacementGeneration: StateFlow<UUID?>,
    private val exchange: suspend () -> PurchaseResult<CategoryCatalog>,
    private val logCacheError: () -> Unit,
) : CategoryData {
    override suspend fun cached(): CategoryCatalog? =
        withAccess(null) { access ->
            if (access.session.categoryOfflineAllowed) cache.catalog(access.account, access.home) else null
        }?.takeIf { currentGeneration(it.cursor.generation) }

    override suspend fun refresh(through: PurchaseCachePosition?): PurchaseResult<CategoryCatalog> {
        if (through == null) return exchange()
        val catalog = cached()
        return if (catalog != null && catalog.cursor.generation == through.generation &&
            through.revision?.let { catalog.cursor.revision >= it } == true
        ) {
            PurchaseResult.Success(catalog)
        } else {
            PurchaseResult.Unavailable
        }
    }

    override suspend fun issue(
        epoch: PurchaseAccessEpoch,
        generation: UUID,
    ): PurchaseResult<UUID> = withAccess(PurchaseResult.Unavailable, epoch, generation) { api.issueCategorySubmission(it.token) }

    override suspend fun mutate(
        id: UUID,
        command: CategoryCommand,
        epoch: PurchaseAccessEpoch,
        generation: UUID,
    ): PurchaseResult<Long> = withAccess(PurchaseResult.Unavailable, epoch, generation) { api.mutateCategory(it.token, id, command) }

    private fun currentGeneration(generation: UUID): Boolean = replacementGeneration.value?.let { it == generation } ?: true

    private suspend fun current(access: Access): Boolean {
        val latest = session()
        val home = homeAccess.value
        return latest != null && latest.token == access.token && latest.accountId == access.account && latest.homeId == access.home &&
            !home.blocked && !latest.purchasesBlocked && home.epoch === access.epoch
    }

    private suspend fun <T> withAccess(
        fallback: T,
        expectedEpoch: PurchaseAccessEpoch? = null,
        expectedGeneration: UUID? = null,
        action: suspend (Access) -> T,
    ): T {
        val local = session() ?: return fallback
        val token = local.token ?: return fallback
        val home = local.homeId ?: return fallback
        val account = local.accountId ?: return fallback
        val state = homeAccess.value
        if (state.blocked || local.purchasesBlocked || (expectedEpoch != null && expectedEpoch !== state.epoch)) return fallback
        if (expectedGeneration != null && !currentGeneration(expectedGeneration)) return fallback
        val access = Access(local, token, account, home, state.epoch)
        return try {
            val result = action(access)
            if (current(access) && (expectedGeneration == null || currentGeneration(expectedGeneration))) result else fallback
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
