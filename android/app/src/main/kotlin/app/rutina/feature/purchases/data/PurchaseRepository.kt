package app.rutina.feature.purchases.data

import android.database.sqlite.SQLiteException
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

internal data class ConfirmedPurchase(
    val purchaseId: Long,
    val purchase: Purchase?,
    val cached: Boolean,
)

internal class PurchaseRepository(
    private val remote: PurchaseRemote,
    private val cache: PurchaseCache,
    private val session: suspend () -> LocalSession?,
    private val setOfflineAccess: suspend (LocalSession, Boolean) -> Boolean,
    private val logError: (String) -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    // The list has no row versions. Order list and detail reads through cache application.
    private val reads = Mutex()
    private val writes = Mutex()
    private var pendingRefresh: PendingRefresh? = null

    suspend fun cached(): PurchaseSnapshot? {
        val access = session()?.takeIf { it.offlineAllowed } ?: return null
        val snapshot = cacheOperation("read") { cache.read(access.owner()) } ?: return null
        return snapshot.takeIf { it.refreshedAt != null && session() == access }
    }

    suspend fun refresh(onApplied: (PurchaseSnapshot) -> Unit): PurchaseResult<Unit> {
        val access = session() ?: return PurchaseResult.Unavailable
        return reads.withLock {
            if (!isCurrent(access)) return@withLock PurchaseResult.Unavailable
            refreshList(access, onApplied)
        }
    }

    private suspend fun refreshList(
        access: LocalSession,
        onApplied: (PurchaseSnapshot) -> Unit,
    ): PurchaseResult<Unit> {
        val refresh = PendingRefresh(access)
        writes.withLock { pendingRefresh = refresh }
        try {
            return when (val result = remote.list()) {
                is PurchaseResult.Success -> {
                    applyList(refresh, result.value, onApplied)
                }

                is PurchaseResult.Rejected -> {
                    if (result.code == ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) setOfflineAccess(access, false)
                    result
                }

                PurchaseResult.Unavailable -> {
                    PurchaseResult.Unavailable
                }

                PurchaseResult.Unknown -> {
                    PurchaseResult.Unknown
                }
            }
        } finally {
            withContext(NonCancellable) {
                writes.withLock {
                    if (pendingRefresh === refresh) pendingRefresh = null
                }
            }
        }
    }

    suspend fun form(): PurchaseResult<PurchaseOptions> = remote.form()

    suspend fun issueSubmission(): PurchaseResult<UUID> = remote.issueSubmission()

    suspend fun details(purchaseId: Long): PurchaseResult<PurchaseDetails> {
        val access = session() ?: return PurchaseResult.Unavailable
        return reads.withLock {
            if (!isCurrent(access)) return@withLock PurchaseResult.Unavailable
            val result = remote.details(purchaseId)
            writes.withLock {
                if (!isCurrent(access)) return PurchaseResult.Unavailable
                when {
                    result is PurchaseResult.Success -> cachePurchase(access.owner(), purchaseId, result.value.purchase)
                    result == PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) -> cachePurchase(access.owner(), purchaseId, null)
                }
                result
            }
        }
    }

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<ConfirmedPurchase> {
        val access = session() ?: return PurchaseResult.Unavailable
        return when (val result = remote.create(id, purchase)) {
            is PurchaseResult.Success -> {
                writes.withLock {
                    if (!isCurrent(access)) return PurchaseResult.Unavailable
                    PurchaseResult.Success(applyConfirmed(access, result.value.id, result.value))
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
    }

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<ConfirmedPurchase> {
        val access = session() ?: return PurchaseResult.Unavailable
        val result = remote.edit(purchaseId, expectedVersion, id, purchase)
        return finishMutation(access, purchaseId, result) { it.details?.purchase }
    }

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
    ): PurchaseResult<ConfirmedPurchase> {
        val access = session() ?: return PurchaseResult.Unavailable
        return finishMutation(access, purchaseId, remote.delete(purchaseId, expectedVersion, id)) { null }
    }

    private suspend fun <T> finishMutation(
        access: LocalSession,
        purchaseId: Long,
        result: PurchaseResult<T>,
        currentPurchase: (T) -> Purchase?,
    ): PurchaseResult<ConfirmedPurchase> =
        when (result) {
            is PurchaseResult.Success -> {
                writes.withLock {
                    if (!isCurrent(access)) return@withLock PurchaseResult.Unavailable
                    PurchaseResult.Success(applyConfirmed(access, purchaseId, currentPurchase(result.value)))
                }
            }

            is PurchaseResult.Rejected -> {
                if (result.code == ErrorCode.PURCHASE_NOT_FOUND) {
                    writes.withLock {
                        if (isCurrent(access)) applyConfirmed(access, purchaseId, null)
                    }
                }
                result
            }

            PurchaseResult.Unavailable -> {
                PurchaseResult.Unavailable
            }

            PurchaseResult.Unknown -> {
                PurchaseResult.Unknown
            }
        }

    private suspend fun applyConfirmed(
        access: LocalSession,
        purchaseId: Long,
        purchase: Purchase?,
    ): ConfirmedPurchase {
        pendingRefresh?.takeIf { it.access.token == access.token }?.confirmed?.set(purchaseId, purchase)
        return ConfirmedPurchase(purchaseId, purchase, cachePurchase(access.owner(), purchaseId, purchase))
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

    private suspend fun applyList(
        refresh: PendingRefresh,
        list: List<Purchase>,
        onApplied: (PurchaseSnapshot) -> Unit,
    ): PurchaseResult<Unit> =
        writes.withLock {
            val access = refresh.access
            if (pendingRefresh !== refresh || !isCurrent(access)) return PurchaseResult.Unavailable
            val confirmed = refresh.confirmed
            val purchases = list.filterNot { it.id in confirmed } + confirmed.values.filterNotNull()
            val snapshot = PurchaseSnapshot(orderedPurchases(purchases), now())
            cacheOperation("replace") { cache.replace(access.owner(), snapshot) }
                ?: return PurchaseResult.Unavailable
            if (!setOfflineAccess(access, true)) return PurchaseResult.Unavailable
            currentCoroutineContext().ensureActive()
            // Publish before a waiting save can update the list shown to the user.
            onApplied(snapshot)
            PurchaseResult.Success(Unit)
        }

    private suspend fun isCurrent(expected: LocalSession): Boolean =
        session()?.let { current ->
            current.token == expected.token && current.accountId == expected.accountId && current.homeId == expected.homeId
        } == true

    private suspend fun <Result> cacheOperation(
        operation: String,
        action: suspend () -> Result,
    ): Result? =
        try {
            action()
        } catch (error: SQLiteException) {
            logError("event=purchase_cache_failed operation=$operation exception_type=${error.javaClass.simpleName}")
            null
        }

    private class PendingRefresh(
        val access: LocalSession,
        val confirmed: MutableMap<Long, Purchase?> = mutableMapOf(),
    )
}

private fun LocalSession.owner(): PurchaseOwner = PurchaseOwner(checkNotNull(accountId), checkNotNull(homeId))

internal fun orderedPurchases(purchases: List<Purchase>): List<Purchase> =
    purchases.distinctBy(Purchase::id).sortedWith(compareByDescending<Purchase> { it.purchasedOn }.thenByDescending { it.id })
