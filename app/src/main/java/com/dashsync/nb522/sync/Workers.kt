package com.dashsync.nb522.sync

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.dashsync.nb522.App
import com.dashsync.nb522.R
import com.dashsync.nb522.camera.BluetoothCamera
import com.dashsync.nb522.camera.BtWake
import com.dashsync.nb522.camera.CameraNetwork
import com.dashsync.nb522.camera.SdCardSource
import com.dashsync.nb522.camera.WifiScanner
import com.dashsync.nb522.container
import com.dashsync.nb522.core.Format
import com.dashsync.nb522.data.secure.SecureStore
import com.dashsync.nb522.data.settings.SettingsRepository
import com.dashsync.nb522.mega.MegaException
import com.dashsync.nb522.mega.StorageFullException
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.TimeUnit

object WorkKeys {
    const val SOURCE = "source"
    const val TREE = "tree"
    const val MESSAGE = "message"
    const val PROGRESS = "progress"
    const val UNIQUE_IMPORT = "import"
    const val UNIQUE_UPLOAD = "mega-upload"
    const val UNIQUE_UPLOAD_PERIODIC = "mega-upload-periodic"
}

private fun CoroutineWorker.foregroundInfo(id: Int, title: String, text: String, percent: Int?): ForegroundInfo {
    val n = NotificationCompat.Builder(applicationContext, App.CHANNEL_SYNC)
        .setSmallIcon(R.drawable.ic_launcher)
        .setContentTitle(title)
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(100, percent ?: 0, percent == null)
        .build()
    return ForegroundInfo(id, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
}

/** Import des clips depuis la caméra (Wi-Fi) ou depuis une carte SD. */
class ImportWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo() = foregroundInfo(NOTIF_ID, "Import des vidéos", "Préparation…", null)

    override suspend fun doWork(): Result {
        val c = applicationContext.container
        val s = c.settings.current
        val fromSd = inputData.getString(WorkKeys.SOURCE) == "sd"
        runCatching { setForeground(getForegroundInfo()) }

        var lease: CameraNetwork.Lease? = null
        var bt: BtWake? = null
        return try {
            val source = if (fromSd) {
                SdCardSource(applicationContext, Uri.parse(inputData.getString(WorkKeys.TREE)))
            } else {
                // 1. Bluetooth : comme l'application officielle, on se connecte d'abord à la caméra choisie.
                if (s.btAddress.isNotBlank()) {
                    val btc = BluetoothCamera(applicationContext)
                    if (btc.hasPermissions() && btc.isEnabled) {
                        setProgress(workDataOf(WorkKeys.MESSAGE to "Connexion Bluetooth à ${s.btName.ifBlank { s.btAddress }}…"))
                        bt = btc.wake(s.btAddress)
                        if (bt != null) delay(3_000) // laisse à la caméra le temps d'activer son Wi-Fi
                    }
                }
                // 2. Wi-Fi de la caméra.
                val netState = WifiScanner(applicationContext).networkReport()
                if (netState.vpnActive) throw IOException(WifiScanner.VPN_WARNING)
                if (s.cameraSsid.isBlank() && netState.wifiHasInternet) {
                    throw IOException(
                        "Le téléphone est connecté au Wi-Fi de votre box, pas à celui de la caméra. Connectez-vous au Wi-Fi " +
                            "« Nextbase… » de la caméra, ou choisissez-le dans Réglages › Caméra (Wi-Fi) › Choisir le réseau Wi-Fi."
                    )
                }
                setProgress(workDataOf(WorkKeys.MESSAGE to "Connexion au Wi-Fi de la caméra…"))
                val password = c.secure.get(SecureStore.CAMERA_WIFI_PASSWORD)
                var ssid = s.cameraSsid
                val hint = bt?.ssidHint
                if (ssid.isBlank() && hint != null && !password.isNullOrEmpty()) {
                    ssid = hint
                    c.settings.update { it.copy(cameraSsid = hint) }
                }
                val net = CameraNetwork(applicationContext)
                lease = net.acquire(ssid, password)
                net.resolveSource(s, net.httpFor(c.http, lease.network), lease.network) { url -> c.settings.update { it.copy(cameraUrl = url) } }
            }
            val result = c.importer.import(source, s.protectedOnly, isCamera = !fromSd) { name, i, total, done, size ->
                val pct = if (size > 0) (done * 100 / size).toInt() else null
                val msg = "Clip ${minOf(i + 1, total)}/$total · $name · ${Format.bytes(done)}"
                setProgress(workDataOf(WorkKeys.MESSAGE to msg, WorkKeys.PROGRESS to (pct ?: -1)))
                runCatching { setForeground(foregroundInfo(NOTIF_ID, "Import des vidéos", msg, pct)) }
            }
            if (s.autoUpload && c.mega.isLoggedIn) c.scheduler.enqueueUpload()
            Result.success(workDataOf(WorkKeys.MESSAGE to
                "${result.found} clips trouvés, ${result.downloaded} importés, ${result.skipped} déjà présents"))
        } catch (e: Exception) {
            Result.failure(workDataOf(WorkKeys.MESSAGE to (e.message ?: e.javaClass.simpleName)))
        } finally {
            lease?.close()
            bt?.close()
        }
    }

    companion object { const val NOTIF_ID = 1001 }
}

