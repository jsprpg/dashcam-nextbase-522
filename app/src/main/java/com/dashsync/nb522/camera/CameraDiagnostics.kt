package com.dashsync.nb522.camera

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.util.UUID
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
            @Suppress("DEPRECATION")
            val wifis = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            if (wifis.isEmpty()) log("Aucun réseau Wi-Fi actif sur le téléphone.")
            wifis.forEach { describe(it, log) }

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
                    if (open.isEmpty()) continue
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
     * Recense les appareils Bluetooth proches et, pour ceux qui ressemblent à une Nextbase, liste les services GATT
     * et lit les caractéristiques lisibles. C'est par ce canal que l'application officielle appaire la caméra.
     */
    @SuppressLint("MissingPermission")
    suspend fun runBluetooth(log: (String) -> Unit) = withContext(Dispatchers.IO) {
        log("=== Diagnostic Bluetooth ===")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { log("Pas de Bluetooth sur ce téléphone."); return@withContext }
        if (!adapter.isEnabled) { log("Bluetooth désactivé : activez-le puis relancez."); return@withContext }

        val bonded = runCatching { adapter.bondedDevices.toList() }.getOrDefault(emptyList())
        log("Appareils appairés : " + bonded.joinToString { "${it.name} [${it.address}] type=${it.type}" }.ifEmpty { "aucun" })

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) { log("Scanner BLE indisponible."); return@withContext }
        val found = LinkedHashMap<String, ScanResult>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { synchronized(found) { found[result.device.address] = result } }
            override fun onScanFailed(errorCode: Int) { log("Échec du scan BLE (code $errorCode)") }
        }
        log("Scan BLE pendant 12 s… (caméra allumée, à proximité)")
        scanner.startScan(cb)
        delay(12_000)
        runCatching { scanner.stopScan(cb) }

        val results = synchronized(found) { found.values.toList() }.sortedByDescending { it.rssi }
        log("${results.size} appareil(s) BLE détecté(s) :")
        results.forEach { r ->
            val rec = r.scanRecord
            val manuf = rec?.manufacturerSpecificData?.let { sd ->
                (0 until sd.size()).joinToString { i -> "0x%04X=%s".format(sd.keyAt(i), hex(sd.valueAt(i))) }
            }.orEmpty()
            log("  ${rec?.deviceName ?: r.device.name ?: "(sans nom)"} [${r.device.address}] rssi=${r.rssi}" +
                (rec?.serviceUuids?.takeIf { it.isNotEmpty() }?.let { " services=${it.joinToString()}" } ?: "") +
                (if (manuf.isNotEmpty()) " fabricant=$manuf" else ""))
        }

        val targets = (results.map { it.device } + bonded)
            .distinctBy { it.address }
            .filter { d ->
                val name = (results.firstOrNull { it.device.address == d.address }?.scanRecord?.deviceName ?: d.name).orEmpty()
                NAME_HINTS.any { name.contains(it, ignoreCase = true) }
            }
            .take(2)
        if (targets.isEmpty()) {
            log("Aucun appareil nommé comme une Nextbase. Vérifiez que le Bluetooth de la caméra est actif " +
                "(et qu'elle n'est pas déjà connectée à l'application officielle).")
            return@withContext
        }
        targets.forEach { exploreGatt(it, log) }
    }

    private sealed interface GattEvent {
        data class State(val status: Int, val state: Int) : GattEvent
        data class Services(val status: Int) : GattEvent
        data class Read(val uuid: UUID, val value: ByteArray?, val status: Int) : GattEvent
    }

    @SuppressLint("MissingPermission")
    private suspend fun exploreGatt(device: BluetoothDevice, log: (String) -> Unit) {
        log("")
        log("--- GATT ${device.name} [${device.address}] ---")
        val events = Channel<GattEvent>(Channel.UNLIMITED)
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                events.trySend(GattEvent.State(status, newState))
            }
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                events.trySend(GattEvent.Services(status))
            }
            @Deprecated("API < 33")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                events.trySend(GattEvent.Read(c.uuid, c.value, status))
            }
            override fun onCharacteristicRead(gatt: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                events.trySend(GattEvent.Read(c.uuid, value, status))
            }
        }
        val gatt = device.connectGatt(context, false, cb, BluetoothDevice.TRANSPORT_LE)
        try {
            val connected = withTimeoutOrNull(20_000) {
                while (true) {
                    val e = events.receive()
                    if (e is GattEvent.State) {
                        if (e.state == BluetoothProfile.STATE_CONNECTED) return@withTimeoutOrNull true
                        if (e.state == BluetoothProfile.STATE_DISCONNECTED) return@withTimeoutOrNull false
                    }
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: false
            if (!connected) { log("Connexion GATT impossible."); return }
            gatt.discoverServices()
            val ok = withTimeoutOrNull(15_000) {
                while (true) { val e = events.receive(); if (e is GattEvent.Services) return@withTimeoutOrNull e.status == BluetoothGatt.GATT_SUCCESS }
                @Suppress("UNREACHABLE_CODE") false
            } ?: false
            if (!ok) { log("Découverte des services échouée."); return }
            for (service in gatt.services) {
                log("Service ${service.uuid}")
                for (c in service.characteristics) {
                    val props = props(c.properties)
                    var line = "  Caract. ${c.uuid} [$props]"
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                        @Suppress("DEPRECATION")
                        val started = gatt.readCharacteristic(c)
                        val read = if (!started) null else withTimeoutOrNull(4_000) {
                            while (true) { val e = events.receive(); if (e is GattEvent.Read && e.uuid == c.uuid) return@withTimeoutOrNull e }
                            @Suppress("UNREACHABLE_CODE") null
                        }
                        line += when {
                            read == null -> " lecture: sans réponse"
                            read.status != BluetoothGatt.GATT_SUCCESS -> " lecture: statut ${read.status}"
                            else -> " = ${hex(read.value)} \"${ascii(read.value)}\""
                        }
                    }
                    log(line)
                }
            }
        } finally {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    private fun props(p: Int) = buildList {
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("read")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("write")
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("writeNoResp")
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
    }.joinToString("|")

    private fun hex(b: ByteArray?) = b?.take(64)?.joinToString("") { "%02x".format(it) } ?: "-"
    private fun ascii(b: ByteArray?) = b?.take(64)?.map { if (it in 0x20..0x7e) it.toInt().toChar() else '·' }?.joinToString("") ?: ""

    companion object {
        private val DEFAULT_HOSTS = listOf("192.168.1.254", "192.168.0.1", "192.168.1.1", "192.168.42.1", "192.72.1.1", "10.0.0.1", "192.168.169.1")
        private val PORTS = listOf(80, 8080, 8081, 8192, 8888, 443, 554, 21, 23, 3333, 7878, 9000)
        private val HTTP_PORTS = setOf(80, 8080, 8081, 8192, 8888, 9000)
        private val HTTP_PATHS = listOf(
            "/", "/?custom=1&cmd=3015", "/?custom=1&cmd=3012", "/?custom=1&cmd=3016",
            "/DCIM/", "/DCIM/Movie/", "/DCIM/MOVIE/", "/DCIM/Protected/", "/Movie/", "/NORMAL/", "/CARDV/MOVIE/",
        )
        private val NAME_HINTS = listOf("nextbase", "nbdvr", "522", "NB-", "NB_")
    }
}
