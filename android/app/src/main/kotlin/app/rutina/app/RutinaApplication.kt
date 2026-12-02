package app.rutina.app

import android.app.Application
import android.util.Log
import app.rutina.BuildConfig
import app.rutina.core.network.ApiClient
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.RoomPurchaseCache

class RutinaApplication : Application() {
    @Volatile internal var purchaseScreenVisible = false

    private val api by lazy { ApiClient(BuildConfig.API_BASE_URL) }
    internal val auth by lazy { AuthRepository(AuthApiClient(api), SessionStore(this)) }
    internal val purchases by lazy {
        val database = RutinaDatabase.open(this)
        PurchaseRepository(
            remote = PurchaseApi(api, auth::storedToken, auth::recheckSession, auth::rejectSession),
            cache = RoomPurchaseCache(database, database.purchases()),
            session = auth::purchaseSession,
            setOfflineAccess = auth::setOfflineAccess,
            logError = { Log.e("RutinaPurchases", it) },
            homeAccess = auth.purchaseHomeAccess,
        )
    }
}
