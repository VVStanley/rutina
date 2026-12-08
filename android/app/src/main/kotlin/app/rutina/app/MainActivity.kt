package app.rutina.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.feature.auth.ui.AuthScreen
import app.rutina.feature.auth.ui.AuthState
import app.rutina.feature.auth.ui.AuthViewModel
import app.rutina.feature.home.ui.HomeNotice
import app.rutina.feature.home.ui.HomeNoticeText
import app.rutina.feature.home.ui.HomeScreen
import app.rutina.feature.home.ui.HomeViewModel
import app.rutina.feature.purchases.ui.CategoryScreen
import app.rutina.feature.purchases.ui.CategoryViewModel
import app.rutina.feature.purchases.ui.PurchaseScreen
import app.rutina.feature.purchases.ui.PurchaseViewModel

class MainActivity : ComponentActivity() {
    private val rutina: RutinaApplication get() = application as RutinaApplication
    private val authViewModel: AuthViewModel by viewModels { AuthViewModel.factory(rutina.auth) }
    private val homeViewModel: HomeViewModel by viewModels { HomeViewModel.factory(rutina.home) }
    private val categoryViewModel: CategoryViewModel by viewModels {
        CategoryViewModel.factory(rutina.categories, rutina.auth.purchaseHomeAccess, rutina.auth.sessionAccess)
    }
    private val purchaseViewModel: PurchaseViewModel by viewModels {
        PurchaseViewModel.factory(rutina.purchases, rutina.auth.sessionAccess, categoryViewModel::refresh)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        schedulePurchaseSync(this)
        enableEdgeToEdge()
        setContent {
            val authState by authViewModel.state.collectAsStateWithLifecycle()
            val home by homeViewModel.state.collectAsStateWithLifecycle()
            val categories by categoryViewModel.state.collectAsStateWithLifecycle()
            val purchaseAccess by rutina.auth.purchaseHomeAccess.collectAsStateWithLifecycle()
            val sessionAccess by rutina.auth.sessionAccess.collectAsStateWithLifecycle()
            val signedIn = authState == AuthState.SignedIn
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
                }
            }
            LaunchedEffect(purchaseAccess) {
                if (signedIn && purchaseAccess.blocked && (home.home?.accountingStartsOn != null || home.cabinet)) {
                    homeViewModel.onHomeRestricted()
                }
            }
            LaunchedEffect(signedIn, home.loaded, home.home?.accountingStartsOn) {
                if (signedIn && home.loaded && !purchaseAccess.blocked && (home.home == null || home.home?.accountingStartsOn != null)) {
                    categoryViewModel.refresh()
                }
            }
            RutinaScreen {
                when {
                    !signedIn -> {
                        AuthScreen(authState, authViewModel)
                    }

                    !home.loaded -> {
                        LinearProgressIndicator()
                    }

                    home.cabinet || (home.home != null && home.home?.accountingStartsOn == null) -> {
                        HomeScreen(home, homeViewModel)
                    }

                    categories.open && visibleCategories -> {
                        CategoryScreen(categories, home.home?.canManage == true, categoryViewModel)
                    }

                    else -> {
                        LaunchedEffect(Unit) {
                            if (homeViewModel.takePurchaseRoute()) purchaseViewModel.openListAfterSetup() else purchaseViewModel.refresh()
                            purchaseViewModel.refreshOptions()
                        }
                        Column {
                            if (home.notice == HomeNotice.ALREADY_CONFIGURED) HomeNoticeText(HomeNotice.ALREADY_CONFIGURED)
                            PurchaseScreen(
                                purchaseViewModel,
                                openCabinet = homeViewModel::openCabinet,
                                catalog = catalog,
                                openCategories = categoryViewModel::open,
                                createCategory = categoryViewModel::openCreate,
                                refreshCategories = categoryViewModel::refresh,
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
        }
    }
}
