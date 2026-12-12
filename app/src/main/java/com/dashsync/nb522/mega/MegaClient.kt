package com.dashsync.nb522.mega

import com.dashsync.nb522.mega.MegaCrypto.b64d
import com.dashsync.nb522.mega.MegaCrypto.b64e
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class MegaSession(val email: String, val sid: String, val masterKey: ByteArray, val userHandle: String) {
    fun toJson(): String = JSONObject()
        .put("email", email).put("sid", sid).put("mk", b64e(masterKey)).put("u", userHandle).toString()

    companion object {
        fun fromJson(s: String): MegaSession? = runCatching {
            val o = JSONObject(s)
            MegaSession(o.getString("email"), o.getString("sid"), b64d(o.getString("mk")), o.getString("u"))
        }.getOrNull()
    }
}

/** Nœud MEGA déchiffré. [key] : clé complète (32 octets pour un fichier, 16 pour un dossier). */
data class MegaNode(
    val handle: String,
    val parent: String?,
    val type: Int,
    val name: String?,
    val size: Long,
    val timestamp: Long,
    val key: ByteArray?,
) {
    val isFile get() = type == TYPE_FILE
    val isFolder get() = type == TYPE_FOLDER

    companion object {
        const val TYPE_FILE = 0
        const val TYPE_FOLDER = 1
        const val TYPE_ROOT = 2
    }
}

data class MegaQuota(val usedBytes: Long, val totalBytes: Long)

class MfaRequiredException : IOException("Code de double authentification requis")

/**
 * Client MEGA : connexion (protocole MEGA natif, MEGA ne proposant pas d'OAuth), listage, création de dossier,
 * envoi chiffré, suppression, quota et URL de téléchargement.
 */
class MegaClient(http: OkHttpClient, appKey: String) {

    private val api = MegaApi(http, appKey)
    private val transferHttp = http.newBuilder()
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()
    private val urlCache = ConcurrentHashMap<String, Triple<String, Long, Long>>()

    @Volatile
    var session: MegaSession? = null
        set(value) {
            field = value
            api.sid = value?.sid
            urlCache.clear()
        }

    private fun requireSession() = session ?: throw IOException("Non connecté à MEGA")

    // --- Connexion ------------------------------------------------------------------------------

    suspend fun login(email: String, password: String, mfaCode: String?): MegaSession {
        val mail = email.trim().lowercase()
        session = null
        val pre = api.callObject(JSONObject().put("a", "us0").put("user", mail))
        val pw = password.toByteArray(Charsets.UTF_8)
        val (passwordKey, userHash) = withContext(Dispatchers.Default) {
            if (pre.optInt("v", 1) == 2) {
                val dk = MegaCrypto.pbkdf2Sha512(pw, b64d(pre.getString("s")), 100_000, 32)
                dk.copyOfRange(0, 16) to b64e(dk.copyOfRange(16, 32))
            } else {
                val k = MegaCrypto.prepareKeyV1(pw)
                k to MegaCrypto.stringHashV1(mail, k)
            }
        }
        pw.fill(0)

        val req = JSONObject().put("a", "us").put("user", mail).put("uh", userHash)
        if (!mfaCode.isNullOrBlank()) req.put("mfa", mfaCode.trim())
        val res = try {
            api.callObject(req)
        } catch (e: MegaException) {
            when (e.code) {
                MegaException.EMFAREQUIRED -> throw MfaRequiredException()
                MegaException.ENOENT -> throw MegaException(e.code, "E-mail ou mot de passe incorrect")
                else -> throw e
            }
        }

        val master = MegaCrypto.ecbDecrypt(passwordKey, b64d(res.getString("k")))
        val sid = withContext(Dispatchers.Default) {
            when {
                res.has("csid") -> {
                    val privk = MegaCrypto.ecbDecrypt(master, MegaCrypto.padTo(b64d(res.getString("privk")), 16))
                    MegaCrypto.decryptSessionId(res.getString("csid"), privk)
                }
                res.has("tsid") -> {
                    val t = b64d(res.getString("tsid"))
                    val check = MegaCrypto.ecbEncrypt(master, t.copyOfRange(0, 16))
                    if (!check.contentEquals(t.copyOfRange(t.size - 16, t.size))) throw IOException("Mot de passe incorrect")
                    res.getString("tsid")
                }
                else -> throw IOException("Réponse de connexion MEGA inattendue")
            }
        }
        session = MegaSession(mail, sid, master, "")
        val me = api.callObject(JSONObject().put("a", "ug"))
        return MegaSession(mail, sid, master, me.getString("u")).also { session = it }
    }

