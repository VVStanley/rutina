package app.rutina.app

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import app.rutina.R

class QaPurchaseSyncActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val work =
            OneTimeWorkRequestBuilder<PurchaseSyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork("qa-purchase-sync", ExistingWorkPolicy.REPLACE, work)
        Toast.makeText(applicationContext, R.string.qa_background_sync_queued, Toast.LENGTH_SHORT).show()
        finish()
    }
}
