package com.dashsync.nb522.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Xml
import androidx.documentfile.provider.DocumentFile
import com.dashsync.nb522.core.FileNameParser
import com.dashsync.nb522.data.settings.AppSettings
import com.dashsync.nb522.data.settings.CameraProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Fichier vidéo disponible sur une source (caméra Wi-Fi ou carte SD). */
data class SourceFile(
    val name: String,
    val uri: String,
    val size: Long,
    val timeMs: Long?,
    val isProtected: Boolean,
)

/** Flux ouvert sur un fichier source ; [length] vaut -1 si inconnu. [resumed] : la lecture reprend à l'offset demandé. */
class OpenedFile(val stream: InputStream, val length: Long, val resumed: Boolean)

interface ClipSource {
    suspend fun list(): List<SourceFile>
    suspend fun open(file: SourceFile, fromOffset: Long): OpenedFile
}

// --------------------------------------------------------------------------------------------------
// Caméra Wi-Fi
// --------------------------------------------------------------------------------------------------

/**
 * Accès HTTP à la caméra. Le protocole exact de la Nextbase 522GW n'est pas documenté publiquement ;
 * deux modes configurables sont proposés :
 *  - [CameraProtocol.NOVATEK] : API « ?custom=1&cmd=3015 » (liste XML) des puces Novatek, très répandue ;
 *  - [CameraProtocol.HTML_INDEX] : exploration d'un listing de répertoires HTTP (dossiers configurables).
 */
class WifiCameraSource(
    private val baseUrl: String,
    private val protocol: CameraProtocol,
    private val folders: List<String>,
    private val http: OkHttpClient,
) : ClipSource {

    override suspend fun list(): List<SourceFile> = withContext(Dispatchers.IO) {
        when (protocol) {
            CameraProtocol.NOVATEK -> listNovatek()
            CameraProtocol.HTML_INDEX -> listHtml()
        }.filter { FileNameParser.isVideo(it.name) }.distinctBy { it.name }
    }

    private fun get(url: String): String =
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("La caméra a répondu HTTP ${r.code} ($url)")
            r.body?.string().orEmpty()
        }

    private fun listNovatek(): List<SourceFile> {
        val xml = get("$baseUrl/?custom=1&cmd=3015")
        val head = xml.trimStart().take(200).lowercase()
        if (head.startsWith("<!doctype html") || head.startsWith("<html") || "<head" in head) {
            throw IOException("$baseUrl a renvoyé une page web au lieu de la liste des vidéos : ce n'est pas la caméra " +
                "(probablement votre box Internet).")
        }
        return try {
            parseNovatek(xml)
        } catch (e: org.xmlpull.v1.XmlPullParserException) {
            throw IOException("Réponse de $baseUrl illisible : ce n'est pas une liste de vidéos de caméra.", e)
        }
    }

    private fun parseNovatek(xml: String): List<SourceFile> {
        val parser = Xml.newPullParser().apply { setInput(xml.reader()) }
        val out = mutableListOf<SourceFile>()
        var fields = mutableMapOf<String, String>()
        var tag: String? = null
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = parser.name.uppercase()
                    if (tag == "FILE") fields = mutableMapOf()
                }
                XmlPullParser.TEXT -> tag?.let { fields[it] = (fields[it].orEmpty() + parser.text).trim() }
                XmlPullParser.END_TAG -> {
                    if (parser.name.equals("FILE", true)) {
                        val name = fields["NAME"]
                        val fpath = fields["FPATH"]
                        if (name != null && fpath != null) {
                            val path = "/" + fpath.substringAfter(":\\", fpath).replace('\\', '/').trimStart('/')
                            out += SourceFile(
                                name = name,
                                uri = baseUrl + path,
                                size = fields["SIZE"]?.toLongOrNull() ?: 0,
                                timeMs = fields["TIME"]?.let(::parseCamTime),
                                isProtected = FileNameParser.isProtectedPath(path) || (fields["ATTR"]?.toIntOrNull() ?: 0) and 1 == 1,
                            )
                        }
                    }
                    tag = null
                }
            }
            parser.next()
        }
        return out
    }

    private fun parseCamTime(s: String): Long? = runCatching {
        LocalDateTime.parse(s.trim(), DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"))
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()

    private fun listHtml(): List<SourceFile> {
        val out = mutableListOf<SourceFile>()
        val seen = HashSet<String>()
        fun crawl(path: String, depth: Int) {
            val dirPath = if (path.endsWith("/")) path else "$path/"
            if (!seen.add(dirPath) || depth > 4) return
            val html = runCatching { get(baseUrl + dirPath) }.getOrElse { if (depth == 0) throw it else return }
            for (m in Regex("""href\s*=\s*"([^"?#]+)"""", RegexOption.IGNORE_CASE).findAll(html)) {
                val href = Uri.decode(m.groupValues[1])
                if (href.startsWith("..") || href.startsWith("http") || href == "/" || href == "./") continue
                val full = if (href.startsWith("/")) href else dirPath + href
                if (!full.startsWith(dirPath)) continue
                when {
                    full.endsWith("/") -> crawl(full, depth + 1)
                    FileNameParser.isVideo(full) -> out += SourceFile(
                        name = full.substringAfterLast('/'),
                        uri = baseUrl + full,
                        size = 0,
                        timeMs = null,
                        isProtected = FileNameParser.isProtectedPath(full),
                    )
                }
            }
        }
        (folders.ifEmpty { listOf("/") }).forEach { crawl(if (it.startsWith("/")) it else "/$it", 0) }
        return out
    }

    override suspend fun open(file: SourceFile, fromOffset: Long): OpenedFile = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(file.uri)
        if (fromOffset > 0) builder.header("Range", "bytes=$fromOffset-")
        val resp = http.newCall(builder.build()).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("Téléchargement refusé par la caméra (HTTP ${resp.code})")
        }
        val resumed = fromOffset > 0 && resp.code == 206
        val len = resp.body!!.contentLength()
        val total = if (len < 0) -1 else if (resumed) fromOffset + len else len
        OpenedFile(resp.body!!.byteStream(), total, resumed)
    }

    companion object {
        fun from(settings: AppSettings, http: OkHttpClient) =
            WifiCameraSource(settings.cameraUrl.trimEnd('/'), settings.cameraProtocol, settings.cameraFolderList, http)
    }
}

