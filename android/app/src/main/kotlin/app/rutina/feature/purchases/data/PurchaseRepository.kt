package app.rutina.feature.purchases.data

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID

internal data class ConfirmedPurchase(
    val purchaseId: Long,
    val purchase: Purchase?,
)

internal data class PurchaseOperationResult<out T>(
    val result: PurchaseResult<T>,
    val cacheWriteFailed: Boolean = false,
)

internal class PurchaseRepository(
    private val remote: PurchaseRemote,
    private val cache: PurchaseCache,
    private val session: suspend () -> LocalSession?,
    private val setOfflineAccess: suspend (LocalSession, Boolean) -> Boolean,
    private val logError: (String) -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    // The list has no row versions. Order requests through cache and UI publication.
    private val operations = Mutex()

    suspend fun refresh(
        loadCached: Boolean,
        onCached: (PurchaseSnapshot) -> Unit,
        onResult: suspend (PurchaseOperationResult<PurchaseSnapshot>) -> Unit,
    ) = ordered(onResult) { access ->
        if (loadCached && access.offlineAllowed) {
            val snapshot = cacheOperation("read") { cache.read(access.owner()) }
            if (snapshot?.refreshedAt != null && session() == access) onCached(snapshot)
        }
        val result = remote.list()
        if (!isCurrent(access)) return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        when (result) {
            is PurchaseResult.Success -> {
                val snapshot = PurchaseSnapshot(orderedPurchases(result.value), now())
                val replaced = cacheOperation("replace") { cache.replace(access.owner(), snapshot) } != null
                if (replaced && setOfflineAccess(access, true)) {
                    PurchaseOperationResult(PurchaseResult.Success(snapshot))
                } else {
                    PurchaseOperationResult(PurchaseResult.Unavailable)
                }
            }

            is PurchaseResult.Rejected -> {
                if (result.code == ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) setOfflineAccess(access, false)
                PurchaseOperationResult(result)
            }

            PurchaseResult.Unavailable -> {
                PurchaseOperationResult(PurchaseResult.Unavailable)
            }

            PurchaseResult.Unknown -> {
                PurchaseOperationResult(PurchaseResult.Unknown)
            }
        }
    }

    suspend fun form(): PurchaseResult<PurchaseOptions> = remote.form()

    suspend fun issueSubmission(): PurchaseResult<UUID> = remote.issueSubmission()

    suspend fun details(
        purchaseId: Long,
        onResult: suspend (PurchaseOperationResult<PurchaseDetails>) -> Unit,
    ) = ordered(onResult) { access ->
        val result = remote.details(purchaseId)
        if (!isCurrent(access)) return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        val cached =
            when {
                result is PurchaseResult.Success -> cachePurchase(access.owner(), purchaseId, result.value.purchase)
                result == PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) -> cachePurchase(access.owner(), purchaseId, null)
                else -> true
            }
        PurchaseOperationResult(result, cacheWriteFailed = !cached)
    }

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
        onResult: suspend (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = ordered(onResult) { access ->
        val result = remote.create(id, purchase)
        finishMutation(access, result) { ConfirmedPurchase(it.id, it) }
    }

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
        onResult: suspend (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = ordered(onResult) { access ->
        val result = remote.edit(purchaseId, expectedVersion, id, purchase)
        finishMutation(access, result, missingId = purchaseId) { ConfirmedPurchase(purchaseId, it.details?.purchase) }
    }

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        onResult: suspend (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = ordered(onResult) { access ->
        val result = remote.delete(purchaseId, expectedVersion, id)
        finishMutation(access, result, missingId = purchaseId) { ConfirmedPurchase(purchaseId, null) }
    }

    private suspend fun <T> ordered(
        onResult: suspend (PurchaseOperationResult<T>) -> Unit,
        operation: suspend (LocalSession) -> PurchaseOperationResult<T>,
    ) {
        val expected = session()
        operations.withLock {
            val current = session()?.takeIf { expected != null && it.matches(expected) }
            val result =
                if (current == null) PurchaseOperationResult(PurchaseResult.Unavailable) else operation(current)
            currentCoroutineContext().ensureActive()
            onResult(result)
        }
    }

    private suspend fun <T> finishMutation(
        access: LocalSession,
        result: PurchaseResult<T>,
        missingId: Long? = null,
        confirmed: (T) -> ConfirmedPurchase,
    ): PurchaseOperationResult<ConfirmedPurchase> {
        if (!isCurrent(access)) return PurchaseOperationResult(PurchaseResult.Unavailable)
        return when (result) {
            is PurchaseResult.Success -> {
                val change = confirmed(result.value)
                val cached = cachePurchase(access.owner(), change.purchaseId, change.purchase)
                PurchaseOperationResult(PurchaseResult.Success(change), cacheWriteFailed = !cached)
            }

            is PurchaseResult.Rejected -> {
                val cached =
                    if (missingId != null && result.code == ErrorCode.PURCHASE_NOT_FOUND) {
                        cachePurchase(access.owner(), missingId, null)
                    } else {
                        true
                    }
                PurchaseOperationResult(result, cacheWriteFailed = !cached)
            }

            PurchaseResult.Unavailable -> {
                PurchaseOperationResult(PurchaseResult.Unavailable)
            }

            PurchaseResult.Unknown -> {
                PurchaseOperationResult(PurchaseResult.Unknown)
            }
        }
    }

    private suspend fun cachePurchase(
        owner: PurchaseOwner,
        purchaseId: Long,
        purchase: Purchase?,
    ): Boolean =
        if (purchase == null) {
            cacheOperation("remove") { cache.remove(owner, purchaseId) } != null
        } else {
            cacheOperation("save") { cache.save(owner, purchase) } != null
        }

    private suspend fun isCurrent(expected: LocalSession): Boolean = session()?.matches(expected) == true

    private suspend fun <Result> cacheOperation(
        operation: String,
        action: suspend () -> Result,
    ): Result? =
        try {
            action()
        } catch (error: PurchaseCacheException) {
            logError("event=purchase_cache_failed operation=$operation exception_type=${error.cause.javaClass.simpleName}")
            null
        }
}

private fun LocalSession.matches(other: LocalSession): Boolean =
    token == other.token && accountId == other.accountId && homeId == other.homeId

private fun LocalSession.owner(): PurchaseOwner = PurchaseOwner(checkNotNull(accountId), checkNotNull(homeId))

internal fun orderedPurchases(purchases: List<Purchase>): List<Purchase> =
    purchases.distinctBy(Purchase::id).sortedWith(compareByDescending<Purchase> { it.purchasedOn }.thenByDescending { it.id })
