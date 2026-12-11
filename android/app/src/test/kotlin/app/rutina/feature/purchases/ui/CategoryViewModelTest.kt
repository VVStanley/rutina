package app.rutina.feature.purchases.ui

import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.PurchaseAccessEpoch
import app.rutina.feature.auth.data.PurchaseHomeAccess
import app.rutina.feature.auth.data.SessionAccess
import app.rutina.feature.purchases.data.CategoryCatalog
import app.rutina.feature.purchases.data.CategoryCommand
import app.rutina.feature.purchases.data.CategoryCursor
import app.rutina.feature.purchases.data.CategoryData
import app.rutina.feature.purchases.data.CategoryEntry
import app.rutina.feature.purchases.data.PurchaseCachePosition
import app.rutina.feature.purchases.data.PurchaseResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class CategoryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val home = MutableStateFlow(PurchaseHomeAccess())
    private val sessions = MutableStateFlow(SessionAccess())
    private val replacement = MutableStateFlow<UUID?>(null)
    private val repository = FakeCategories()
    private lateinit var model: CategoryViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        model = CategoryViewModel(repository, home, sessions, replacement)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun financialRefreshUpdatesCatalogAfterAnInFlightCategoryRequest() =
        runTest(dispatcher) {
            val releaseInitial = CompletableDeferred<Unit>()
            repository.refreshes.add {
                releaseInitial.await()
                PurchaseResult.Success(CATALOG)
            }
            val renamed =
                CATALOG.copy(
                    cursor = CATALOG.cursor.copy(revision = 2),
                    entries = listOf(ROOT.copy(name = "Current name", version = 2)),
                )
            repository.refreshes.add { PurchaseResult.Success(renamed) }
            model.refresh()
            runCurrent()
            val position = PurchaseCachePosition(generation = renamed.cursor.generation, revision = 2)
            model.refreshAfterExchange(position)
            runCurrent()
            assertEquals(listOf<PurchaseCachePosition?>(null), repository.requestedPositions)

            releaseInitial.complete(Unit)
            runCurrent()

            assertEquals(listOf(null, position), repository.requestedPositions)
            assertEquals(renamed, model.state.value.catalog)
        }

    @Test
    fun opensCreationFromPurchaseWithExistingCategoriesAndReturnsAfterRefresh() =
        runTest(dispatcher) {
            model.openCreate()
            runCurrent()
            assertEquals(listOf(ROOT), model.state.value.entries)
            assertEquals(CategoryDraft(), model.state.value.draft)

            model.back()
            assertFalse(model.state.value.open)
            assertEquals(0, repository.issues)

            model.openCreate()
            runCurrent()
            model.edit("New category")
            val created = ROOT.copy(id = ROOT.id + 1, name = "New category")
            repository.catalog = CATALOG.copy(entries = listOf(ROOT, created))
            repository.mutations.add(PurchaseResult.Success(created.id))
            model.save()
            runCurrent()
            assertEquals(CategoryCommand.Create(null, "New category", null), repository.sent.single().second)
            assertFalse(model.state.value.open)
            assertNull(model.state.value.draft)
            assertEquals(listOf(ROOT, created), model.state.value.entries)
        }

    @Test
    fun recoveredEpochClearsPublishedCatalogAndOldCompletionCannotClearNewBusyFlag() =
        runTest(dispatcher) {
            model.open()
            runCurrent()
            assertEquals(CATALOG, model.state.value.catalog)
            model.add(ROOT.id)
            model.edit("Old draft")
            val old = CompletableDeferred<PurchaseResult<CategoryCatalog>>()
            val recovered = CompletableDeferred<PurchaseResult<CategoryCatalog>>()
            repository.refreshes.add { withContext(NonCancellable) { old.await() } }
            repository.refreshes.add { recovered.await() }
            model.refresh()
            runCurrent()

            val denied = PurchaseHomeAccess(blocked = true)
            home.value = denied
            home.value = PurchaseHomeAccess(epoch = denied.epoch)
            runCurrent()
            assertNull(model.state.value.catalog)
            assertNull(model.state.value.draft)
            assertTrue(model.state.value.busy)

            old.complete(PurchaseResult.Success(CATALOG))
            runCurrent()
            assertNull(model.state.value.catalog)
            assertTrue(model.state.value.busy)

            val current = CATALOG.copy(entries = listOf(ROOT.copy(name = "Current")))
            recovered.complete(PurchaseResult.Success(current))
            runCurrent()
            assertEquals(current, model.state.value.catalog)
            assertFalse(model.state.value.busy)
        }

    @Test
    fun unknownRenameReplaysSameCommandAndConflictKeepsInput() =
        runTest(dispatcher) {
            model.open()
            runCurrent()
            model.select(ROOT.id)
            model.rename(ROOT)
            model.edit("My name")
            repository.mutations.add(PurchaseResult.Unknown)
            model.save()
            runCurrent()
            assertEquals(
                "My name",
                model.state.value.draft
                    ?.name,
            )

            val renamed = ROOT.copy(name = "Other name", version = 2)
            repository.catalog = CATALOG.copy(entries = listOf(renamed))
            repository.mutations.add(PurchaseResult.Rejected(ErrorCode.CATEGORY_VERSION_CONFLICT))
            model.checkResult()
            runCurrent()

            assertEquals(1, repository.issues)
            assertEquals(2, repository.sent.size)
            assertEquals(repository.sent.first(), repository.sent.last())
            assertEquals(
                "My name",
                model.state.value.draft
                    ?.name,
            )
            assertEquals(ErrorCode.CATEGORY_VERSION_CONFLICT, model.state.value.draftIssue)
            assertEquals(renamed, model.state.value.current)
        }

    @Test
    fun replacementDiscardsLateOldCatalogAndKeepsRenameInput() =
        runTest(dispatcher) {
            model.open()
            runCurrent()
            model.select(ROOT.id)
            model.rename(ROOT)
            model.edit("My name")
            val late = CompletableDeferred<PurchaseResult<CategoryCatalog>>()
            repository.refreshes.add { late.await() }
            model.refresh()
            runCurrent()

            val generation = UUID(0, 2)
            replacement.value = generation
            runCurrent()
            assertNull(model.state.value.catalog)
            assertNull(model.state.value.selected)
            assertEquals(
                "My name",
                model.state.value.draft
                    ?.name,
            )

            late.complete(PurchaseResult.Success(CATALOG))
            runCurrent()
            assertNull(model.state.value.catalog)
            repository.catalog = CATALOG.copy(cursor = CATALOG.cursor.copy(generation = generation))
            model.refresh()
            runCurrent()
            assertNull(model.state.value.current)
            assertEquals(ErrorCode.CATEGORY_NOT_FOUND, model.state.value.draftIssue)
            assertEquals(
                "My name",
                model.state.value.draft
                    ?.name,
            )
        }

    @Test
    fun generationChangeKeepsSubcategoryInputUntilParentIsSelectedAgain() =
        runTest(dispatcher) {
            model.open()
            runCurrent()
            model.add(ROOT.id)
            model.edit("My subcategory")
            val newParent = ROOT.copy(name = "Different parent")
            val generation = UUID(0, 2)
            repository.catalog = CategoryCatalog(CATALOG.cursor.copy(generation = generation), listOf(newParent))
            model.refresh()
            runCurrent()
            model.save()
            runCurrent()
            assertEquals(0, repository.issues)
            assertEquals(
                "My subcategory",
                model.state.value.draft
                    ?.name,
            )

            model.selectParent(newParent)
            model.save()
            runCurrent()
            assertEquals(CategoryCommand.Create(newParent.id, "My subcategory", generation), repository.sent.single().second)
        }

    private class FakeCategories : CategoryData {
        var catalog = CATALOG
        var issues = 0
        val refreshes = ArrayDeque<suspend () -> PurchaseResult<CategoryCatalog>>()
        val mutations = ArrayDeque<PurchaseResult<Long>>()
        val sent = mutableListOf<Pair<UUID, CategoryCommand>>()
        val requestedPositions = mutableListOf<PurchaseCachePosition?>()

        override suspend fun cached(): CategoryCatalog? = null

        override suspend fun refresh(through: PurchaseCachePosition?): PurchaseResult<CategoryCatalog> {
            requestedPositions += through
            return refreshes.removeFirstOrNull()?.invoke() ?: PurchaseResult.Success(catalog)
        }

        override suspend fun issue(epoch: PurchaseAccessEpoch): PurchaseResult<UUID> = PurchaseResult.Success(UUID(1, (++issues).toLong()))

        override suspend fun mutate(
            id: UUID,
            command: CategoryCommand,
            epoch: PurchaseAccessEpoch,
        ): PurchaseResult<Long> {
            sent.add(id to command)
            return mutations.removeFirstOrNull() ?: PurchaseResult.Success(ROOT.id)
        }
    }

    private companion object {
        val ROOT = CategoryEntry(5, null, "Root", 1)
        val CATALOG = CategoryCatalog(CategoryCursor(2, UUID(0, 1), 1), listOf(ROOT))
    }
}
