package app.rutina.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.R
import app.rutina.feature.auth.ui.AuthScreen
import app.rutina.feature.auth.ui.AuthState
import app.rutina.feature.auth.ui.AuthViewModel
import app.rutina.feature.calendar.ui.CalendarScreen
import app.rutina.feature.calendar.ui.CalendarViewModel
import app.rutina.feature.finance.ui.ExpenseReportScreen
import app.rutina.feature.finance.ui.ExpenseReportViewModel
import app.rutina.feature.finance.ui.FinanceScreen
import app.rutina.feature.finance.ui.FinanceViewModel
import app.rutina.feature.finance.ui.RefundScreen
import app.rutina.feature.finance.ui.RefundViewModel
import app.rutina.feature.home.ui.HomeNotice
import app.rutina.feature.home.ui.HomeNoticeText
import app.rutina.feature.home.ui.HomeScreen
import app.rutina.feature.home.ui.HomeViewModel
import app.rutina.feature.notes.ui.NoteViewModel
import app.rutina.feature.notes.ui.NotesScreen
import app.rutina.feature.payments.data.PaymentWindow
import app.rutina.feature.payments.ui.PaymentPage
import app.rutina.feature.payments.ui.PaymentScreen
import app.rutina.feature.payments.ui.PaymentViewModel
import app.rutina.feature.payments.ui.detail
import app.rutina.feature.purchases.ui.CategoryScreen
import app.rutina.feature.purchases.ui.CategoryViewModel
import app.rutina.feature.purchases.ui.PurchaseLinksViewModel
import app.rutina.feature.purchases.ui.PurchasePage
import app.rutina.feature.purchases.ui.PurchaseScreen
import app.rutina.feature.purchases.ui.PurchaseViewModel
import app.rutina.feature.purchases.ui.PurchasesInTask
import app.rutina.feature.purchases.ui.RelatedTask
import app.rutina.feature.tasks.data.RelatedTaskTarget
import app.rutina.feature.tasks.ui.TaskScreen
import app.rutina.feature.tasks.ui.TaskViewModel
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

private enum class Section { HOME, PURCHASES, TASKS, CALENDAR, FINANCES, REPORT }

class MainActivity : ComponentActivity() {
    private val rutina: RutinaApplication get() = application as RutinaApplication
    private val authViewModel: AuthViewModel by viewModels { AuthViewModel.factory(rutina.auth) }
    private val homeViewModel: HomeViewModel by viewModels {
        HomeViewModel.factory(rutina.home, rutina.purchases.replacementGeneration)
    }
    private val categoryViewModel: CategoryViewModel by viewModels {
        CategoryViewModel.factory(
            rutina.categories,
            rutina.auth.purchaseHomeAccess,
            rutina.auth.sessionAccess,
            rutina.purchases.replacementGeneration,
        )
    }
    private val financeViewModel: FinanceViewModel by viewModels {
        FinanceViewModel.factory(rutina.purchases, categoryViewModel::refreshAfterExchange)
    }
    private val reportViewModel: ExpenseReportViewModel by viewModels {
        ExpenseReportViewModel.factory(rutina.purchases, rutina.home)
    }
    private val refundViewModel: RefundViewModel by viewModels {
        RefundViewModel.factory(rutina.purchases, categoryViewModel::refreshAfterExchange)
    }
    private val purchaseViewModel: PurchaseViewModel by viewModels {
        PurchaseViewModel.factory(rutina.purchases, rutina.auth.sessionAccess, categoryViewModel::refresh)
    }
    private val purchaseLinks: PurchaseLinksViewModel by viewModels { PurchaseLinksViewModel.factory(rutina.purchases) }
    private val taskViewModel: TaskViewModel by viewModels { TaskViewModel.factory(rutina.tasks) }

    private val noteViewModel: NoteViewModel by viewModels { NoteViewModel.factory(rutina.notes) }
    private val calendarViewModel: CalendarViewModel by viewModels { CalendarViewModel.factory(rutina.tasks, rutina.purchases) }

