package app.rutina.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import app.rutina.BuildConfig
import app.rutina.core.network.ApiClient
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.auth.ui.AuthScreen
import app.rutina.feature.auth.ui.AuthViewModel

class MainActivity : ComponentActivity() {
    private val authViewModel: AuthViewModel by viewModels {
        val api = AuthApiClient(ApiClient(BuildConfig.API_BASE_URL))
        AuthViewModel.factory(AuthRepository(api, SessionStore(applicationContext)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AuthScreen(authViewModel) }
    }

    override fun onStart() {
        super.onStart()
        authViewModel.refreshAfterReturn()
    }
}
