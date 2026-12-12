package com.dashsync.nb522

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Environment
import androidx.room.Room
import com.dashsync.nb522.data.db.AppDatabase
import com.dashsync.nb522.data.secure.SecureStore
import com.dashsync.nb522.data.settings.SettingsRepository
import com.dashsync.nb522.gps.GpsStore
import com.dashsync.nb522.mega.MegaClient
import com.dashsync.nb522.mega.MegaRepository
import com.dashsync.nb522.sync.ClipImporter
import com.dashsync.nb522.sync.SyncScheduler
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Conteneur de dépendances (injection manuelle). */
class AppContainer(context: Context) {
    val secure = SecureStore(context)
    val settings = SettingsRepository(context)
    val db: AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, "dashsync.db").build()
    val dao = db.clipDao()
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    val mega = MegaRepository(MegaClient(http, BuildConfig.MEGA_APP_KEY), secure, settings, dao)
    val clipsDir: File = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(context.filesDir, "clips")
    val gps = GpsStore(File(context.filesDir, "gps"))
    val importer = ClipImporter(dao, gps, clipsDir)
    val scheduler = SyncScheduler(context, settings)
}

class App : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_SYNC, "Synchronisation", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Import depuis la dashcam et envoi vers MEGA"
            }
        )
        container.scheduler.schedulePeriodicUpload()
    }

    companion object {
        const val CHANNEL_SYNC = "sync"
    }
}

val Context.container: AppContainer get() = (applicationContext as App).container