    private val paymentViewModel: PaymentViewModel by viewModels {
        PaymentViewModel.factory(rutina.payments, rutina.purchases)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        schedulePurchaseSync(this)
        enableEdgeToEdge()
        setContent {
            val authState by authViewModel.state.collectAsStateWithLifecycle()
            val home by homeViewModel.state.collectAsStateWithLifecycle()
            val finance by financeViewModel.state.collectAsStateWithLifecycle()
            val refund by refundViewModel.state.collectAsStateWithLifecycle()
            val report by reportViewModel.state.collectAsStateWithLifecycle()
            val tasks by taskViewModel.state.collectAsStateWithLifecycle()
            val purchases by purchaseViewModel.state.collectAsStateWithLifecycle()
            var purchaseFromTask by rememberSaveable { mutableStateOf(false) }
            var purchaseFromCalendar by remember { mutableStateOf(false) }
            var taskFromCalendar by remember { mutableStateOf<RelatedTaskTarget?>(null) }
            var notesOpen by rememberSaveable { mutableStateOf(false) }
            var noteFromDay by rememberSaveable { mutableStateOf(false) }
            var calendarSelection by rememberSaveable { mutableStateOf<String?>(null) }
            val generation by rutina.auth.homeGeneration.collectAsStateWithLifecycle()
            var section by rememberSaveable { mutableStateOf(Section.HOME) }
            var reportOrigin by rememberSaveable { mutableStateOf(Section.HOME) }
            var reportEntryMonth by rememberSaveable { mutableStateOf<String?>(null) }
            var offlineTasks by rememberSaveable { mutableStateOf(false) }
            val categories by categoryViewModel.state.collectAsStateWithLifecycle()
            val purchaseAccess by rutina.auth.purchaseHomeAccess.collectAsStateWithLifecycle()
            val sessionAccess by rutina.auth.sessionAccess.collectAsStateWithLifecycle()
            var taskFromPurchase by remember(sessionAccess, purchaseAccess.epoch) { mutableStateOf<RelatedTaskTarget?>(null) }
            val paymentPage = paymentViewModel.page.takeIf { paymentViewModel.isBound(sessionAccess, purchaseAccess.epoch, generation) }
            val signedIn = authState == AuthState.SignedIn
            val timeZone = home.home?.timeZone
            val homeZone = timeZone?.let(ZoneId::of)
            val configured =
                signedIn && home.home?.accountingStartsOn != null &&
                    !purchaseAccess.blocked && sessionAccess.rejection == null
            val canOpenTasks =
                configured ||
                    (signedIn && home.home == null && offlineTasks && !purchaseAccess.blocked && sessionAccess.rejection == null)
            val showTaskSection =
                (canOpenTasks || taskFromCalendar != null) && !home.cabinet && section == Section.TASKS &&
                    signedIn && !purchaseAccess.blocked && sessionAccess.rejection == null
            val showCalendar =
                section == Section.CALENDAR && !home.cabinet && signedIn && home.loaded &&
                    !purchaseAccess.blocked && sessionAccess.rejection == null
            val calendarState = calendarViewModel.state
            val calendarZone = homeZone ?: calendarState.tasks?.homeZone ?: calendarState.purchases?.position?.homeTimeZone
            val today = calendarZone?.let(LocalDate::now) ?: LocalDate.now(ZoneId.of("UTC"))
            val selectedDate = calendarSelection?.let(LocalDate::parse) ?: today
            val calendarMonth = YearMonth.from(selectedDate)
            val refreshCalendar = {
                if (!notesOpen && paymentPage == null) {
                    calendarViewModel.refresh(calendarMonth)
                    paymentViewModel.load(PaymentWindow(calendarMonth))
                }
                noteViewModel.refresh()
            }
            LaunchedEffect(sessionAccess, purchaseAccess.epoch, generation) {
                paymentViewModel.bind(sessionAccess, purchaseAccess.epoch, generation)
            }
            LaunchedEffect(showCalendar, calendarMonth, notesOpen, paymentPage, generation) {
                if (showCalendar && !notesOpen && paymentPage == null) {
                    calendarViewModel.refresh(calendarMonth)
                    paymentViewModel.load(PaymentWindow(calendarMonth))
                }
            }
            LaunchedEffect(showCalendar, notesOpen, generation) {
                if (showCalendar) noteViewModel.refresh()
            }
            if (showCalendar) {
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    if (paymentPage == null) refreshCalendar() else paymentViewModel.refresh()
                }
            }
            LaunchedEffect(purchaseAccess.epoch, sessionAccess) {
                noteViewModel.reset()
                calendarViewModel.clear()
                if (showCalendar) refreshCalendar()
            }
            LaunchedEffect(showTaskSection, taskFromCalendar, calendarZone) {
                val target = taskFromCalendar
                if (showTaskSection && target != null && calendarZone != null) {
                    taskViewModel.openCalendar(target, calendarZone)
                }
            }
            LaunchedEffect(purchaseFromCalendar, section, purchases.page, purchases.suspendedForm) {
                if (purchaseFromCalendar && section == Section.PURCHASES &&
                    purchases.suspendedForm == null && (purchases.page == PurchasePage.List || purchases.page == PurchasePage.Home)
                ) {
                    purchaseFromCalendar = false
                    section = Section.CALENDAR
                }
            }
            val keepTaskSection =
                signedIn && !home.cabinet && section == Section.TASKS && !purchaseAccess.blocked && sessionAccess.rejection == null
            LaunchedEffect(signedIn, sessionAccess, purchaseAccess.epoch) {
                offlineTasks = signedIn && rutina.auth.purchaseSession()?.taskOfflineAllowed == true
                if (offlineTasks && !showTaskSection) taskViewModel.refreshCached()
            }
            LaunchedEffect(purchaseAccess.epoch, sessionAccess) { taskViewModel.close() }
            LaunchedEffect(showTaskSection, keepTaskSection, homeZone, purchaseAccess.epoch, sessionAccess) {
                if (!keepTaskSection) taskViewModel.close()
                if (showTaskSection && taskFromCalendar == null) taskViewModel.open(homeZone)
            }
            LaunchedEffect(showTaskSection, taskFromPurchase, tasks.list?.generation) {
                val target = taskFromPurchase
                if (showTaskSection && target != null && tasks.list != null) {
                    taskViewModel.openRelated(target)
                    taskFromPurchase = null
                }
            }
            LaunchedEffect(purchaseFromTask, purchases.page, purchases.suspendedForm) {
                if (purchaseFromTask && purchases.suspendedForm == null &&
                    (purchases.page == PurchasePage.List || purchases.page == PurchasePage.Home)
                ) {
                    purchaseFromTask = false
                    taskViewModel.refresh()
                }
            }
            LaunchedEffect(signedIn, purchaseAccess.epoch, sessionAccess) {
                purchaseLinks.clear()
                if (!signedIn || purchaseAccess.blocked || sessionAccess.rejection != null) {
                    purchaseFromTask = false
                    purchaseFromCalendar = false
                    taskFromCalendar = null
                    taskFromPurchase = null
                    notesOpen = false
                    noteFromDay = false
                    calendarSelection = null
                }
            }
            val openReport: (YearMonth?) -> Unit = { month ->
                reportOrigin = section
                reportEntryMonth = month?.toString()
                section = Section.REPORT
            }
            val visibleCategories =
                signedIn && !purchaseAccess.blocked && sessionAccess.rejection == null &&
                    categories.epoch === purchaseAccess.epoch && categories.session === sessionAccess
            val catalog = categories.catalog.takeIf { visibleCategories }
            LaunchedEffect(catalog, categories.online) {
                purchaseViewModel.updateCategoryCatalog(catalog.takeIf { categories.online })
            }
            LaunchedEffect(signedIn) {
                if (signedIn) {
                    homeViewModel.refresh()
                } else {
                    homeViewModel.closeSession()
                    financeViewModel.clear()
                    section = Section.HOME
                }
            }
            LaunchedEffect(purchaseAccess) {
                if (signedIn && purchaseAccess.blocked && (home.home?.accountingStartsOn != null || home.cabinet)) {
                    homeViewModel.onHomeRestricted()
                }
            }
            LaunchedEffect(signedIn, home.openPurchases) {
                if (signedIn && home.openPurchases) {
                    section = Section.PURCHASES
                    purchaseViewModel.openListAfterSetup()
                    homeViewModel.consumePurchaseRoute()
                }
            }
            LaunchedEffect(signedIn, home.loaded, home.home?.accountingStartsOn) {
                if (signedIn && home.loaded && !purchaseAccess.blocked && (home.home == null || home.home?.accountingStartsOn != null)) {
                    categoryViewModel.refresh()
                }
            }
            if (signedIn && home.loaded && !purchaseAccess.blocked && sessionAccess.rejection == null) {
                if (home.cabinet) {
                    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { financeViewModel.refreshBalance() }
                    LaunchedEffect(Unit) { financeViewModel.refreshBalance() }
                } else if (section == Section.FINANCES && !categories.open) {
                    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { financeViewModel.refreshVisible() }
                    LaunchedEffect(Unit) { financeViewModel.refreshVisible() }
                }
            }
            LaunchedEffect(signedIn, purchaseAccess.epoch, sessionAccess) { refundViewModel.close() }
            LaunchedEffect(signedIn, purchaseAccess.epoch, sessionAccess) {
                if (!signedIn || purchaseAccess.blocked || sessionAccess.rejection != null) {
                    reportViewModel.close()
                    if (section == Section.REPORT) section = Section.HOME
                }
            }
            LaunchedEffect(refund?.saved) {
                if (refund?.saved == true) {
                    if (section == Section.PURCHASES || purchaseFromTask) {
                        purchaseViewModel.refresh()
                        purchaseViewModel.refreshDetails()
                    } else if (section == Section.FINANCES) {
                        financeViewModel.refreshVisible()
                    }
                }
            }
            LaunchedEffect(finance.message) {
                if (finance.message == R.string.finance_category_unavailable) categoryViewModel.refresh()
            }
            RutinaScreen(bottom = {
                if ((canOpenTasks || showCalendar) && !home.cabinet && refund == null && !categories.open && !purchaseFromTask &&
                    !purchaseFromCalendar && taskFromCalendar == null && !notesOpen &&
                    section in setOf(Section.HOME, Section.PURCHASES, Section.TASKS, Section.CALENDAR)
                ) {
                    MainNavigation(section, enabled = !tasks.saving, onSection = { section = it }, onCabinet = homeViewModel::openCabinet)
                }
            }) {
                when {
                    !signedIn -> {
                        AuthScreen(authState, authViewModel)
                    }

                    !home.loaded -> {
                        LinearProgressIndicator()
                    }

                    home.home != null && home.home?.accountingStartsOn == null -> {
                        HomeScreen(home, homeViewModel)
                    }

                    home.cabinet -> {
                        if (finance.opening != null && !purchaseAccess.blocked && sessionAccess.rejection == null) {
                            FinanceScreen(finance, financeViewModel, catalog, categoryViewModel::open, close = homeViewModel::closeCabinet)
                        } else {
                            val edit =
                                finance.finance?.balance?.takeIf { it.canManage && finance.online }?.let {
                                    financeViewModel::editOpening
                                }
                            HomeScreen(home, homeViewModel, edit)
                        }
                    }

                    categories.open && visibleCategories -> {
                        CategoryScreen(categories, home.home?.canManage == true, categoryViewModel)
                    }

                    section == Section.REPORT && !purchaseAccess.blocked && sessionAccess.rejection == null -> {
                        val activeReport = report
                        if (activeReport == null) {
                            LinearProgressIndicator()
                            LaunchedEffect(Unit) { reportViewModel.open(reportEntryMonth?.let(YearMonth::parse), homeZone) }
                        } else {
                            val refresh = { reportViewModel.refresh(homeZone) }
                            LaunchedEffect(Unit) { refresh() }
                            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
                            ExpenseReportScreen(
                                activeReport,
                                timeZone,
                                updateSelection = { reportViewModel.select(it, homeZone) },
                                updateFilter = { reportViewModel.filter(it, homeZone) },
                                refresh = refresh,
                                close = {
                                    reportViewModel.close()
                                    section = reportOrigin
                                },
                            )
                        }
                    }

                    section == Section.FINANCES && !purchaseAccess.blocked && sessionAccess.rejection == null -> {
                        FinanceScreen(
                            finance,
                            financeViewModel,
                            catalog,
                            categoryViewModel::open,
                            createCategory = categoryViewModel::openCreate,
                            openRefund = refundViewModel::openRefund,
                            openReport = openReport,
                        ) {
                            section = Section.HOME
                        }
                    }

                    showCalendar -> {
                        val page = paymentPage
                        if (page != null) {
                            PaymentScreen(
                                page,
                                paymentViewModel,
                                generation,
                                selectedDate,
                                today,
                                navigate = { paymentViewModel.navigate(it) },
                                openPurchase = { id, sourceGeneration ->
                                    purchaseViewModel.openDetail(id, null, sourceGeneration)
                                    purchaseFromCalendar = true
                                    section = Section.PURCHASES
                                },
                                saved = {
                                    paymentViewModel.navigate(it)
                                    calendarViewModel.refresh(calendarMonth)
                                    if (it == null) {
                                        paymentViewModel.load(PaymentWindow(calendarMonth))
                                    } else {
                                        paymentViewModel.refresh()
                                    }
                                },
                            )
                        } else if (notesOpen) {
                            NotesScreen(noteViewModel, generation, today, home.home?.canManage == true, noteFromDay) {
                                notesOpen = false
                                noteFromDay = false
                            }
                        } else {
                            CalendarScreen(
                                selectedDate,
                                today,
                                calendarZone,
                                generation,
                                calendarState,
                                noteViewModel.state.list,
                                noteViewModel.state.loading,
                                noteViewModel.state.online,
                                paymentViewModel.load,
                                changeDate = { calendarSelection = it.toString() },
                                refresh = refreshCalendar,
                                openNotes = { notesOpen = true },
                                openSummary = { paymentViewModel.navigate(PaymentPage.Summary(PaymentWindow(calendarMonth))) },
                                openSchedules = { paymentViewModel.navigate(PaymentPage.Schedules) },
                                addPurchase = {
                                    purchaseViewModel.openForm()
                                    if (purchaseViewModel.state.value.page is PurchasePage.Form) {
                                        purchaseFromCalendar = true
                                        section = Section.PURCHASES
                                    }
                                },
                                openPayment = { paymentViewModel.navigate(it.detail()) },
                                openTask = { task, sourceGeneration ->
                                    calendarSelection = selectedDate.toString()
                                    taskFromCalendar = RelatedTaskTarget(task.id, sourceGeneration, task)
                                    if (section == Section.CALENDAR) section = Section.TASKS
                                },
                                openPurchase = { purchase, sourceGeneration ->
                                    calendarSelection = selectedDate.toString()
                                    purchaseViewModel.openDetail(purchase.id, purchase, sourceGeneration)
                                    purchaseFromCalendar = true
                                    section = Section.PURCHASES
                                },
                                openNote = {
                                    calendarSelection = selectedDate.toString()
                                    noteViewModel.open(it)
                                    noteFromDay = true
                                    notesOpen = true
                                },
                            )
                        }
                    }

                    showTaskSection && !purchaseFromTask -> {
                        TaskScreen(
                            tasks,
                            taskViewModel,
                            home.cards,
                            home.home?.canManage == true,
                            linkedPurchases = { task, enabled ->
                                val generation = tasks.list?.generation ?: return@TaskScreen
                                PurchasesInTask(
                                    task.id,
                                    generation,
                                    enabled,
                                    tasks.loading,
                                    purchaseLinks,
                                    create = {
                                        purchaseViewModel.openFormForTask(it)
                                        purchaseFromTask = true
                                    },
                                    open = { purchase, target ->
                                        purchaseViewModel.openDetail(purchase.id, purchase, target.generation)
                                        purchaseFromTask = true
                                    },
                                )
                            },
                            fromCalendar = taskFromCalendar != null,
                        ) {
                            section =
                                when {
                                    taskFromCalendar == null -> {
                                        Section.HOME
                                    }

                                    purchaseFromCalendar && purchases.page is PurchasePage.Detail -> {
                                        Section.PURCHASES
                                    }

                                    else -> {
                                        purchaseFromCalendar = false
                                        Section.CALENDAR
                                    }
                                }
                            taskFromCalendar = null
                        }
                    }

                    section == Section.HOME && !purchaseAccess.blocked && sessionAccess.rejection == null -> {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(stringResource(R.string.finance_home), style = MaterialTheme.typography.titleLarge)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (configured) {
                                    Button(
                                        onClick = {
                                            section = Section.TASKS
                                            taskViewModel.open(homeZone, add = true)
                                        },
                                        modifier = Modifier.weight(1f),
                                    ) { Text(stringResource(R.string.task_add)) }
                                }
                                Button(
                                    onClick = {
                                        section = Section.PURCHASES
                                        purchaseViewModel.openForm()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(R.string.finance_add_purchase)) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { section = Section.FINANCES }, modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.finance_title))
                                }
                                OutlinedButton(onClick = { openReport(null) }, modifier = Modifier.weight(1f)) {
                                    Text(stringResource(R.string.report_open))
                                }
                            }
                            if (!canOpenTasks) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { section = Section.PURCHASES }) {
                                        Text(stringResource(R.string.finance_purchases))
                                    }
                                    TextButton(onClick = { section = Section.CALENDAR }) {
                                        Text(stringResource(R.string.calendar_title))
                                    }
                                    TextButton(onClick = homeViewModel::openCabinet) {
                                        Text(stringResource(R.string.home_cabinet))
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        LaunchedEffect(Unit) {
                            purchaseViewModel.refresh()
                            purchaseViewModel.refreshOptions()
                        }
                        Column {
                            if (!purchaseFromTask && !purchaseFromCalendar) {
                                TextButton(onClick = { section = Section.HOME }) { Text(stringResource(R.string.finance_home)) }
                            }
                            if (home.notice == HomeNotice.ALREADY_CONFIGURED) HomeNoticeText(HomeNotice.ALREADY_CONFIGURED)
                            PurchaseScreen(
                                purchaseViewModel,
                                openCabinet = homeViewModel::openCabinet,
                                catalog = catalog,
                                openCategories = categoryViewModel::open,
                                createCategory = categoryViewModel::openCreate,
                                refreshCategories = categoryViewModel::refresh,
                                openRefund = refundViewModel::openPurchase,
                                relatedTask = { purchase, details, generation ->
                                    RelatedTask(
                                        purchase,
                                        details,
                                        generation,
                                        purchaseLinks,
                                        openTask = { target ->
                                            purchaseFromTask = false
                                            when {
                                                purchaseFromCalendar -> {
                                                    val fallback =
                                                        calendarState.tasks
                                                            ?.takeIf { it.generation == target.generation }
                                                            ?.tasks
                                                            ?.firstOrNull { it.id == target.id }
                                                    taskFromCalendar = target.copy(calendarFallback = fallback)
                                                    section = Section.TASKS
                                                }

                                                section == Section.TASKS -> {
                                                    taskViewModel.openRelated(target)
                                                }

                                                else -> {
                                                    taskFromPurchase = target
                                                    section = Section.TASKS
                                                }
                                            }
                                        },
                                        refreshPurchase = purchaseViewModel::refreshDetails,
                                    )
                                },
                                returnToCalendar =
                                    if (purchaseFromCalendar) {
                                        {
                                            purchaseViewModel.closeDetail()
                                            purchaseFromCalendar = false
                                            section = Section.CALENDAR
                                        }
                                    } else {
                                        null
                                    },
                                openSetup = {
                                    homeViewModel.refresh()
                                    purchaseViewModel.refresh()
                                    categoryViewModel.refresh()
                                },
                            )
                        }
                    }
                }
            }
            val shownRefund = refund
            if (shownRefund != null && signedIn && !purchaseAccess.blocked && sessionAccess.rejection == null) {
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refundViewModel.refresh() }
                RefundScreen(shownRefund, refundViewModel, catalog, refundViewModel::close) { TestVersionLabel() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        rutina.purchaseScreenVisible = true
    }

    override fun onStop() {
        rutina.purchaseScreenVisible = false
        super.onStop()
    }

    override fun onRestart() {
        super.onRestart()
        if (authViewModel.state.value == AuthState.SignedIn) {
            homeViewModel.refresh()
            purchaseViewModel.refresh()
            categoryViewModel.refresh()
            taskViewModel.refreshCached()
        }
    }
}

