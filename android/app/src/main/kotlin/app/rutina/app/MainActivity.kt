package app.rutina.app

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.BuildConfig
import app.rutina.core.network.ApiClient
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.ui.AuthScreen
import app.rutina.feature.auth.ui.AuthState
import app.rutina.feature.auth.ui.AuthViewModel
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseDatabase
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.RoomPurchaseCache
import app.rutina.feature.purchases.ui.PurchaseScreen
import app.rutina.feature.purchases.ui.PurchaseViewModel

class MainActivity : ComponentActivity() {
    private val api by lazy { ApiClient(BuildConfig.API_BASE_URL) }
    private val auth by lazy { AuthRepository(AuthApiClient(api), SessionStore(applicationContext)) }
    private val authViewModel: AuthViewModel by viewModels { AuthViewModel.factory(auth) }
    private val purchaseViewModel: PurchaseViewModel by viewModels {
        PurchaseViewModel.factory(
            PurchaseRepository(
                remote = PurchaseApi(api, auth::storedToken, auth::invalidateToken),
                cache = RoomPurchaseCache(PurchaseDatabase.open(applicationContext)),
                session = auth::purchaseSession,
                setOfflineAccess = auth::setOfflineAccess,
                logError = { Log.e("RutinaPurchases", it) },
            ),
            authViewModel::sessionRejected,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val authState by authViewModel.state.collectAsStateWithLifecycle()
            RutinaScreen {
                if (authState == AuthState.SignedIn) {
                    LaunchedEffect(Unit) { purchaseViewModel.refresh() }
                    PurchaseScreen(purchaseViewModel)
                } else {
                    AuthScreen(authState, authViewModel)
                }
            }
        }
    }

    override fun onRestart() {
        super.onRestart()
        if (authViewModel.state.value == AuthState.SignedIn) purchaseViewModel.refresh()
    }
}
