package app.rutina.feature.purchases.data

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseHomeAccess
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.YearMonth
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
    private val setOfflineAccess: suspend (LocalSession, Boolean, PurchaseHomeAccess) -> Boolean,
    private val logError: (String) -> Unit,
    val homeAccess: StateFlow<PurchaseHomeAccess>,
    private val now: () -> Instant = Instant::now,
) {
    // Order exchange and direct confirmations through their Room writes and UI publication.
    private val operations = Mutex()

    @Volatile private var completedRefresh: CompletedRefresh? = null

    private data class CompletedRefresh(
        val access: LocalSession,
        val month: YearMonth?,
        val result: PurchaseResult<Unit>,
    )

    suspend fun refresh(
        loadCached: Boolean,
        onCached: (PurchaseSnapshot) -> Unit,
        requestedMonth: YearMonth? = null,
        onResult: suspend (PurchaseOperationResult<PurchaseSnapshot>) -> Unit,
    ) {
        val observed = completedRefresh
        ordered(onResult) { access ->
            if (access.offlineAllowed && !homeAccess.value.blocked) {
                if (requestedMonth != null) cacheOperation("viewed") { cache.viewed(access.owner(), requestedMonth, now()) }
                if (loadCached) {
                    val snapshot = cacheOperation("read") { cache.read(access.owner()) }
                    if (snapshot?.refreshedAt != null && session() == access && !homeAccess.value.blocked) onCached(snapshot)
                }
            }
            val shared = completedRefresh?.takeIf { it !== observed && it.access.matches(access) && it.month == requestedMonth }
            val result =
                shared?.result ?: synchronize(access, requestedMonth).also {
                    completedRefresh = CompletedRefresh(access, requestedMonth, it)
                }
            val snapshot: PurchaseResult<PurchaseSnapshot> =
                when (result) {
                    is PurchaseResult.Success -> {
                        if (homeAccess.value.blocked || !isCurrent(access)) {
                            PurchaseResult.Unavailable
                        } else {
                            cacheOperation("read") { cache.read(access.owner()) }?.let { PurchaseResult.Success(it) }
                                ?: PurchaseResult.Unavailable
                        }
                    }

                    is PurchaseResult.Rejected -> {
                        result
                    }

                    PurchaseResult.Unavailable -> {
                        PurchaseResult.Unavailable
                    }

                    PurchaseResult.Unknown -> {
                        PurchaseResult.Unknown
                    }
                }
            PurchaseOperationResult(snapshot)
        }
    }

    suspend fun retryBackgroundRefresh(): Boolean {
        if (session() == null) return false
        var retry = false
        refresh(loadCached = false, onCached = {}) { (result) ->
            retry =
                when (result) {
                    is PurchaseResult.Rejected -> result.code == ErrorCode.DATABASE_UNAVAILABLE || result.code == ErrorCode.INTERNAL_ERROR
                    PurchaseResult.Unavailable, PurchaseResult.Unknown -> session() != null
                    is PurchaseResult.Success -> false
                }
        }
        return retry
    }

    private suspend fun synchronize(
        access: LocalSession,
        requestedMonth: YearMonth?,
    ): PurchaseResult<Unit> {
        val expectedHome = homeAccess.value
        val owner = access.owner()
        val position = cacheOperation("position") { cache.position(owner) } ?: return PurchaseResult.Unavailable
        val request = position.request(owner, access.offlineAllowed && !expectedHome.blocked, requestedMonth, now())
        val result = remote.sync(request)
        if (!isCurrent(access)) return PurchaseResult.Unavailable
        return when (result) {
            is PurchaseResult.Success -> {
                if (homeAccess.value !== expectedHome) return PurchaseResult.Unavailable
                if (!request.accepts(result.value, owner.homeId)) return PurchaseResult.Unknown
                val applied = cacheOperation("apply") { cache.apply(owner, result.value, requestedMonth, now()) } != null
                if (applied && setOfflineAccess(access, true, expectedHome)) PurchaseResult.Success(Unit) else PurchaseResult.Unavailable
            }

            is PurchaseResult.Rejected -> {
                if (result.code == ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) setOfflineAccess(access, false, expectedHome)
                result
            }

            PurchaseResult.Unavailable -> {
                PurchaseResult.Unavailable
            }

            PurchaseResult.Unknown -> {
                PurchaseResult.Unknown
            }
        }
    }

    suspend fun form(): PurchaseResult<PurchaseOptions> = requestWhileConfigured(remote::form)

    suspend fun issueSubmission(): PurchaseResult<UUID> = requestWhileConfigured(remote::issueSubmission)

    private suspend fun <T> requestWhileConfigured(call: suspend () -> PurchaseResult<T>): PurchaseResult<T> {
        val access = session() ?: return PurchaseResult.Unavailable
        val expectedHome = homeAccess.value
        if (expectedHome.blocked) return PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
        val result = call()
        if (!isCurrent(access)) return PurchaseResult.Unavailable
        if (homeAccess.value !== expectedHome && result is PurchaseResult.Success) return PurchaseResult.Unavailable
        return result
    }

    suspend fun details(
        purchaseId: Long,
        onResult: suspend (PurchaseOperationResult<PurchaseDetails>) -> Unit,
    ) = ordered(onResult) { access ->
        if (homeAccess.value.blocked) {
            return@ordered PurchaseOperationResult(
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED),
            )
        }
        val result = remote.details(purchaseId)
        if (!isCurrent(access) || (homeAccess.value.blocked && result is PurchaseResult.Success)) {
            return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        }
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
        if (homeAccess.value.blocked) {
            return@ordered PurchaseOperationResult(
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED),
            )
        }
        val result = remote.create(id, purchase)
        finishMutation(access, result) { ConfirmedPurchase(it.id, it) }
    }

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
        expectedGeneration: UUID?,
        onResult: suspend (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = ordered(onResult) { access ->
        if (homeAccess.value.blocked) {
            return@ordered PurchaseOperationResult(
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED),
            )
        }
        val result = remote.edit(purchaseId, expectedVersion, id, purchase, expectedGeneration)
        finishMutation(access, result, missingId = purchaseId) { ConfirmedPurchase(purchaseId, it.details?.purchase) }
    }

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        expectedGeneration: UUID?,
        onResult: suspend (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = ordered(onResult) { access ->
        if (homeAccess.value.blocked) {
            return@ordered PurchaseOperationResult(
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED),
            )
        }
        val result = remote.delete(purchaseId, expectedVersion, id, expectedGeneration)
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
        if (!isCurrent(access) || (homeAccess.value.blocked && result is PurchaseResult.Success)) {
            return PurchaseOperationResult(PurchaseResult.Unavailable)
        }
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
