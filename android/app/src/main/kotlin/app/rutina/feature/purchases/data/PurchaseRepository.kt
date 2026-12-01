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
    val purchase: Purchase,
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
    private val writes = Mutex()
    private var pendingRefresh: PendingRefresh? = null

    suspend fun cached(): PurchaseSnapshot? {
        val access = session()?.takeIf { it.offlineAllowed } ?: return null
        val snapshot = cacheOperation("read") { cache.read(access.owner()) } ?: return null
        return snapshot.takeIf { it.refreshedAt != null && session() == access }
    }

    suspend fun refresh(onApplied: (PurchaseSnapshot) -> Unit): PurchaseResult<Unit> {
        val access = session() ?: return PurchaseResult.Unavailable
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

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
    ): PurchaseResult<ConfirmedPurchase> {
        val access = session() ?: return PurchaseResult.Unavailable
        return when (val result = remote.create(id, purchase)) {
            is PurchaseResult.Success -> {
                writes.withLock {
                    if (!isCurrent(access)) return PurchaseResult.Unavailable
                    pendingRefresh?.takeIf { it.access.token == access.token }?.confirmed?.add(result.value)
                    val cached = cacheOperation("save") { cache.save(access.owner(), result.value) } != null
                    PurchaseResult.Success(ConfirmedPurchase(result.value, cached))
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

    private suspend fun applyList(
        refresh: PendingRefresh,
        list: List<Purchase>,
        onApplied: (PurchaseSnapshot) -> Unit,
    ): PurchaseResult<Unit> =
        writes.withLock {
            val access = refresh.access
            if (pendingRefresh !== refresh || !isCurrent(access)) return PurchaseResult.Unavailable
            val snapshot = PurchaseSnapshot(orderedPurchases(list + refresh.confirmed), now())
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
        val confirmed: MutableList<Purchase> = mutableListOf(),
    )
}

private fun LocalSession.owner(): PurchaseOwner = PurchaseOwner(checkNotNull(accountId), checkNotNull(homeId))

internal fun orderedPurchases(purchases: List<Purchase>): List<Purchase> =
    purchases.distinctBy(Purchase::id).sortedWith(compareByDescending<Purchase> { it.purchasedOn }.thenByDescending { it.id })
