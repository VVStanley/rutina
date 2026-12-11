package app.rutina.feature.home.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.rutina.core.network.ErrorCode
import app.rutina.feature.home.data.ConfirmedHome
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.FamilyCardDraft
import app.rutina.feature.home.data.FamilyCardKind
import app.rutina.feature.home.data.HomeData
import app.rutina.feature.home.data.HomeResult
import app.rutina.feature.home.data.HomeState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class HomeNotice {
    UNAVAILABLE,
    OUTCOME_UNKNOWN,
    INVALID_BALANCE,
    ALREADY_CONFIGURED,
    TIME_ZONE_MISSING,
    FAMILY_FORBIDDEN,
    CARD_IN_USE,
    CARD_CHANGED,
}

internal data class HomeUiState(
    val home: HomeState? = null,
    val cards: List<FamilyCard> = emptyList(),
    val busy: Boolean = false,
    val loaded: Boolean = false,
    val connected: Boolean = false,
    val cabinet: Boolean = false,
    val notice: HomeNotice? = null,
    val pendingCard: FamilyCardDraft? = null,
    val lastAddedCard: Long? = null,
    val openPurchases: Boolean = false,
)

internal class HomeViewModel(
    private val repository: HomeData,
    replacementGeneration: StateFlow<UUID?>? = null,
) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = mutableState.asStateFlow()
    private var operation: Job? = null
    private var refreshing = false
    private var refreshPending = false
    private var confirmedHome: ConfirmedHome? = null

    init {
        if (replacementGeneration != null) {
            viewModelScope.launch {
                replacementGeneration.collect { generation ->
                    if (generation != null) {
                        confirmedHome = null
                        mutableState.value = mutableState.value.copy(home = null, cards = emptyList(), connected = false)
                        requestRefresh(afterCurrent = true)
                    }
                }
            }
        }
    }

    fun closeSession() {
        operation?.cancel()
        operation = null
        refreshing = false
        refreshPending = false
        confirmedHome = null
        mutableState.value = HomeUiState()
    }

    fun consumePurchaseRoute() {
        mutableState.value = mutableState.value.copy(openPurchases = false)
    }

    fun consumeAddedCard(id: Long): Boolean {
        val current = mutableState.value
        if (current.lastAddedCard != id) return false
        mutableState.value = current.copy(lastAddedCard = null)
        return true
    }

    fun onHomeRestricted() {
        confirmedHome = null
        mutableState.value = mutableState.value.copy(cards = emptyList(), connected = false, openPurchases = false)
        requestRefresh(afterCurrent = true)
    }

    fun openCabinet() {
        mutableState.value = mutableState.value.copy(cabinet = true)
        refresh()
    }

    fun closeCabinet() {
        mutableState.value = mutableState.value.copy(cabinet = false, notice = null)
    }

    fun refresh() = requestRefresh()

    private fun requestRefresh(afterCurrent: Boolean = false) {
        if (operation?.isActive == true) {
            if (afterCurrent || !refreshing) refreshPending = true
            return
        }
        runOperation(refresh = true) {
            readHome()
            if (!readFamily() && mutableState.value.cards.isEmpty() && mutableState.value.notice != HomeNotice.FAMILY_FORBIDDEN) {
                val cached = repository.cachedFamily()
                mutableState.value = mutableState.value.copy(cards = cached)
            }
        }
    }

    fun setup(input: String) {
        val amount = parseOpeningBalance(input)
        if (amount == null) {
            mutableState.value = mutableState.value.copy(notice = HomeNotice.INVALID_BALANCE)
            return
        }
        if (!mutableState.value.connected) return
        runOperation {
            val result = repository.setup(amount)
            when (result) {
                is HomeResult.Success -> {
                    acceptSetup(result.value, amount)
                }

                HomeResult.Unavailable -> {
                    val actual = readHome()
                    if (actual?.state?.accountingStartsOn != null) {
                        acceptSetup(actual, amount)
                    } else {
                        setNotice(HomeNotice.OUTCOME_UNKNOWN)
                    }
                }

                is HomeResult.Rejected -> {
                    setNotice(noticeFor(result.code))
                }
            }
        }
    }

    fun addCard(
        name: String,
        kind: FamilyCardKind,
    ) {
        val state = mutableState.value
        if (!state.connected || state.home?.canManage != true || name.isBlank()) return
        val draft = state.pendingCard ?: FamilyCardDraft(UUID.randomUUID(), name.trim(), kind)
        runOperation {
            mutableState.value = mutableState.value.copy(pendingCard = draft)
            when (val result = repository.add(draft)) {
                is HomeResult.Success -> {
                    mutableState.value = mutableState.value.copy(pendingCard = null, lastAddedCard = result.value.id)
                    updateCard(result.value)
                    readFamily()
                }

                HomeResult.Unavailable -> {
                    setNotice(HomeNotice.OUTCOME_UNKNOWN, connected = false)
                }

                is HomeResult.Rejected -> {
                    mutableState.value = mutableState.value.copy(pendingCard = null)
                    readFamily()
                    setNotice(noticeFor(result.code))
                }
            }
        }
    }

    fun removeCard(id: Long) {
        if (!mutableState.value.connected || mutableState.value.home?.canManage != true) return
        runOperation {
            when (val result = repository.remove(id)) {
                is HomeResult.Success -> {
                    discardCard(id)
                    readFamily()
                }

                HomeResult.Unavailable -> {
                    if (!readFamily() || mutableState.value.cards.any { it.id == id }) {
                        setNotice(HomeNotice.OUTCOME_UNKNOWN)
                    }
                }

                is HomeResult.Rejected -> {
                    readFamily()
                    setNotice(noticeFor(result.code))
                }
            }
        }
    }

    private suspend fun readHome(): ConfirmedHome? =
        when (val result = repository.state()) {
            is HomeResult.Success -> {
                confirmedHome = result.value
                val home = result.value.state
                val previous = mutableState.value
                val completed = previous.home != null && previous.home.accountingStartsOn == null && home.accountingStartsOn != null
                val cards =
                    if (home.accountingStartsOn == null && (!home.canManage || previous.home?.accountingStartsOn != null)) {
                        emptyList()
                    } else {
                        previous.cards
                    }
                mutableState.value =
                    previous.copy(
                        home = home,
                        cards = cards,
                        loaded = true,
                        connected = true,
                        cabinet = previous.cabinet && !completed,
                        openPurchases = previous.openPurchases || completed,
                    )
                result.value
            }

            else -> {
                mutableState.value = mutableState.value.copy(loaded = true, connected = false)
                setNotice(HomeNotice.UNAVAILABLE)
                null
            }
        }

    private suspend fun readFamily(): Boolean {
        val state = mutableState.value
        val home = confirmedHome ?: return false
        if (state.connected && (home.state.accountingStartsOn != null || home.state.canManage)) {
            when (val result = repository.refreshFamily(home)) {
                is HomeResult.Success -> {
                    mutableState.value = mutableState.value.copy(cards = result.value)
                    return true
                }

                is HomeResult.Rejected -> {
                    if (result.code == ErrorCode.AUTH_HOME_FORBIDDEN) {
                        mutableState.value =
                            mutableState.value.copy(cards = emptyList(), connected = false, notice = HomeNotice.FAMILY_FORBIDDEN)
                    } else {
                        setNotice(HomeNotice.UNAVAILABLE, connected = false)
                    }
                }

                else -> {
                    setNotice(HomeNotice.UNAVAILABLE, connected = false)
                }
            }
        }
        return false
    }

    private fun acceptSetup(
        home: ConfirmedHome,
        attemptedAmount: Long,
    ) {
        confirmedHome = home
        val notice = if (home.state.openingBalanceKopecks == attemptedAmount) null else HomeNotice.ALREADY_CONFIGURED
        mutableState.value = mutableState.value.copy(home = home.state, cabinet = false, notice = notice, openPurchases = true)
    }

    private fun discardCard(id: Long) {
        val state = mutableState.value
        mutableState.value = state.copy(cards = state.cards.filterNot { it.id == id })
    }

    private fun updateCard(card: FamilyCard) {
        val state = mutableState.value
        mutableState.value = state.copy(cards = (state.cards.filterNot { it.id == card.id } + card).sortedBy { it.name })
    }

    private fun setNotice(
        notice: HomeNotice,
        connected: Boolean = mutableState.value.connected,
    ) {
        mutableState.value = mutableState.value.copy(notice = notice, connected = connected)
    }

    private fun runOperation(
        refresh: Boolean = false,
        action: suspend () -> Unit,
    ) {
        if (operation?.isActive == true) return
        refreshing = refresh
        operation =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                mutableState.value = mutableState.value.copy(busy = true, notice = null)
                try {
                    action()
                } finally {
                    if (isActive) {
                        operation = null
                        refreshing = false
                        mutableState.value = mutableState.value.copy(busy = false)
                        if (refreshPending) {
                            refreshPending = false
                            requestRefresh()
                        }
                    }
                }
            }
        operation?.start()
    }

    companion object {
        fun factory(
            repository: HomeData,
            replacementGeneration: StateFlow<UUID?>,
        ): ViewModelProvider.Factory = viewModelFactory { initializer { HomeViewModel(repository, replacementGeneration) } }
    }
}

private fun noticeFor(code: ErrorCode): HomeNotice =
    when (code) {
        ErrorCode.HOME_TIME_ZONE_MISSING -> HomeNotice.TIME_ZONE_MISSING
        ErrorCode.FAMILY_CARD_IN_USE -> HomeNotice.CARD_IN_USE
        ErrorCode.FAMILY_CARD_NOT_FOUND, ErrorCode.FAMILY_CARD_SUBMISSION_CONFLICT -> HomeNotice.CARD_CHANGED
        else -> HomeNotice.UNAVAILABLE
    }

private val balancePattern = Regex("-?[0-9]+(?:[,.][0-9]{1,2})?")

internal fun parseOpeningBalance(input: String): Long? {
    val amount = input.trim().replace(',', '.')
    if (!balancePattern.matches(amount)) return null
    return try {
        amount.toBigDecimal().movePointRight(2).longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}
