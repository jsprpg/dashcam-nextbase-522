package com.dashsync.nb522.camera

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import kotlinx.coroutines.delay

/** Réseau Wi-Fi visible depuis le téléphone. */
data class WifiAp(val ssid: String, val level: Int, val secured: Boolean) {
    val looksLikeCamera: Boolean get() = BtDevice.NAME_HINTS.any { ssid.contains(it, ignoreCase = true) }
}

/** État réseau du téléphone utile pour expliquer un échec de connexion à la caméra. */
data class NetworkReport(
    /** Un VPN est actif : il empêche souvent d'atteindre les appareils du réseau local. */
    val vpnActive: Boolean,
    /** Le Wi-Fi connecté donne accès à Internet : c'est probablement une box, pas la caméra. */
    val wifiHasInternet: Boolean,
    val wifiConnected: Boolean,
)

class WifiScanner(private val context: Context) {

    private val wm get() = context.applicationContext.getSystemService(WifiManager::class.java)

    /** Lance un scan Wi-Fi et renvoie les réseaux visibles (ceux qui ressemblent à une Nextbase en tête). */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    suspend fun scan(): List<WifiAp> {
        runCatching { wm.startScan() } // limité par Android à quelques scans / 2 min : les derniers résultats restent valables
        delay(4_000)
        return runCatching { wm.scanResults }.getOrDefault(emptyList())
            .filter { !it.SSID.isNullOrBlank() }
            .groupBy { it.SSID }
            .map { (ssid, list) ->
                val best = list.maxBy { it.level }
                WifiAp(ssid, best.level, best.capabilities.contains("WPA") || best.capabilities.contains("SAE") || best.capabilities.contains("WEP"))
            }
            .sortedWith(compareByDescending<WifiAp> { it.looksLikeCamera }.thenByDescending { it.level })
    }

    fun networkReport(): NetworkReport {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val caps = cm.allNetworks.mapNotNull { cm.getNetworkCapabilities(it) }
        val vpn = caps.any { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        val wifi = caps.filter { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
        return NetworkReport(
            vpnActive = vpn,
            wifiHasInternet = wifi.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) },
            wifiConnected = wifi.isNotEmpty(),
        )
    }

    companion object {
        const val VPN_WARNING = "Un VPN est actif sur le téléphone : il bloque l'accès à la caméra. Désactivez-le le temps de l'import."
        const val HOME_WIFI_WARNING = "Le téléphone est connecté à un Wi-Fi avec Internet (votre box ?), pas au Wi-Fi de la caméra."
    }
}
