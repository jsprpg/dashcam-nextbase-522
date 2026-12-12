package com.dashsync.nb522.mega

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class MegaException(val code: Int, message: String = describe(code)) : IOException(message) {
    companion object {
        const val EAGAIN = -3
        const val ENOENT = -9
        const val EACCESS = -11
        const val ESID = -15
        const val EOVERQUOTA = -17
        const val EMFAREQUIRED = -26

        fun describe(code: Int): String = when (code) {
            -1 -> "Erreur interne MEGA"
            -2 -> "Requête MEGA invalide"
            -3 -> "MEGA est temporairement surchargé, nouvel essai plus tard"
            -4 -> "Trop de requêtes MEGA (limite de débit)"
            -6 -> "Trop de connexions MEGA"
            -9 -> "Identifiants incorrects ou élément introuvable"
            -11 -> "Accès refusé par MEGA"
            -13 -> "Envoi incomplet"
            -15 -> "Session MEGA expirée : reconnectez-vous"
            -16 -> "Compte MEGA bloqué"
            -17 -> "Quota MEGA dépassé"
            -18 -> "Ressource MEGA temporairement indisponible"
            -26 -> "Code de double authentification requis"
            else -> "Erreur MEGA ($code)"
        }
    }
}

/** Client bas niveau de l'API JSON de MEGA (https://g.api.mega.co.nz/cs). */
class MegaApi(private val http: OkHttpClient, private val appKey: String) {

    @Volatile var sid: String? = null
    private val seq = AtomicLong(MegaCrypto.random.nextInt(Int.MAX_VALUE).toLong())

    suspend fun call(request: JSONObject): Any = withContext(Dispatchers.IO) {
        var backoff = 500L
        var lastError: Exception? = null
        for (attempt in 0 until 7) {
            val url = buildString {
                append(API_URL).append("?id=").append(seq.incrementAndGet())
                sid?.let { append("&sid=").append(it) }
                if (appKey.isNotBlank()) append("&ak=").append(appKey)
            }
            val body = JSONArray().put(request).toString().toRequestBody(JSON)
            try {
                http.newCall(Request.Builder().url(url).post(body).build()).execute().use { resp ->
                    if (resp.code == 500 || resp.code == 502 || resp.code == 503) {
                        throw MegaException(MegaException.EAGAIN)
                    }
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} depuis l'API MEGA")
                    val text = resp.body?.string()?.trim().orEmpty()
                    val parsed = JSONTokener(text).nextValue()
                    val result = if (parsed is JSONArray) parsed.get(0) else parsed
                    if (result is Number && result.toInt() < 0) throw MegaException(result.toInt())
                    return@withContext result
                }
            } catch (e: MegaException) {
                if (e.code != MegaException.EAGAIN && e.code != -4 && e.code != -6 && e.code != -18) throw e
                lastError = e
            } catch (e: IOException) {
                lastError = e
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(16_000)
        }
        throw lastError ?: MegaException(MegaException.EAGAIN)
    }

    suspend fun callObject(request: JSONObject): JSONObject =
        call(request) as? JSONObject ?: throw IOException("Réponse MEGA inattendue")

    companion object {
        private const val API_URL = "https://g.api.mega.co.nz/cs"
        private val JSON = "application/json".toMediaType()
    }
}
