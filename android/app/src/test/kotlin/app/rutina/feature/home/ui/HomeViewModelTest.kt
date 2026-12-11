package app.rutina.feature.home.ui

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.home.data.ConfirmedHome
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.FamilyCardDraft
import app.rutina.feature.home.data.FamilyCardKind
import app.rutina.feature.home.data.HomeData
import app.rutina.feature.home.data.HomeResult
import app.rutina.feature.home.data.HomeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = FakeHomeData()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun retryUsesTheDraftFromTheUnconfirmedCreationAndSuccessIsConsumedOnce() =
        runTest(dispatcher) {
            val viewModel = HomeViewModel(repository)
            viewModel.refresh()
            runCurrent()
            viewModel.addCard(CARD.name, FamilyCardKind.PERSON)
            runCurrent()
            assertEquals(HomeNotice.OUTCOME_UNKNOWN, viewModel.state.value.notice)
            val original = checkNotNull(viewModel.state.value.pendingCard)

            viewModel.refresh()
            runCurrent()
            repository.addResult = HomeResult.Success(CARD)
            viewModel.addCard(CARD.name, FamilyCardKind.PERSON)
            runCurrent()

            assertEquals(listOf(original, original), repository.submitted)
            assertTrue(viewModel.consumeAddedCard(CARD.id))
            assertFalse(viewModel.consumeAddedCard(CARD.id))
        }

    @Test
    fun explicitFamilyDenialClearsVisibleCardsAndDoesNotReadTheCachedList() =
        runTest(dispatcher) {
            val viewModel = HomeViewModel(repository)
            repository.home = repository.home.copy(canManage = false)
            viewModel.openCabinet()
            runCurrent()
            assertEquals(listOf(CARD), viewModel.state.value.cards)

            repository.familyResult = HomeResult.Rejected(ErrorCode.AUTH_HOME_FORBIDDEN)
            viewModel.refresh()
            runCurrent()

            assertEquals(emptyList<FamilyCard>(), viewModel.state.value.cards)
            assertEquals(HomeNotice.FAMILY_FORBIDDEN, viewModel.state.value.notice)
            assertEquals(0, repository.cacheReads)
        }

    @Test
    fun refreshDuringRefreshSharesTheSameReads() =
        runTest(dispatcher) {
            val viewModel = HomeViewModel(repository)
            repository.stateGate = CompletableDeferred()
            viewModel.refresh()
            runCurrent()

            repeat(3) { viewModel.refresh() }
            repository.stateGate?.complete(Unit)
            runCurrent()

            assertEquals(1, repository.homeReads)
            assertEquals(1, repository.familyReads)
        }

    @Test
    fun refreshDuringSaveOrSetupRunsOnceAfterTheWrite() =
        runTest(dispatcher) {
            for (setup in listOf(false, true)) {
                val data = FakeHomeData()
                val viewModel = HomeViewModel(data)
                if (setup) data.home = data.home.copy(openingBalanceKopecks = null, accountingStartsOn = null)
                viewModel.refresh()
                runCurrent()
                data.writeGate = CompletableDeferred()
                data.addResult = HomeResult.Success(CARD)
                if (setup) viewModel.setup("0") else viewModel.addCard(CARD.name, FamilyCardKind.PERSON)
                runCurrent()

                repeat(3) { viewModel.refresh() }
                data.writeGate?.complete(Unit)
                runCurrent()

                assertEquals(2, data.homeReads)
                assertEquals(if (setup) 2 else 3, data.familyReads)
            }
        }

    @Test
    fun setupOpensPurchasesOnceAfterLocalOrRemoteConfirmation() =
        runTest(dispatcher) {
            for (local in listOf(true, false)) {
                val data = FakeHomeData()
                val configured = data.home
                val viewModel = HomeViewModel(data)
                data.home = configured.copy(openingBalanceKopecks = null, accountingStartsOn = null)
                viewModel.refresh()
                runCurrent()
                assertFalse(viewModel.state.value.openPurchases)

                if (local) {
                    viewModel.setup("0")
                } else {
                    data.home = configured
                    viewModel.refresh()
                }
                runCurrent()
                assertTrue(viewModel.state.value.openPurchases)
                assertEquals(configured, viewModel.state.value.home)
                viewModel.consumePurchaseRoute()
                viewModel.refresh()
                runCurrent()
                assertFalse(viewModel.state.value.openPurchases)
            }
        }

    @Test
    fun restrictionDuringRefreshRechecksOnceAndSessionCloseDiscardsTheRecheck() =
        runTest(dispatcher) {
            for (closeSession in listOf(false, true)) {
                val data = FakeHomeData()
                val viewModel = HomeViewModel(data)
                data.stateGate = CompletableDeferred()
                viewModel.refresh()
                runCurrent()

                repeat(3) { viewModel.onHomeRestricted() }
                viewModel.refresh()
                if (closeSession) viewModel.closeSession()
                data.stateGate?.complete(Unit)
                runCurrent()

                assertEquals(if (closeSession) 1 else 2, data.homeReads)
                assertEquals(if (closeSession) 0 else 2, data.familyReads)
                if (closeSession) assertEquals(HomeUiState(), viewModel.state.value)
            }
        }

    private class FakeHomeData : HomeData {
        private val epoch = PurchaseAccessEpoch()
        var home = HomeState("Asia/Irkutsk", 0, LocalDate.of(2026, 12, 3), true)
        var familyResult: HomeResult<List<FamilyCard>> = HomeResult.Success(listOf(CARD))
        var addResult: HomeResult<FamilyCard> = HomeResult.Unavailable
        val submitted = mutableListOf<FamilyCardDraft>()
        var cacheReads = 0
        var homeReads = 0
        var familyReads = 0
        var stateGate: CompletableDeferred<Unit>? = null
        var writeGate: CompletableDeferred<Unit>? = null

        override suspend fun state(): HomeResult<ConfirmedHome> {
            homeReads++
            stateGate?.await()
            return HomeResult.Success(ConfirmedHome(home, epoch))
        }

        override suspend fun setup(amount: Long): HomeResult<ConfirmedHome> {
            writeGate?.await()
            home = home.copy(openingBalanceKopecks = amount, accountingStartsOn = LocalDate.of(2026, 12, 3))
            return HomeResult.Success(ConfirmedHome(home, epoch))
        }

        override suspend fun add(draft: FamilyCardDraft): HomeResult<FamilyCard> {
            submitted.add(draft)
            writeGate?.await()
            return addResult
        }

        override suspend fun remove(id: Long): HomeResult<Unit> = error("Unexpected deletion")

        override suspend fun cachedFamily(): List<FamilyCard> {
            cacheReads++
            return listOf(CARD)
        }

        override suspend fun refreshFamily(home: ConfirmedHome): HomeResult<List<FamilyCard>> {
            familyReads++
            return familyResult
        }

        override suspend fun refreshReportFamily(epoch: PurchaseAccessEpoch): HomeResult<List<FamilyCard>> = familyResult
    }

    private companion object {
        val CARD = FamilyCard(5, "QA", FamilyCardKind.PERSON, false)
    }
}
