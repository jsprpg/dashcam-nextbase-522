package com.dashsync.nb522.camera

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import com.dashsync.nb522.data.settings.AppSettings
import com.dashsync.nb522.data.settings.CameraProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** Configuration Wi-Fi trouvée automatiquement par le diagnostic. */
data class CameraDetection(val baseUrl: String, val protocol: CameraProtocol, val folders: String?, val files: Int)

/**
 * Diagnostic de connexion à la caméra. L'API de la Nextbase 522GW n'étant pas documentée, on observe ce que la
 * caméra expose réellement (adresse, ports, réponses HTTP, services Bluetooth) pour s'y adapter, et on produit un
 * rapport texte à partager. Le rapport ne contient pas le mot de passe Wi-Fi saisi dans l'application.
 */
class CameraDiagnostics(private val context: Context, private val baseHttp: OkHttpClient) {

    private val cm = context.getSystemService(ConnectivityManager::class.java)

    // ---------------------------------------------------------------------------------------------
    // Wi-Fi
    // ---------------------------------------------------------------------------------------------

    suspend fun runWifi(settings: AppSettings, wifiPassword: String?, log: (String) -> Unit): CameraDetection? =
        withContext(Dispatchers.IO) {
            log("=== Diagnostic Wi-Fi (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}) ===")
            log("SSID connecté : ${currentSsid()}")
            val scanner = WifiScanner(context)
            val state = scanner.networkReport()
            if (state.vpnActive) log("!!! ${WifiScanner.VPN_WARNING}")
            if (state.wifiHasInternet && settings.cameraSsid.isBlank()) log("!!! ${WifiScanner.HOME_WIFI_WARNING}")
            @Suppress("DEPRECATION")
            val wifis = cm.allNetworks.filter {
                val c = cm.getNetworkCapabilities(it)
                c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            if (wifis.isEmpty()) log("Aucun réseau Wi-Fi actif sur le téléphone.")
            wifis.forEach { describe(it, log) }

            log("")
            log("Réseaux Wi-Fi visibles :")
            val aps = runCatching { scanner.scan() }.getOrDefault(emptyList())
            if (aps.isEmpty()) log("  aucun (autorisation « Appareils à proximité » ou localisation requise)")
            aps.take(15).forEach { log("  ${if (it.looksLikeCamera) ">> " else ""}${it.ssid} (${it.level} dBm${if (it.secured) ", protégé" else ", ouvert"})") }
            if (aps.none { it.looksLikeCamera }) log("  Aucun Wi-Fi « Nextbase… » visible : le Wi-Fi de la caméra n'est pas allumé.")

            val camNet = CameraNetwork(context)
            log("")
            log(if (settings.cameraSsid.isBlank()) "Mode : Wi-Fi déjà connecté (aucun SSID configuré)"
                else "Mode : connexion demandée à « ${settings.cameraSsid} »")
            val lease = try {
                camNet.acquire(settings.cameraSsid, wifiPassword)
            } catch (e: Exception) {
                log("ÉCHEC connexion Wi-Fi : ${e.message}")
                return@withContext null
            }
            lease.use {
                val net = lease.network
                if (net == null) {
                    log("Aucun réseau Wi-Fi utilisable. Connectez le téléphone au Wi-Fi de la caméra puis relancez.")
                    return@withContext null
                }
                if (settings.cameraSsid.isNotBlank()) describe(net, log)
                val http = camNet.httpFor(baseHttp, net).newBuilder()
                    .connectTimeout(3, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS)
                    .followRedirects(false).build()

                val configured = runCatching { Uri.parse(settings.cameraUrl).host }.getOrNull()
                val gateways = camNet.gateways(net)
                log("Passerelle(s) / DHCP du réseau : ${gateways.ifEmpty { listOf("inconnue") }.joinToString()}")
                val hosts = (gateways + listOfNotNull(configured) + DEFAULT_HOSTS).distinct()

                var detection: CameraDetection? = null
                for (host in hosts) {
                    val open = coroutineScope {
                        PORTS.map { p -> async { p to tcpOpen(net, host, p) } }.awaitAll().filter { it.second }.map { it.first }
                    }
                    log("")
                    log("[$host] ports ouverts : ${if (open.isEmpty()) "aucun" else open.joinToString()}")
                    if (open.isEmpty()) {
                        tcpError(net, host)?.let { log("  (erreur de connexion : $it)") }
                        continue
                    }
                    for (port in open.filter { it in HTTP_PORTS }) {
                        val base = if (port == 80) "http://$host" else "http://$host:$port"
                        probeHttp(http, base, log)?.let { if (detection == null) detection = it }
                    }
                    if (7878 in open) probeRaw(net, host, 7878, """{"msg_id":257,"token":0}""", "Ambarella 7878", log)
                    if (554 in open) probeRaw(net, host, 554, "OPTIONS rtsp://$host/ RTSP/1.0\r\nCSeq: 1\r\n\r\n", "RTSP", log)
                    if (21 in open) probeRaw(net, host, 21, null, "FTP", log)
                    if (23 in open) probeRaw(net, host, 23, null, "Telnet", log)
                    for (p in open.filter { it !in HTTP_PORTS && it !in setOf(7878, 554, 21, 23) }) {
                        probeRaw(net, host, p, null, "port $p", log)
                    }
                    if (gateways.contains(host) && detection != null) break
                }
                log("")
                log(detection?.let { "=> CONFIGURATION DÉTECTÉE : ${it.protocol} sur ${it.baseUrl}" +
                    (it.folders?.let { f -> " (dossiers $f)" } ?: "") + ", ${it.files} vidéo(s)" }
                    ?: "=> Aucune liste de vidéos reconnue automatiquement. Envoyez ce rapport pour adapter l'application.")
                detection
            }
        }

    private fun describe(n: Network, log: (String) -> Unit) {
        val caps = cm.getNetworkCapabilities(n)
        val lp = cm.getLinkProperties(n)
        log("Réseau Wi-Fi : interface=${lp?.interfaceName}, adresses=${lp?.linkAddresses?.joinToString()}, " +
            "routes=${lp?.routes?.joinToString { it.toString() }}, dns=${lp?.dnsServers?.joinToString { it.hostAddress ?: "" }}")
        log("  internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}, " +
            "validé=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}")
    }

    @Suppress("DEPRECATION")
    private fun currentSsid(): String = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java).connectionInfo?.ssid ?: "?"
    }.getOrDefault("?").let { if (it.contains("unknown")) "inconnu (autorisation de localisation requise pour le lire)" else it }

    private fun tcpOpen(net: Network, host: String, port: Int): Boolean = runCatching {
        net.socketFactory.createSocket().use { it.connect(InetSocketAddress(host, port), 1200); true }
    }.getOrDefault(false)

    /** Erreur détaillée d'une connexion au port 80 (ex. « Operation not permitted » quand un VPN bloque). */
    private fun tcpError(net: Network, host: String): String? = runCatching {
        net.socketFactory.createSocket().use { it.connect(InetSocketAddress(host, 80), 1200) }
        null
    }.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }

    private fun probeHttp(http: OkHttpClient, base: String, log: (String) -> Unit): CameraDetection? {
        var detection: CameraDetection? = null
        for (path in HTTP_PATHS) {
            val url = base + path
            val res = runCatching {
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    val body = r.body?.let { b -> b.source().let { s -> s.request(4096); s.buffer.clone().readUtf8() } }.orEmpty()
                    Triple(r.code, r.header("Content-Type") ?: "-", body) to r.header("Server")
                }
            }
            res.onFailure { log("  GET $path -> erreur ${it.javaClass.simpleName}: ${it.message}") }
            val (resp, server) = res.getOrNull() ?: continue
            val (code, type, body) = resp
            log("  GET $path -> $code, $type${server?.let { ", Server: $it" } ?: ""}, ${body.length} o : ${snippet(body)}")
            if (code !in 200..299 || detection != null) continue
            if (path.contains("cmd=3015") && Regex("(?i)<(file|name|fpath)>").containsMatchIn(body)) {
                val n = Regex("(?i)<name>").findAll(body).count()
                detection = CameraDetection(base, CameraProtocol.NOVATEK, null, n)
            } else if (!path.contains('?')) {
                val videos = Regex("""(?i)href\s*=\s*"[^"]+\.(mp4|mov)"""").findAll(body).count()
                val dirs = Regex("""(?i)href\s*=\s*"[^"?]*/"""").containsMatchIn(body)
                if (videos > 0 || (dirs && path.contains("DCIM", true))) {
                    detection = CameraDetection(base, CameraProtocol.HTML_INDEX, if (path == "/") "/" else path, videos)
                }
            }
        }
        return detection
    }

    private fun probeRaw(net: Network, host: String, port: Int, send: String?, label: String, log: (String) -> Unit) {
        val reply = runCatching {
            net.socketFactory.createSocket().use { s ->
                s.connect(InetSocketAddress(host, port), 2000)
                s.soTimeout = 2500
                send?.let { s.getOutputStream().write(it.toByteArray()); s.getOutputStream().flush() }
                val buf = ByteArray(2048)
                val n = runCatching { s.getInputStream().read(buf) }.getOrDefault(-1)
                if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1) else "(aucune réponse)"
            }
        }.getOrElse { "erreur ${it.message}" }
        log("  $label -> ${snippet(reply)}")
    }

    private fun snippet(s: String, max: Int = 400): String =
        s.replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex("[^\\x20-\\x7E\\u00A0-\\u024F]"), "·").trim().take(max)

    // ---------------------------------------------------------------------------------------------
    // Bluetooth Low Energy
    // ---------------------------------------------------------------------------------------------

    /**
     * Recense les appareils Bluetooth proches puis se connecte à la caméra choisie dans Réglages (ou, à défaut, à
     * un appareil nommé comme une Nextbase) : services GATT, valeurs lisibles et notifications reçues.
     */
    @SuppressLint("MissingPermission")
    suspend fun runBluetooth(settings: AppSettings, log: (String) -> Unit) = withContext(Dispatchers.IO) {
        log("=== Diagnostic Bluetooth ===")
        val bt = BluetoothCamera(context)
        if (!bt.isEnabled) { log("Bluetooth désactivé ou absent : activez-le puis relancez."); return@withContext }

        log("Scan des appareils pendant 10 s… (caméra allumée, à proximité)")
        var devices = emptyList<BtDevice>()
        withTimeoutOrNull(10_000) { bt.scan().collect { devices = it } }
        log("${devices.size} appareil(s) :")
        devices.forEach { d ->
            log("  ${d.name ?: "(sans nom)"} [${d.address}]${if (d.bonded) " appairé" else ""}${d.rssi?.let { " rssi=$it" } ?: ""}")
        }

        val target = settings.btAddress.ifBlank { null }
            ?: devices.firstOrNull { it.looksLikeCamera }?.address
        if (target == null) {
            log("Aucune caméra choisie (Réglages › Caméra Bluetooth) et aucun appareil nommé comme une Nextbase.")
            return@withContext
        }
        log("")
        log("--- Caméra ${settings.btName.ifBlank { target }} ---")
        if (devices.none { it.address == target && it.rssi != null }) {
            log("Note : la caméra n'émet pas d'annonce Bluetooth (non vue pendant le scan). C'est normal si elle est déjà " +
                "connectée (application officielle) ; sinon elle est éteinte ou en veille.")
        }
        val wake = bt.wake(target, log) ?: return@withContext
        wake.use {
            log("Nom de Wi-Fi annoncé en Bluetooth : ${wake.ssidHint ?: "aucun"}")
            log("Écoute des notifications pendant 10 s…")
            withTimeoutOrNull(10_000) {
                while (true) {
                    val (uuid, value) = wake.client.notifications.receive()
                    log("  Notif $uuid = ${hexOf(value)} \"${asciiOf(value)}\"")
                }
            }
        }
        log("Après cette connexion, vérifiez si un réseau Wi-Fi « Nextbase… » est apparu, puis relancez l'analyse Wi-Fi.")
    }

    companion object {
        private val DEFAULT_HOSTS = listOf("192.168.1.254", "192.168.0.1", "192.168.1.1", "192.168.42.1", "192.72.1.1", "10.0.0.1", "192.168.169.1")
        private val PORTS = listOf(80, 8080, 8081, 8192, 8888, 443, 554, 21, 23, 3333, 7878, 9000)
        private val HTTP_PORTS = setOf(80, 8080, 8081, 8192, 8888, 9000)
        private val HTTP_PATHS = listOf(
            "/", "/?custom=1&cmd=3015", "/?custom=1&cmd=3012", "/?custom=1&cmd=3016",
            "/DCIM/", "/DCIM/Movie/", "/DCIM/MOVIE/", "/DCIM/Protected/", "/Movie/", "/NORMAL/", "/CARDV/MOVIE/",
        )
    }
}