@androidx.compose.runtime.Composable
private fun MainNavigation(
    section: Section,
    enabled: Boolean,
    onSection: (Section) -> Unit,
    onCabinet: () -> Unit,
) {
    val palette = MaterialTheme.colorScheme
    val itemColors =
        NavigationBarItemDefaults.colors(
            selectedIconColor = palette.onPrimaryContainer,
            selectedTextColor = palette.primary,
            indicatorColor = palette.primaryContainer,
        )
    NavigationBar(containerColor = palette.surfaceContainerLowest) {
        NavigationBarItem(
            section == Section.HOME,
            { onSection(Section.HOME) },
            { Text("⌂") },
            enabled = enabled,
            label = { Text(stringResource(R.string.finance_home)) },
            colors = itemColors,
        )
        NavigationBarItem(
            section == Section.PURCHASES,
            { onSection(Section.PURCHASES) },
            { Text("≡") },
            enabled = enabled,
            label = { Text(stringResource(R.string.finance_purchases)) },
            colors = itemColors,
        )
        NavigationBarItem(
            section == Section.TASKS,
            { onSection(Section.TASKS) },
            { Text("✓") },
            enabled = enabled,
            label = { Text(stringResource(R.string.task_title)) },
            colors = itemColors,
        )
        NavigationBarItem(
            section == Section.CALENDAR,
            { onSection(Section.CALENDAR) },
            { Text("▦") },
            enabled = enabled,
            label = { Text(stringResource(R.string.calendar_title)) },
            colors = itemColors,
        )
        NavigationBarItem(
            false,
            onCabinet,
            { Text("○") },
            enabled = enabled,
            label = { Text(stringResource(R.string.home_cabinet)) },
            colors = itemColors,
        )
    }
}
