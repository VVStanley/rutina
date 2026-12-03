package app.rutina.feature.home.ui

import app.rutina.core.network.ErrorCode
import app.rutina.feature.home.data.FamilyCard
import app.rutina.feature.home.data.FamilyCardDraft
import app.rutina.feature.home.data.FamilyCardKind
import app.rutina.feature.home.data.HomeData
import app.rutina.feature.home.data.HomeResult
import app.rutina.feature.home.data.HomeState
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

    private class FakeHomeData : HomeData {
        var home = HomeState("Asia/Irkutsk", 0, LocalDate.of(2026, 12, 3), true)
        var familyResult: HomeResult<List<FamilyCard>> = HomeResult.Success(listOf(CARD))
        var addResult: HomeResult<FamilyCard> = HomeResult.Unavailable
        val submitted = mutableListOf<FamilyCardDraft>()
        var cacheReads = 0

        override suspend fun state(): HomeResult<HomeState> = HomeResult.Success(home)

        override suspend fun setup(amount: Long): HomeResult<HomeState> = error("Unexpected setup")

        override suspend fun add(draft: FamilyCardDraft): HomeResult<FamilyCard> {
            submitted.add(draft)
            return addResult
        }

        override suspend fun remove(id: Long): HomeResult<Unit> = error("Unexpected deletion")

        override suspend fun cachedFamily(): List<FamilyCard> {
            cacheReads++
            return listOf(CARD)
        }

        override suspend fun refreshFamily(configured: Boolean): HomeResult<List<FamilyCard>> = familyResult
    }

    private companion object {
        val CARD = FamilyCard(5, "QA", FamilyCardKind.PERSON, false)
    }
}
