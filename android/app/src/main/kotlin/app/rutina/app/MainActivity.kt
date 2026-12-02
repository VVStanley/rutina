package app.rutina.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.rutina.feature.auth.ui.AuthScreen
import app.rutina.feature.auth.ui.AuthState
import app.rutina.feature.auth.ui.AuthViewModel
import app.rutina.feature.purchases.ui.PurchaseScreen
import app.rutina.feature.purchases.ui.PurchaseViewModel

class MainActivity : ComponentActivity() {
    private val rutina: RutinaApplication get() = application as RutinaApplication
    private val authViewModel: AuthViewModel by viewModels { AuthViewModel.factory(rutina.auth) }
    private val purchaseViewModel: PurchaseViewModel by viewModels {
        PurchaseViewModel.factory(rutina.purchases, rutina.auth.sessionAccess)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        schedulePurchaseSync(this)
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
        if (authViewModel.state.value == AuthState.SignedIn) purchaseViewModel.refresh()
    }
}