    /** Vérifie qu'une session restaurée est toujours valide. */
    suspend fun validate(): Boolean = try {
        api.callObject(JSONObject().put("a", "ug"))
        true
    } catch (e: MegaException) {
        if (e.code == MegaException.ESID || e.code == MegaException.EACCESS) false else throw e
    }

    suspend fun logout() {
        runCatching { api.call(JSONObject().put("a", "sml")) }
        session = null
    }

    // --- Arborescence ----------------------------------------------------------------------------

    suspend fun listNodes(): List<MegaNode> {
        val s = requireSession()
        val arr = api.callObject(JSONObject().put("a", "f").put("c", 1)).getJSONArray("f")
        return withContext(Dispatchers.Default) {
            (0 until arr.length()).mapNotNull { runCatching { parseNode(arr.getJSONObject(it), s) }.getOrNull() }
        }
    }

    private fun parseNode(o: JSONObject, s: MegaSession): MegaNode {
        val t = o.getInt("t")
        val h = o.getString("h")
        val p = o.optString("p").ifEmpty { null }
        val ts = o.optLong("ts")
        val size = o.optLong("s")
        if (t != MegaNode.TYPE_FILE && t != MegaNode.TYPE_FOLDER) return MegaNode(h, p, t, null, 0, ts, null)

        val encKey = o.optString("k").split('/').firstNotNullOfOrNull { part ->
            val i = part.indexOf(':')
            if (i > 0 && part.substring(0, i) == s.userHandle) part.substring(i + 1) else null
        }?.let(::b64d)
        if (encKey == null || encKey.size % 16 != 0) return MegaNode(h, p, t, null, size, ts, null)

        val key = MegaCrypto.ecbDecrypt(s.masterKey, encKey)
        val attrKey = if (t == MegaNode.TYPE_FILE) MegaCrypto.foldFileKey(key) else key.copyOf(16)
        val name = o.optString("a").takeIf { it.isNotEmpty() }
            ?.let { MegaCrypto.decryptAttributes(b64d(it), attrKey) }
            ?.let { runCatching { JSONObject(it).optString("n") }.getOrNull() }
        return MegaNode(h, p, t, name, size, ts, key)
    }

    suspend fun createFolder(parent: String, name: String): String {
        val s = requireSession()
        val key = MegaCrypto.randomBytes(16)
        val attr = MegaCrypto.encryptAttributes(JSONObject().put("n", name).toString(), key)
        val node = JSONObject()
            .put("h", "xxxxxxxx").put("t", MegaNode.TYPE_FOLDER)
            .put("a", b64e(attr)).put("k", b64e(MegaCrypto.ecbEncrypt(s.masterKey, key)))
        val res = api.callObject(JSONObject().put("a", "p").put("t", parent).put("n", JSONArray().put(node)))
        return res.getJSONArray("f").getJSONObject(0).getString("h")
    }

    /** Renvoie le handle du dossier [name] à la racine du Cloud Drive, en le créant si besoin. */
    suspend fun ensureFolder(name: String, nodes: List<MegaNode>? = null): String {
        val all = nodes ?: listNodes()
        val root = all.firstOrNull { it.type == MegaNode.TYPE_ROOT } ?: throw IOException("Racine MEGA introuvable")
        all.firstOrNull { it.isFolder && it.parent == root.handle && it.name == name }?.let { return it.handle }
        return createFolder(root.handle, name)
    }

    suspend fun delete(handle: String) {
        api.call(JSONObject().put("a", "d").put("n", handle))
        urlCache.remove(handle)
    }

    suspend fun quota(): MegaQuota {
        val o = api.callObject(JSONObject().put("a", "uq").put("strg", 1).put("xfer", 0))
        return MegaQuota(o.optLong("cstrg"), o.optLong("mstrg"))
    }

