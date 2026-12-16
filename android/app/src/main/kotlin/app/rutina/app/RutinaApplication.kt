package app.rutina.app

import android.app.Application
import android.util.Log
import app.rutina.BuildConfig
import app.rutina.core.network.ApiClient
import app.rutina.core.network.ErrorCode
import app.rutina.feature.auth.data.AuthApiClient
import app.rutina.feature.auth.data.AuthRepository
import app.rutina.feature.auth.data.SessionStore
import app.rutina.feature.home.data.HomeApi
import app.rutina.feature.home.data.HomeRepository
import app.rutina.feature.notes.data.NoteApi
import app.rutina.feature.notes.data.NoteRepository
import app.rutina.feature.payments.data.PaymentApi
import app.rutina.feature.payments.data.PaymentRepository
import app.rutina.feature.purchases.data.CategoryRepository
import app.rutina.feature.purchases.data.PurchaseApi
import app.rutina.feature.purchases.data.PurchaseRepository
import app.rutina.feature.purchases.data.RoomPurchaseCache
import app.rutina.feature.tasks.data.TaskApi
import app.rutina.feature.tasks.data.TaskRepository

class RutinaApplication : Application() {
    @Volatile internal var purchaseScreenVisible = false

    private val api by lazy { ApiClient(BuildConfig.API_BASE_URL) }
    private val database by lazy { RutinaDatabase.open(this) }
    internal val auth by lazy { AuthRepository(AuthApiClient(api), SessionStore(this)) }
    private val purchaseApi by lazy { PurchaseApi(api, auth::storedToken, auth::recheckSession, auth::rejectSession) }
    internal val categories by lazy {
        CategoryRepository(
            purchaseApi,
            database.categories(),
            auth::purchaseSession,
            auth.purchaseHomeAccess,
            auth.homeGeneration,
            purchases::refreshCategories,
            { Log.e("RutinaCategories", "Category cache unavailable") },
        )
    }
    internal val home by lazy {
        HomeRepository(
            HomeApi(api, auth::rejectSession, auth::denyOfflineFamily),
            auth::purchaseSession,
            database.home(),
            auth.purchaseHomeAccess,
            auth::allowOfflineFamily,
            { token -> auth.rejectSession(token, ErrorCode.PURCHASE_HOME_NOT_CONFIGURED) },
            { Log.e("RutinaHome", "Family cache unavailable") },
            auth.homeGeneration,
        )
    }
    internal val purchases by lazy {
        PurchaseRepository(
            remote = purchaseApi,
            cache = RoomPurchaseCache(database, database.purchases(), database.finances(), database.categories()),
            session = auth::purchaseSession,
            setOfflineAccess = { session, allowed, access -> auth.setOfflineAccess(session, allowed, access, includeCategories = true) },
            logError = { Log.e("RutinaPurchases", it) },
            homeAccess = auth.purchaseHomeAccess,
            replacementGeneration = auth.homeGeneration,
            confirmGeneration = auth::confirmGeneration,
        )
    }
    internal val payments by lazy { PaymentRepository(PaymentApi(purchaseApi), auth, database) }
    internal val notes by lazy {
        NoteRepository(NoteApi(api, auth::rejectSession, auth::recheckSession), auth, database)
    }
    internal val tasks by lazy {
        TaskRepository(
            TaskApi(api, auth::rejectSession, auth::recheckSession),
            auth,
            database,
            { Log.e("RutinaTasks", "Task cache unavailable") },
        )
    }
}
