package com.dashsync.nb522.data.settings

import android.content.Context
import com.dashsync.nb522.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class CameraProtocol { NOVATEK, HTML_INDEX }

/** Que faire quand le prochain envoi dépasserait le stockage maximum défini pour MEGA. */
enum class QuotaPolicy { DELETE_OLDEST, STOP }

data class AppSettings(
    // Caméra
    val cameraUrl: String = BuildConfig.DEFAULT_CAMERA_URL,
    val cameraProtocol: CameraProtocol = CameraProtocol.NOVATEK,
    val cameraFolders: String = "/DCIM/",
    val cameraSsid: String = "",
    val protectedOnly: Boolean = false,
    /** Caméra choisie dans la liste Bluetooth (adresse MAC + nom affiché). */
    val btAddress: String = "",
    val btName: String = "",
    // Trajets
    val clipLengthSec: Int = 60,
    val tripGapMin: Int = 5,
    // MEGA
    val megaFolder: String = "Dashcam Nextbase 522",
    val megaMaxGb: Double = 20.0,
    val quotaPolicy: QuotaPolicy = QuotaPolicy.DELETE_OLDEST,
    val keepProtected: Boolean = true,
    val wifiOnlyUpload: Boolean = true,
    val deleteLocalAfterUpload: Boolean = true,
    val autoUpload: Boolean = true,
) {
    val megaMaxBytes: Long get() = (megaMaxGb * 1024.0 * 1024.0 * 1024.0).toLong()
    val clipLengthMs: Long get() = clipLengthSec * 1000L
    val tripGapMs: Long get() = tripGapMin * 60_000L
    val cameraFolderList: List<String>
        get() = cameraFolders.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
}

class SettingsRepository(context: Context) {

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()
    val current: AppSettings get() = _settings.value

    private fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            cameraUrl = prefs.getString("cameraUrl", d.cameraUrl)!!,
            cameraProtocol = enumOr(prefs.getString("cameraProtocol", null), d.cameraProtocol),
            cameraFolders = prefs.getString("cameraFolders", d.cameraFolders)!!,
            cameraSsid = prefs.getString("cameraSsid", d.cameraSsid)!!,
            protectedOnly = prefs.getBoolean("protectedOnly", d.protectedOnly),
            btAddress = prefs.getString("btAddress", d.btAddress)!!,
            btName = prefs.getString("btName", d.btName)!!,
            clipLengthSec = prefs.getInt("clipLengthSec", d.clipLengthSec),
            tripGapMin = prefs.getInt("tripGapMin", d.tripGapMin),
            megaFolder = prefs.getString("megaFolder", d.megaFolder)!!,
            megaMaxGb = prefs.getFloat("megaMaxGb", d.megaMaxGb.toFloat()).toDouble(),
            quotaPolicy = enumOr(prefs.getString("quotaPolicy", null), d.quotaPolicy),
            keepProtected = prefs.getBoolean("keepProtected", d.keepProtected),
            wifiOnlyUpload = prefs.getBoolean("wifiOnlyUpload", d.wifiOnlyUpload),
            deleteLocalAfterUpload = prefs.getBoolean("deleteLocalAfterUpload", d.deleteLocalAfterUpload),
            autoUpload = prefs.getBoolean("autoUpload", d.autoUpload),
        )
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val s = transform(_settings.value)
        prefs.edit()
            .putString("cameraUrl", s.cameraUrl.trim().trimEnd('/'))
            .putString("cameraProtocol", s.cameraProtocol.name)
            .putString("cameraFolders", s.cameraFolders)
            .putString("cameraSsid", s.cameraSsid)
            .putBoolean("protectedOnly", s.protectedOnly)
            .putString("btAddress", s.btAddress)
            .putString("btName", s.btName)
            .putInt("clipLengthSec", s.clipLengthSec)
            .putInt("tripGapMin", s.tripGapMin)
            .putString("megaFolder", s.megaFolder)
            .putFloat("megaMaxGb", s.megaMaxGb.toFloat())
            .putString("quotaPolicy", s.quotaPolicy.name)
            .putBoolean("keepProtected", s.keepProtected)
            .putBoolean("wifiOnlyUpload", s.wifiOnlyUpload)
            .putBoolean("deleteLocalAfterUpload", s.deleteLocalAfterUpload)
            .putBoolean("autoUpload", s.autoUpload)
            .apply()
        _settings.value = s
    }

    /** Identifiant du dossier MEGA mis en cache (nom de dossier -> handle). */
    var megaFolderHandle: String?
        get() = prefs.getString("megaFolderHandle", null)
        set(v) = prefs.edit().putString("megaFolderHandle", v).apply()

    var megaFolderHandleName: String?
        get() = prefs.getString("megaFolderHandleName", null)
        set(v) = prefs.edit().putString("megaFolderHandleName", v).apply()

    private inline fun <reified E : Enum<E>> enumOr(value: String?, default: E): E =
        value?.let { v -> enumValues<E>().firstOrNull { it.name == v } } ?: default
}
