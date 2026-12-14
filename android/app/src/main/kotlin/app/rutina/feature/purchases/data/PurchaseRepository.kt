package app.rutina.feature.purchases.data

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.LocalSession
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.finance.data.FinanceChange
import app.rutina.feature.finance.data.RefundChange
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
    val alreadyPurchased: Boolean = false,
    val details: PurchaseDetails? = null,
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
    val replacementGeneration: StateFlow<UUID?>,
    private val confirmGeneration: suspend (LocalSession, PurchaseAccessEpoch, UUID) -> Boolean,
    private val now: () -> Instant = Instant::now,
) {
    // Order exchange and direct confirmations through their Room writes and UI publication.
    private val operations = Mutex()

    fun isCurrentGeneration(generation: UUID?): Boolean = replacementGeneration.value?.let { it == generation } ?: true

    @Volatile private var completedRefresh: CompletedRefresh? = null

    private data class CompletedRefresh(
        val access: LocalSession,
        val homeEpoch: PurchaseAccessEpoch,
        val generation: UUID?,
        val month: YearMonth?,
        val range: PurchaseMonthRange?,
        val result: PurchaseResult<Unit>,
    )

    suspend fun refresh(
        loadCached: Boolean,
        onCached: (PurchaseSnapshot) -> Unit,
        requestedMonth: YearMonth? = null,
        requestedRange: PurchaseMonthRange? = null,
        onResult: (PurchaseOperationResult<PurchaseSnapshot>) -> Unit,
    ) {
        val observed = completedRefresh
        ordered({ response ->
            val snapshot = (response.result as? PurchaseResult.Success)?.value
            onResult(
                if (snapshot != null && !isCurrentGeneration(snapshot.position.generation)) {
                    PurchaseOperationResult(PurchaseResult.Unavailable)
                } else {
                    response
                },
            )
        }, reportStale = true) { access, expectedHome ->
            if (access.offlineAllowed && !expectedHome.blocked) {
                if (requestedMonth != null) cacheOperation("viewed") { cache.viewed(access.owner(), requestedMonth, now()) }
                if (loadCached) {
                    val snapshot = cacheOperation("read") { cache.read(access.owner()) }
                    val latest = session()
                    if (snapshot?.refreshedAt != null && latest?.matches(access) == true && latest.offlineAllowed &&
                        isCurrentGeneration(snapshot.position.generation)
                    ) {
                        synchronized(homeAccess) {
                            if (homeAccess.value === expectedHome && isCurrentGeneration(snapshot.position.generation)) {
                                onCached(if (latest.categoryOfflineAllowed) snapshot else snapshot.copy(categories = null))
                            }
                        }
                    }
                }
            }
            val shared =
                completedRefresh?.takeIf {
                    access.offlineAllowed && it !== observed && it.access.matches(access) && it.homeEpoch === expectedHome.epoch &&
                        it.generation == replacementGeneration.value && it.month == requestedMonth && it.range == requestedRange
                }
            val result =
                shared?.result ?: synchronize(access, expectedHome, requestedMonth, requestedRange).also {
                    if (it is PurchaseResult.Success) {
                        completedRefresh =
                            CompletedRefresh(access, expectedHome.epoch, replacementGeneration.value, requestedMonth, requestedRange, it)
                    }
                }
            val snapshot: PurchaseResult<PurchaseSnapshot> =
                when (result) {
                    is PurchaseResult.Success -> {
                        if (homeAccess.value.blocked || !isCurrent(access)) {
                            PurchaseResult.Unavailable
                        } else {
                            cacheOperation("read") { cache.read(access.owner()) }
                                ?.takeIf { isCurrentGeneration(it.position.generation) }
                                ?.let { PurchaseResult.Success(it) }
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

    suspend fun reportViewed(
        range: PurchaseMonthRange,
        snapshot: PurchaseSnapshot,
        home: PurchaseHomeAccess,
    ) {
        ordered<Unit>(onResult = {}, initiatedHome = home) { access, _ ->
            if (access.offlineAllowed && !home.blocked) {
                cacheOperation("report_viewed") {
                    cache.reportViewed(access.owner(), range, snapshot.position.generation, now())
                }
            }
            PurchaseOperationResult(PurchaseResult.Success(Unit))
        }
    }

    suspend fun canPublishReport(
        snapshot: PurchaseSnapshot,
        access: PurchaseHomeAccess,
    ): Boolean {
        var confirmed = false
        ordered<Unit>(onResult = { confirmed = it.result is PurchaseResult.Success }, initiatedHome = access) { local, home ->
            val position =
                if (local.offlineAllowed && !home.blocked) cacheOperation("report_position") { cache.position(local.owner()) } else null
            val sameGeneration =
                position?.generation != null && position.generation == snapshot.position.generation &&
                    isCurrentGeneration(position.generation)
            PurchaseOperationResult(if (sameGeneration) PurchaseResult.Success(Unit) else PurchaseResult.Unavailable)
        }
        return confirmed && isCurrentGeneration(snapshot.position.generation)
    }

    suspend fun cachedReportMonth(): YearMonth? {
        var month: YearMonth? = null
        ordered<YearMonth>(onResult = { month = (it.result as? PurchaseResult.Success)?.value }) { access, home ->
            val position =
                if (access.offlineAllowed && !home.blocked) cacheOperation("position") { cache.position(access.owner()) } else null
            val current = position?.homeTimeZone?.let { YearMonth.from(now().atZone(it)) } ?: position?.currentMonth
            PurchaseOperationResult(current?.let { PurchaseResult.Success(it) } ?: PurchaseResult.Unavailable)
        }
        return month
    }

    suspend fun refreshCategories(): PurchaseResult<CategoryCatalog> {
        var result: PurchaseResult<CategoryCatalog> = PurchaseResult.Unavailable
        refresh(loadCached = false, onCached = {}) {
            result =
                when (val outcome = it.result) {
                    is PurchaseResult.Success -> {
                        val catalog = outcome.value.categories
                        if (catalog == null) PurchaseResult.Unavailable else PurchaseResult.Success(catalog)
                    }

                    is PurchaseResult.Rejected -> {
                        outcome
                    }

                    PurchaseResult.Unavailable -> {
                        PurchaseResult.Unavailable
                    }

                    PurchaseResult.Unknown -> {
                        PurchaseResult.Unknown
                    }
                }
        }
        return result
    }

    suspend fun retryBackgroundRefresh(): Boolean {
        if (session() == null) return false
        var result: PurchaseResult<PurchaseSnapshot> = PurchaseResult.Unavailable
        refresh(loadCached = false, onCached = {}) { result = it.result }
        return when (val outcome = result) {
            is PurchaseResult.Rejected -> outcome.code == ErrorCode.DATABASE_UNAVAILABLE || outcome.code == ErrorCode.INTERNAL_ERROR
            PurchaseResult.Unavailable, PurchaseResult.Unknown -> session() != null
            is PurchaseResult.Success -> false
        }
    }

    private suspend fun synchronize(
        access: LocalSession,
        expectedHome: PurchaseHomeAccess,
        requestedMonth: YearMonth?,
        requestedRange: PurchaseMonthRange? = null,
    ): PurchaseResult<Unit> {
        val owner = access.owner()
        val position = cacheOperation("position") { cache.position(owner) } ?: return PurchaseResult.Unavailable
        val request =
            position.request(
                owner,
                access.offlineAllowed && !expectedHome.blocked && isCurrentGeneration(position.generation),
                requestedMonth,
                now(),
                requestedRange,
                allowCategoryDelta =
                    access.categoryOfflineAllowed && !expectedHome.blocked && isCurrentGeneration(position.categoryCursor?.generation),
            )
        val result = remote.sync(request)
        if (!isCurrent(access)) return PurchaseResult.Unavailable
        return when (result) {
            is PurchaseResult.Success -> {
                if (homeAccess.value !== expectedHome) return PurchaseResult.Unavailable
                if (!request.accepts(result.value, owner.homeId)) return PurchaseResult.Unknown
                val generation = result.value.generation
                if (!confirmGeneration(access, expectedHome.epoch, generation)) return PurchaseResult.Unavailable
                val applied = cacheOperation("apply") { cache.apply(owner, result.value, requestedMonth, now(), requestedRange) } != null
                if (applied && setOfflineAccess(access.copy(generation = generation), true, expectedHome)) {
                    PurchaseResult.Success(Unit)
                } else {
                    PurchaseResult.Unavailable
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

    suspend fun form(onResult: (PurchaseResult<PurchaseOptions>) -> Unit) {
        val access = session()
        val expectedHome = homeAccess.value
        val result = requestWhileConfigured(access, expectedHome, remote::form)
        currentCoroutineContext().ensureActive()
        synchronized(homeAccess) {
            if (homeAccess.value.epoch === expectedHome.epoch) onResult(currentResult(expectedHome, result))
        }
    }

    suspend fun issueSubmission(expectedHome: PurchaseHomeAccess): PurchaseResult<UUID> {
        val result = requestWhileConfigured(session(), expectedHome, remote::issueSubmission)
        currentCoroutineContext().ensureActive()
        return result
    }

    private suspend fun <T> requestWhileConfigured(
        access: LocalSession?,
        expectedHome: PurchaseHomeAccess,
        call: suspend () -> PurchaseResult<T>,
    ): PurchaseResult<T> {
        if (access == null) return PurchaseResult.Unavailable
        if (homeAccess.value !== expectedHome) return currentResult(expectedHome, PurchaseResult.Unavailable)
        if (expectedHome.blocked) return PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED)
        val generation = replacementGeneration.value
        val result = call()
        if (!isCurrent(access) || replacementGeneration.value != generation) return PurchaseResult.Unavailable
        return currentResult(expectedHome, result)
    }

    suspend fun incomeDetails(
        id: Long,
        generation: UUID,
        expectedHome: PurchaseHomeAccess,
    ) = requestWhileConfigured(session(), expectedHome) { remote.incomeDetails(id, generation) }

    suspend fun mutateFinance(
        id: UUID,
        change: FinanceChange,
        expectedHome: PurchaseHomeAccess,
    ): PurchaseResult<Unit> =
        operations.withLock {
            requestWhileConfigured(session(), expectedHome) { remote.mutateFinance(id, change) }
        }

    suspend fun refundDetails(
        purchaseId: Long,
        refundId: Long,
        generation: UUID,
        expectedHome: PurchaseHomeAccess,
    ) = requestWhileConfigured(session(), expectedHome) { remote.refundDetails(purchaseId, refundId, generation) }

    suspend fun refundPurchase(
        purchaseId: Long,
        expectedHome: PurchaseHomeAccess,
    ) = requestWhileConfigured(session(), expectedHome) { remote.details(purchaseId) }

    suspend fun mutateRefund(
        id: UUID,
        change: RefundChange,
        expectedHome: PurchaseHomeAccess,
    ): PurchaseResult<Long> =
        operations.withLock {
            requestWhileConfigured(session(), expectedHome) { remote.mutateRefund(id, change) }
        }

    suspend fun details(
        purchaseId: Long,
        onResult: (PurchaseOperationResult<PurchaseDetails>) -> Unit,
    ) = ordered({ response ->
        val generation = (response.result as? PurchaseResult.Success)?.value?.generation
        if (generation != null && !isCurrentGeneration(generation)) {
            onResult(PurchaseOperationResult(PurchaseResult.Unavailable))
        } else {
            onResult(response)
        }
    }) { access, expectedHome ->
        if (expectedHome.blocked) {
            return@ordered PurchaseOperationResult(
                PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED),
            )
        }
        val before = replacementGeneration.value
        val result = remote.details(purchaseId)
        if (!isCurrent(access) || homeAccess.value !== expectedHome) {
            return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        }
        val generation = (result as? PurchaseResult.Success)?.value?.generation
        if (before != replacementGeneration.value) return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        if (generation != null && before != null && generation != before) {
            if (confirmGeneration(access, expectedHome.epoch, generation)) {
                val current = session()?.takeIf { it.matches(access) }
                if (current != null) synchronize(current, expectedHome, requestedMonth = null)
            }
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

    suspend fun taskPurchases(
        taskId: Long,
        onCached: (TaskPurchases) -> Unit,
        onResult: (PurchaseOperationResult<TaskPurchases>) -> Unit,
    ) = ordered({ response ->
        val generation = (response.result as? PurchaseResult.Success)?.value?.target?.generation
        if (generation != null && !isCurrentGeneration(generation)) {
            onResult(PurchaseOperationResult(PurchaseResult.Unavailable))
        } else {
            onResult(response)
        }
    }, reportStale = true) { access, home ->
        if (home.blocked) return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        val owner = access.owner()
        val cached =
            if (access.offlineAllowed) {
                cacheOperation("read_task_purchases") { cache.taskPurchases(owner, taskId, now()) }
                    ?.takeIf { isCurrent(access) && isCurrentGeneration(it.target.generation) }
            } else {
                null
            }
        if (cached != null) {
            synchronized(homeAccess) {
                if (homeAccess.value === home && isCurrentGeneration(cached.target.generation)) onCached(cached)
            }
        }
        val initial = remote.taskPurchases(taskId, cached?.digest)
        val generation = (initial as? PurchaseResult.Success)?.value?.target?.generation
        val position = cacheOperation("position") { cache.position(owner) }
        val result =
            if (generation != null && (position?.generation != generation || !isCurrentGeneration(generation))) {
                when (val synced = synchronize(access, home, requestedMonth = null)) {
                    is PurchaseResult.Success -> remote.taskPurchases(taskId)
                    is PurchaseResult.Rejected -> synced
                    else -> PurchaseResult.Unavailable
                }
            } else {
                initial
            }
        if (result !is PurchaseResult.Success) return@ordered PurchaseOperationResult(result)
        val current = cacheOperation("position") { cache.position(owner) }
        val received = result.value.target.generation
        if (!isCurrent(access) || homeAccess.value !== home || !isCurrentGeneration(received) || current?.generation != received) {
            return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        }
        if (result.value.unchanged) {
            val confirmed =
                cached?.takeIf { it.target.generation == received && it.digest == result.value.digest }
                    ?: return@ordered PurchaseOperationResult(PurchaseResult.Unknown)
            return@ordered PurchaseOperationResult(PurchaseResult.Success(confirmed))
        }
        val written = cacheOperation("save_task_purchases") { cache.saveTaskPurchases(owner, result.value, now()) } != null
        PurchaseOperationResult(result, cacheWriteFailed = !written)
    }

    suspend fun taskPurchaseChoices(
        taskId: Long,
        after: Long,
        generation: UUID,
        onResult: (PurchaseOperationResult<PurchaseChoices>) -> Unit,
    ) = ordered(onResult, reportStale = true) { access, home ->
        val result = requestWhileConfigured(access, home) { remote.taskPurchaseChoices(taskId, after) }
        if (result is PurchaseResult.Success && (result.value.generation != generation || !isCurrentGeneration(generation))) {
            synchronize(access, home, requestedMonth = null)
            PurchaseOperationResult(PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT))
        } else {
            PurchaseOperationResult(result)
        }
    }

    suspend fun compareTaskLinkPurchases(
        ids: List<Long>,
        generation: UUID,
        onResult: (PurchaseOperationResult<Map<Long, PurchaseDetails?>>) -> Unit,
    ) = ordered(onResult, reportStale = true) { access, home ->
        val latest = mutableMapOf<Long, PurchaseDetails?>()
        for (id in ids) {
            when (val result = requestWhileConfigured(access, home) { remote.details(id) }) {
                is PurchaseResult.Success -> {
                    if (result.value.generation != generation || !isCurrentGeneration(generation)) {
                        synchronize(access, home, requestedMonth = null)
                        return@ordered PurchaseOperationResult(PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT))
                    }
                    latest[id] = result.value
                }

                PurchaseResult.Rejected(ErrorCode.PURCHASE_NOT_FOUND) -> {
                    latest[id] = null
                }

                is PurchaseResult.Rejected -> {
                    return@ordered PurchaseOperationResult(result)
                }

                PurchaseResult.Unknown -> {
                    return@ordered PurchaseOperationResult(PurchaseResult.Unknown)
                }

                PurchaseResult.Unavailable -> {
                    return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
                }
            }
        }
        PurchaseOperationResult(PurchaseResult.Success(latest))
    }

    suspend fun changeTaskLinks(
        id: UUID,
        command: PurchaseLinkChange,
        expectedHome: PurchaseHomeAccess,
        onResult: (PurchaseOperationResult<Unit>) -> Unit,
    ) = ordered(onResult, initiatedHome = expectedHome, reportStale = true) { access, home ->
        if (home.blocked) return@ordered PurchaseOperationResult(PurchaseResult.Unavailable)
        if (!isCurrentGeneration(command.target.generation)) {
            return@ordered PurchaseOperationResult(PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT))
        }
        val result = remote.changeTaskLinks(id, command)
        if (result is PurchaseResult.Success && isCurrent(access) && homeAccess.value === home) {
            synchronize(access, home, requestedMonth = null)
        }
        if (isCurrentGeneration(command.target.generation)) {
            PurchaseOperationResult(result)
        } else {
            PurchaseOperationResult(PurchaseResult.Rejected(ErrorCode.PURCHASE_VERSION_CONFLICT))
        }
    }

    suspend fun create(
        id: UUID,
        purchase: NewPurchase,
        expectedHome: PurchaseHomeAccess,
        onAdmitted: () -> Unit,
        onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = mutate(expectedHome, onAdmitted, onResult) { access, home ->
        val result = remote.create(id, purchase)
        finishMutation(access, home, result) { ConfirmedPurchase(it.id, it) }
    }

    suspend fun edit(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        purchase: NewPurchase,
        expectedGeneration: UUID?,
        expectedHome: PurchaseHomeAccess,
        onAdmitted: () -> Unit,
        onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = mutate(expectedHome, onAdmitted, onResult) { access, home ->
        val result = remote.edit(purchaseId, expectedVersion, id, purchase, expectedGeneration)
        finishMutation(access, home, result, missingId = purchaseId) { ConfirmedPurchase(purchaseId, it.details?.purchase) }
    }

    suspend fun transition(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        generation: UUID,
        confirmation: ConfirmPurchase?,
        expectedHome: PurchaseHomeAccess,
        onAdmitted: () -> Unit,
        onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = mutate(expectedHome, onAdmitted, onResult) { access, home ->
        val result = remote.transition(purchaseId, expectedVersion, id, generation, confirmation)
        finishMutation(access, home, result, missingId = purchaseId) {
            ConfirmedPurchase(purchaseId, it.details?.purchase, it.alreadyPurchased, it.details)
        }
    }

    suspend fun delete(
        purchaseId: Long,
        expectedVersion: Long,
        id: UUID,
        expectedGeneration: UUID?,
        expectedHome: PurchaseHomeAccess,
        onAdmitted: () -> Unit,
        onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
    ) = mutate(expectedHome, onAdmitted, onResult) { access, home ->
        val result = remote.delete(purchaseId, expectedVersion, id, expectedGeneration)
        finishMutation(access, home, result, missingId = purchaseId) { ConfirmedPurchase(purchaseId, null) }
    }

    private suspend fun mutate(
        expectedHome: PurchaseHomeAccess,
        onAdmitted: () -> Unit,
        onResult: (PurchaseOperationResult<ConfirmedPurchase>) -> Unit,
        operation: suspend (LocalSession, PurchaseHomeAccess) -> PurchaseOperationResult<ConfirmedPurchase>,
    ) = ordered(onResult, expectedHome) { access, home ->
        currentCoroutineContext().ensureActive()
        val admitted =
            synchronized(homeAccess) {
                if (homeAccess.value !== home || home.blocked) {
                    false
                } else {
                    onAdmitted()
                    true
                }
            }
        if (admitted) {
            val generation = replacementGeneration.value
            val response = operation(access.copy(generation = generation), home)
            if (replacementGeneration.value == generation) response else PurchaseOperationResult(PurchaseResult.Unknown)
        } else {
            PurchaseOperationResult(PurchaseResult.Rejected(ErrorCode.PURCHASE_HOME_NOT_CONFIGURED))
        }
    }

    private suspend fun <T> ordered(
        onResult: (PurchaseOperationResult<T>) -> Unit,
        initiatedHome: PurchaseHomeAccess? = null,
        reportStale: Boolean = false,
        operation: suspend (LocalSession, PurchaseHomeAccess) -> PurchaseOperationResult<T>,
    ) {
        val expected = session()
        val home = initiatedHome ?: homeAccess.value
        operations.withLock {
            val current = session()?.takeIf { expected != null && it.matches(expected) }
            val activeHome = homeAccess.value
            val result =
                if (current == null || activeHome.epoch !== home.epoch || (initiatedHome != null && activeHome !== home)) {
                    PurchaseOperationResult(PurchaseResult.Unavailable)
                } else {
                    operation(current, activeHome)
                }
            currentCoroutineContext().ensureActive()
            synchronized(homeAccess) {
                if (reportStale || homeAccess.value.epoch === home.epoch) {
                    val published = currentResult(home, result.result)
                    onResult(if (published === result.result) result else PurchaseOperationResult(published))
                }
            }
        }
    }

    private fun <T> currentResult(
        expected: PurchaseHomeAccess,
        result: PurchaseResult<T>,
    ): PurchaseResult<T> {
        val current = homeAccess.value
        val stale = current.epoch !== expected.epoch
        return when {
            current.blocked && (stale || result is PurchaseResult.Success) -> {
                PurchaseResult.Rejected(
                    ErrorCode.PURCHASE_HOME_NOT_CONFIGURED,
                )
            }

            stale -> {
                PurchaseResult.Unavailable
            }

            else -> {
                result
            }
        }
    }

    private suspend fun <T> finishMutation(
        access: LocalSession,
        expectedHome: PurchaseHomeAccess,
        result: PurchaseResult<T>,
        missingId: Long? = null,
        confirmed: (T) -> ConfirmedPurchase,
    ): PurchaseOperationResult<ConfirmedPurchase> {
        if (!isCurrent(access) || homeAccess.value !== expectedHome || replacementGeneration.value != access.generation) {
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
