package com.dashsync.nb522.mega

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InputStream
import javax.crypto.Cipher

/**
 * Source de données Media3 qui lit un fichier MEGA (`mega://<handle>`) en streaming : requêtes HTTP par plage
 * et déchiffrement AES-CTR à la volée, ce qui permet la lecture et l'avance rapide sans tout télécharger.
 */
class MegaDataSource(
    private val http: OkHttpClient,
    private val resolve: suspend (handle: String) -> MegaStreamInfo,
) : BaseDataSource(true) {

    data class MegaStreamInfo(val url: String, val size: Long, val key: ByteArray)

    private var uri: Uri? = null
    private var stream: InputStream? = null
    private var cipher: Cipher? = null
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val handle = dataSpec.uri.host ?: throw IOException("URI MEGA invalide")
        val info = runBlocking { resolve(handle) }
        val start = dataSpec.position
        if (start > info.size) throw IOException("Position hors fichier")
        val length = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else info.size - start
        remaining = length
        if (length == 0L) {
            opened = true
            transferStarted(dataSpec)
            return 0
        }
        val req = Request.Builder().url("${info.url}/$start-${start + length - 1}").build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("HTTP ${resp.code} en lecture MEGA")
        }
        stream = resp.body!!.byteStream()
        cipher = MegaCrypto.ctrCipher(MegaCrypto.foldFileKey(info.key), MegaCrypto.fileNonce(info.key), start)
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val s = stream ?: return C.RESULT_END_OF_INPUT
        val n = s.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (n < 0) {
            if (remaining > 0) throw IOException("Flux MEGA interrompu")
            return C.RESULT_END_OF_INPUT
        }
        val out = cipher!!.update(buffer, offset, n)
        if (out != null && out.isNotEmpty()) System.arraycopy(out, 0, buffer, offset, out.size)
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            stream?.close()
        } finally {
            stream = null
            cipher = null
            uri = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/** Aiguille `mega://` vers [MegaDataSource] et tout le reste (fichiers locaux) vers [DefaultDataSource]. */
class RoutingDataSource(
    private val default: DataSource,
    private val mega: DataSource,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        default.addTransferListener(transferListener)
        mega.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val src = if (dataSpec.uri.scheme == "mega") mega else default
        active = src
        return src.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()

    override fun close() {
        try { active?.close() } finally { active = null }
    }

    class Factory(
        private val context: Context,
        private val http: OkHttpClient,
        private val resolve: suspend (String) -> MegaDataSource.MegaStreamInfo,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            RoutingDataSource(DefaultDataSource(context, false), MegaDataSource(http, resolve))
    }
}
