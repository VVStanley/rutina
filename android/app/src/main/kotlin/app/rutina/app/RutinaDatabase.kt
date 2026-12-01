package app.rutina.app

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import app.rutina.feature.purchases.data.CachedPurchase
import app.rutina.feature.purchases.data.PurchaseCacheQueries
import app.rutina.feature.purchases.data.PurchaseCacheUpdate

@Database(entities = [CachedPurchase::class, PurchaseCacheUpdate::class], version = 1, exportSchema = true)
internal abstract class RutinaDatabase : RoomDatabase() {
    abstract fun purchases(): PurchaseCacheQueries

    companion object {
        fun open(
            context: Context,
            name: String = "rutina-purchases.db",
        ): RutinaDatabase = Room.databaseBuilder(context, RutinaDatabase::class.java, name).build()
    }
}