/** Envoi des clips en attente vers MEGA, en respectant le stockage maximum défini. */
class MegaUploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun getForegroundInfo() = foregroundInfo(NOTIF_ID, "Envoi vers MEGA", "Préparation…", null)

    override suspend fun doWork(): Result {
        val c = applicationContext.container
        if (!c.mega.isLoggedIn) return Result.failure(workDataOf(WorkKeys.MESSAGE to "Non connecté à MEGA"))
        if (c.dao.pendingUploads().isEmpty() && tags.contains(TAG_PERIODIC)) return Result.success()
        runCatching { setForeground(getForegroundInfo()) }
        return try {
            val n = c.mega.uploadPending { name, i, total, sent, size ->
                val pct = if (size > 0) (sent * 100 / size).toInt() else 0
                val msg = "Clip ${i + 1}/$total · $name · $pct %"
                setProgress(workDataOf(WorkKeys.MESSAGE to msg, WorkKeys.PROGRESS to pct))
                runCatching { setForeground(foregroundInfo(NOTIF_ID, "Envoi vers MEGA", msg, pct)) }
            }
            Result.success(workDataOf(WorkKeys.MESSAGE to "$n clip(s) envoyé(s) sur MEGA"))
        } catch (e: StorageFullException) {
            Result.failure(workDataOf(WorkKeys.MESSAGE to e.message))
        } catch (e: MegaException) {
            if (e.code == MegaException.ESID || e.code == MegaException.EOVERQUOTA || runAttemptCount >= 5) {
                Result.failure(workDataOf(WorkKeys.MESSAGE to e.message))
            } else Result.retry()
        } catch (e: IOException) {
            if (runAttemptCount >= 5) Result.failure(workDataOf(WorkKeys.MESSAGE to e.message)) else Result.retry()
        }
    }

    companion object {
        const val NOTIF_ID = 1002
        const val TAG_PERIODIC = "periodic"
    }
}

class SyncScheduler(private val context: Context, private val settings: SettingsRepository) {

    private val wm get() = WorkManager.getInstance(context)

    private fun uploadConstraints() = Constraints.Builder()
        .setRequiredNetworkType(if (settings.current.wifiOnlyUpload) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresStorageNotLow(false)
        .build()

    fun enqueueCameraImport() {
        wm.enqueueUniqueWork(
            WorkKeys.UNIQUE_IMPORT, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ImportWorker>().setInputData(workDataOf(WorkKeys.SOURCE to "wifi")).build()
        )
    }

    fun enqueueSdImport(tree: Uri) {
        wm.enqueueUniqueWork(
            WorkKeys.UNIQUE_IMPORT, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<ImportWorker>()
                .setInputData(workDataOf(WorkKeys.SOURCE to "sd", WorkKeys.TREE to tree.toString())).build()
        )
    }

    fun enqueueUpload() {
        wm.enqueueUniqueWork(
            WorkKeys.UNIQUE_UPLOAD, ExistingWorkPolicy.APPEND_OR_REPLACE,
            OneTimeWorkRequestBuilder<MegaUploadWorker>()
                .setConstraints(uploadConstraints())
                .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
        )
    }

    fun cancelImport() = wm.cancelUniqueWork(WorkKeys.UNIQUE_IMPORT)
    fun cancelUpload() = wm.cancelUniqueWork(WorkKeys.UNIQUE_UPLOAD)

    /** Filet de sécurité : relance périodique des envois en attente. */
    fun schedulePeriodicUpload() {
        wm.enqueueUniquePeriodicWork(
            WorkKeys.UNIQUE_UPLOAD_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<MegaUploadWorker>(6, TimeUnit.HOURS)
                .setConstraints(uploadConstraints())
                .addTag(MegaUploadWorker.TAG_PERIODIC)
                .build()
        )
    }
}