    /** URL de téléchargement HTTPS (contenu chiffré) et taille, mises en cache quelques minutes. */
    suspend fun downloadUrl(handle: String): Pair<String, Long> {
        urlCache[handle]?.let { (url, size, at) ->
            if (System.currentTimeMillis() - at < 10 * 60_000) return url to size
        }
        val o = api.callObject(JSONObject().put("a", "g").put("g", 1).put("ssl", 2).put("n", handle))
        if (o.has("e")) throw MegaException(o.optInt("e"))
        val url = o.getString("g")
        val size = o.getLong("s")
        urlCache[handle] = Triple(url, size, System.currentTimeMillis())
        return url to size
    }

    // --- Envoi -----------------------------------------------------------------------------------

    /**
     * Chiffre (AES-128-CTR + MAC CBC) et envoie [file] dans le dossier [parent].
     * [onProgress] reçoit (octets envoyés, total).
     */
    suspend fun upload(
        file: File,
        name: String,
        parent: String,
        onProgress: suspend (Long, Long) -> Unit,
    ): MegaNode = withContext(Dispatchers.IO) {
        val s = requireSession()
        val size = file.length()
        if (size <= 0) throw IOException("Fichier vide : $name")
        val target = api.callObject(JSONObject().put("a", "u").put("ssl", 2).put("s", size)).getString("p")

        val key16 = MegaCrypto.randomBytes(16)
        val nonce = MegaCrypto.randomBytes(8)
        val ctr = MegaCrypto.ctrCipher(key16, nonce, 0, encrypt = true)
        var fileMac = ByteArray(16)
        var completion: String? = null

        file.inputStream().use { input ->
            for ((start, len) in MegaCrypto.chunks(size)) {
                ensureActive()
                val plain = ByteArray(len)
                readFully(input, plain)
                fileMac = MegaCrypto.ecbEncrypt(key16, MegaCrypto.xor(fileMac, MegaCrypto.chunkMac(key16, nonce, plain, len)))
                val enc = ByteArray(len)
                val n = ctr.update(plain, 0, len, enc, 0)
                if (n != len) throw IOException("Chiffrement CTR incomplet")
                val reply = postChunk("$target/$start", enc)
                if (reply.isNotEmpty()) {
                    reply.toIntOrNull()?.let { if (it < 0) throw MegaException(it) }
                    completion = reply
                }
                onProgress(start + len, size)
            }
        }
        val token = completion ?: throw IOException("MEGA n'a pas confirmé la fin de l'envoi")

        val metaMac = MegaCrypto.xor(fileMac.copyOfRange(0, 4), fileMac.copyOfRange(4, 8)) +
            MegaCrypto.xor(fileMac.copyOfRange(8, 12), fileMac.copyOfRange(12, 16))
        val tail = nonce + metaMac
        val fullKey = MegaCrypto.xor(key16, tail) + tail
        val attr = MegaCrypto.encryptAttributes(JSONObject().put("n", name).toString(), key16)
        val node = JSONObject()
            .put("h", token).put("t", MegaNode.TYPE_FILE)
            .put("a", b64e(attr)).put("k", b64e(MegaCrypto.ecbEncrypt(s.masterKey, fullKey)))
        val res = api.callObject(JSONObject().put("a", "p").put("t", parent).put("n", JSONArray().put(node)))
        val created = res.getJSONArray("f").getJSONObject(0)
        MegaNode(created.getString("h"), parent, MegaNode.TYPE_FILE, name, size, created.optLong("ts"), fullKey)
    }

    private suspend fun postChunk(url: String, data: ByteArray): String {
        var last: IOException? = null
        for (attempt in 0 until 5) {
            try {
                val req = Request.Builder().url(url).post(data.toRequestBody(OCTET)).build()
                transferHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} pendant l'envoi")
                    return resp.body?.string()?.trim().orEmpty()
                }
            } catch (e: IOException) {
                last = e
                delay(1000L shl attempt)
            }
        }
        throw last ?: IOException("Envoi impossible")
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw IOException("Fin de fichier inattendue")
            off += n
        }
    }

    companion object {
        private val OCTET = "application/octet-stream".toMediaType()
    }
}