/**
 * Rattache l'application au réseau Wi-Fi de la caméra (qui n'a pas d'accès Internet), sans couper les données
 * mobiles : seules les requêtes vers la caméra passent par ce réseau.
 */
class CameraNetwork(private val context: Context) {

    class Lease(val network: Network?, private val release: () -> Unit) : AutoCloseable {
        override fun close() = release()
    }

    suspend fun acquire(ssid: String, password: String?): Lease {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (ssid.isBlank()) {
            // Pas de SSID configuré : on utilise le Wi-Fi auquel le téléphone est déjà connecté.
            @Suppress("DEPRECATION")
            val wifi = cm.allNetworks.firstOrNull { n ->
                val c = cm.getNetworkCapabilities(n)
                c?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            return Lease(wifi) {}
        }
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
            if (!password.isNullOrEmpty()) setWpa2Passphrase(password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        var callback: ConnectivityManager.NetworkCallback? = null
        val network = try {
            withTimeout(90_000) {
                suspendCancellableCoroutine<Network?> { cont ->
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            if (cont.isActive) cont.resume(network)
                        }
                        override fun onUnavailable() {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    callback = cb
                    cm.requestNetwork(request, cb)
                }
            }
        } catch (e: Exception) {
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            throw IOException("Connexion au Wi-Fi « $ssid » impossible (délai dépassé)")
        }
        if (network == null) {
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
            throw IOException("Connexion au Wi-Fi « $ssid » refusée ou indisponible")
        }
        return Lease(network) { callback?.let { runCatching { cm.unregisterNetworkCallback(it) } } }
    }

    /** Client HTTP dont les sockets passent par le réseau de la caméra. */
    fun httpFor(base: OkHttpClient, network: Network?): OkHttpClient {
        val b = base.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        if (network != null) {
            b.socketFactory(network.socketFactory)
            b.dns(object : Dns { override fun lookup(hostname: String) = network.getAllByName(hostname).toList() })
        }
        return b.build()
    }

    /** Adresses probables de la caméra : passerelle et serveur DHCP du réseau Wi-Fi (c'est la caméra qui les fournit). */
    fun gateways(network: Network?): List<String> {
        if (network == null) return emptyList()
        val lp = context.getSystemService(ConnectivityManager::class.java).getLinkProperties(network) ?: return emptyList()
        val out = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 30) lp.dhcpServerAddress?.hostAddress?.let(out::add)
        lp.routes.filter { it.hasGateway() && it.gateway is Inet4Address }.mapNotNull { it.gateway?.hostAddress }.forEach(out::add)
        return out.filter { it != "0.0.0.0" }.distinct()
    }

    /**
     * Source Wi-Fi prête à l'emploi : essaie l'adresse configurée puis, si la caméra n'y répond pas, la passerelle
     * du réseau Wi-Fi (adresse réelle de la caméra). L'adresse qui fonctionne est mémorisée dans les réglages.
     */
    suspend fun resolveSource(
        settings: AppSettings,
        http: OkHttpClient,
        network: Network?,
        remember: (String) -> Unit,
    ): WifiCameraSource {
        val configured = WifiCameraSource.from(settings, http)
        val firstError = try {
            configured.list()
            return configured
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e
        }
        val configuredHost = runCatching { Uri.parse(settings.cameraUrl).host }.getOrNull()
        for (gw in gateways(network).filter { it != configuredHost }) {
            val url = "http://$gw"
            val candidate = WifiCameraSource.from(settings.copy(cameraUrl = url), http)
            if (runCatching { candidate.list() }.isSuccess) {
                remember(url)
                return candidate
            }
        }
        val state = WifiScanner(context).networkReport()
        val hint = when {
            state.vpnActive -> WifiScanner.VPN_WARNING
            state.wifiHasInternet && settings.cameraSsid.isBlank() -> WifiScanner.HOME_WIFI_WARNING
            else -> "Vérifiez que le téléphone est connecté au Wi-Fi de la caméra, puis lancez Réglages › Diagnostic."
        }
        throw IOException("Caméra injoignable (${firstError.message}). $hint", firstError)
    }
}

// --------------------------------------------------------------------------------------------------
// Carte SD (lecteur USB-OTG ou carte insérée) via le sélecteur de dossier Android
// --------------------------------------------------------------------------------------------------

class SdCardSource(private val context: Context, private val tree: Uri) : ClipSource {

    override suspend fun list(): List<SourceFile> = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, tree) ?: throw IOException("Dossier inaccessible")
        val out = mutableListOf<SourceFile>()
        fun walk(dir: DocumentFile, path: String, depth: Int) {
            if (depth > 5) return
            for (f in dir.listFiles()) {
                val name = f.name ?: continue
                if (f.isDirectory) walk(f, "$path/$name", depth + 1)
                else if (FileNameParser.isVideo(name)) out += SourceFile(
                    name = name,
                    uri = f.uri.toString(),
                    size = f.length(),
                    timeMs = f.lastModified().takeIf { it > 0 },
                    isProtected = FileNameParser.isProtectedPath("$path/$name"),
                )
            }
        }
        walk(root, "", 0)
        out.distinctBy { it.name }
    }

    override suspend fun open(file: SourceFile, fromOffset: Long): OpenedFile = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(Uri.parse(file.uri)) ?: throw IOException("Lecture impossible")
        var skipped = 0L
        while (skipped < fromOffset) {
            val n = input.skip(fromOffset - skipped)
            if (n <= 0) break
            skipped += n
        }
        OpenedFile(input, file.size, resumed = skipped == fromOffset && fromOffset > 0)
    }
}
