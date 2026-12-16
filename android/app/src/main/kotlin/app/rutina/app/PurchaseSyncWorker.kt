package app.rutina.app

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

private const val PURCHASE_SYNC_WORK = "purchase-sync"
private const val PERIOD_HOURS = 1L
private const val RETRY_MINUTES = 15L

internal class PurchaseSyncWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val app = applicationContext as RutinaApplication
        if (app.purchaseScreenVisible) return Result.success()
        val retryPurchases = app.purchases.retryBackgroundRefresh()
        val retryTasks = app.tasks.refreshInBackground()
        val retryNotes = app.notes.retryBackgroundRefresh()
        val retryPayments = app.payments.refreshInBackground()
        return if (retryPurchases || retryTasks || retryNotes || retryPayments) Result.retry() else Result.success()
    }
}

internal fun schedulePurchaseSync(context: Context) {
    val work =
        PeriodicWorkRequestBuilder<PurchaseSyncWorker>(PERIOD_HOURS, TimeUnit.HOURS)
            .setInitialDelay(PERIOD_HOURS, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_MINUTES, TimeUnit.MINUTES)
            .build()
    WorkManager.getInstance(context).enqueueUniquePeriodicWork(PURCHASE_SYNC_WORK, ExistingPeriodicWorkPolicy.KEEP, work)
}
