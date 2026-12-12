package com.dashsync.nb522.mega

import com.dashsync.nb522.core.FileNameParser
import com.dashsync.nb522.data.db.ClipDao
import com.dashsync.nb522.data.db.ClipEntity
import com.dashsync.nb522.data.secure.SecureStore
import com.dashsync.nb522.data.settings.QuotaPolicy
import com.dashsync.nb522.data.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

data class StorageStatus(
    /** Octets occupés par les vidéos dans le dossier de l'application sur MEGA. */
    val folderUsed: Long,
    /** Plafond défini par l'utilisateur pour ce dossier. */
    val cap: Long,
    val accountUsed: Long,
    val accountTotal: Long,
    val fileCount: Int,
)

class StorageFullException(message: String) : IOException(message)

/**
 * Orchestration MEGA de l'application : session persistée (chiffrée), dossier de destination, inventaire
 * des vidéos présentes sur MEGA, envoi avec respect du plafond défini ET du quota réel du compte.
 */
class MegaRepository(
    val client: MegaClient,
    private val secure: SecureStore,
    private val settings: SettingsRepository,
    private val dao: ClipDao,
) {
    private val _account = MutableStateFlow<String?>(null)
    /** E-mail du compte connecté, ou null. */
    val account: StateFlow<String?> = _account.asStateFlow()

    private val _storage = MutableStateFlow<StorageStatus?>(null)
    val storage: StateFlow<StorageStatus?> = _storage.asStateFlow()

    private val mutex = Mutex()

    init {
        secure.get(SecureStore.MEGA_SESSION)?.let(MegaSession::fromJson)?.let {
            client.session = it
            _account.value = it.email
        }
    }

    val isLoggedIn: Boolean get() = client.session != null

    suspend fun login(email: String, password: String, mfa: String?) {
        val s = client.login(email, password, mfa)
        secure.put(SecureStore.MEGA_SESSION, s.toJson())
        settings.megaFolderHandle = null
        _account.value = s.email
    }

    suspend fun logout() {
        client.logout()
        secure.put(SecureStore.MEGA_SESSION, null)
        settings.megaFolderHandle = null
        _account.value = null
        _storage.value = null
    }

    private suspend fun <T> withSession(block: suspend () -> T): T {
        if (client.session == null) throw IOException("Connectez-vous à MEGA dans Réglages")
        return try {
            block()
        } catch (e: MegaException) {
            if (e.code == MegaException.ESID) {
                secure.put(SecureStore.MEGA_SESSION, null)
                client.session = null
                _account.value = null
            }
            throw e
        }
    }

    private suspend fun folderHandle(nodes: List<MegaNode>): String {
        val name = settings.current.megaFolder.ifBlank { "Dashcam" }
        val cached = settings.megaFolderHandle
        if (cached != null && settings.megaFolderHandleName == name && nodes.any { it.handle == cached && it.isFolder }) return cached
        return client.ensureFolder(name, nodes).also {
            settings.megaFolderHandle = it
            settings.megaFolderHandleName = name
        }
    }

    private class Library(val folder: String, val files: List<MegaNode>)

    /** Liste les vidéos du dossier MEGA et réconcilie la base locale (ajouts / suppressions faits ailleurs). */
    private suspend fun syncLibrary(): Library {
        val nodes = client.listNodes()
        val folder = folderHandle(nodes)
        val files = nodes.filter { it.isFile && it.parent == folder && it.name != null && FileNameParser.isVideo(it.name) }
        val byHandle = files.associateBy { it.handle }

        // Clips supprimés de MEGA depuis un autre appareil.
        for (clip in dao.onMega()) {
            if (clip.megaHandle !in byHandle) {
                if (clip.localPath == null && !clip.onCamera) dao.delete(clip.name)
                else dao.upsert(clip.copy(megaHandle = null, megaKey = null, megaSize = null, updatedAt = now()))
            }
        }
        // Vidéos présentes sur MEGA mais inconnues localement (réinstallation, autre téléphone...).
        for (node in files) {
            val name = node.name!!
            val existing = dao.get(name)
            if (existing == null) {
                val parsed = FileNameParser.parse(name)
                dao.upsert(
                    ClipEntity(
                        name = name,
                        startTimeMs = parsed.startMs ?: (node.timestamp * 1000),
                        channel = parsed.channel,
                        sizeBytes = node.size,
                        megaHandle = node.handle,
                        megaKey = node.key?.let(MegaCrypto::b64e),
                        megaSize = node.size,
                    )
                )
            } else if (existing.megaHandle != node.handle) {
                dao.upsert(existing.copy(megaHandle = node.handle, megaKey = node.key?.let(MegaCrypto::b64e), megaSize = node.size, updatedAt = now()))
            }
        }
        return Library(folder, files)
    }

    suspend fun refresh(): StorageStatus = mutex.withLock {
        withSession {
            val lib = syncLibrary()
            computeStatus(lib.files)
        }
    }

    private suspend fun computeStatus(files: List<MegaNode>): StorageStatus {
        val q = client.quota()
        return StorageStatus(files.sumOf { it.size }, settings.current.megaMaxBytes, q.usedBytes, q.totalBytes, files.size)
            .also { _storage.value = it }
    }

    /**
     * Envoie tous les clips locaux en attente. Avant chaque envoi, libère de la place selon la politique choisie :
     * suppression des plus anciennes vidéos du dossier (hors clips protégés si demandé) ou arrêt.
     */
    suspend fun uploadPending(onProgress: suspend (clip: String, index: Int, total: Int, sent: Long, size: Long) -> Unit): Int =
        mutex.withLock {
            withSession {
                val lib = syncLibrary()
                val remote = lib.files.toMutableList()
                val pending = dao.pendingUploads().filter { it.localFile != null }
                var uploaded = 0
                pending.forEachIndexed { index, clip ->
                    val file = clip.localFile ?: return@forEachIndexed
                    // Déjà présent sur MEGA sous le même nom et la même taille : on relie simplement.
                    remote.firstOrNull { it.name == clip.name && it.size == file.length() }?.let { node ->
                        finishClip(clip, node, file)
                        return@forEachIndexed
                    }
                    makeRoom(file.length(), remote, clip.name)
                    val node = client.upload(file, clip.name, lib.folder) { sent, size ->
                        onProgress(clip.name, index, pending.size, sent, size)
                    }
                    remote += node
                    finishClip(clip, node, file)
                    uploaded++
                }
                computeStatus(remote)
                uploaded
            }
        }

    private suspend fun finishClip(clip: ClipEntity, node: MegaNode, file: File) {
        val deleteLocal = settings.current.deleteLocalAfterUpload
        if (deleteLocal) file.delete()
        dao.upsert(
            clip.copy(
                megaHandle = node.handle,
                megaKey = node.key?.let(MegaCrypto::b64e),
                megaSize = node.size,
                localPath = if (deleteLocal) null else clip.localPath,
                lastError = null,
                updatedAt = now(),
            )
        )
    }

    private suspend fun makeRoom(needed: Long, remote: MutableList<MegaNode>, uploading: String) {
        val s = settings.current
        val q = client.quota()
        val overCap = remote.sumOf { it.size } + needed - s.megaMaxBytes
        val overAccount = if (q.totalBytes > 0) q.usedBytes + needed - q.totalBytes else 0
        var toFree = maxOf(overCap, overAccount, 0)
        if (toFree <= 0) return
        if (needed > s.megaMaxBytes) throw StorageFullException("Le clip $uploading dépasse à lui seul le stockage maximum défini")
        if (s.quotaPolicy == QuotaPolicy.STOP) {
            throw StorageFullException(
                if (overCap >= overAccount) "Stockage maximum MEGA atteint (${s.megaMaxGb} Go) : envoi arrêté"
                else "Quota du compte MEGA plein : envoi arrêté"
            )
        }
        val protectedNames = if (s.keepProtected) dao.all().filter { it.isProtected }.map { it.name }.toSet() else emptySet()
        val candidates = remote
            .filter { it.name != uploading && it.name !in protectedNames }
            .sortedBy { FileNameParser.parseStart(it.name!!) ?: (it.timestamp * 1000) }
        for (node in candidates) {
            if (toFree <= 0) break
            client.delete(node.handle)
            remote.remove(node)
            toFree -= node.size
            dao.get(node.name!!)?.let { c ->
                if (c.localPath == null && !c.onCamera) dao.delete(c.name)
                else dao.upsert(c.copy(megaHandle = null, megaKey = null, megaSize = null, updatedAt = now()))
            }
        }
        if (toFree > 0) throw StorageFullException("Impossible de libérer assez de place sur MEGA (clips protégés conservés)")
    }

    /** Résolution pour la lecture en streaming d'un clip MEGA. */
    suspend fun streamInfo(handle: String): MegaDataSource.MegaStreamInfo {
        val clip = dao.byHandle(handle) ?: throw IOException("Clip MEGA inconnu")
        val key = clip.megaKey?.let(MegaCrypto::b64d) ?: throw IOException("Clé MEGA manquante")
        val (url, size) = withSession { client.downloadUrl(handle) }
        return MegaDataSource.MegaStreamInfo(url, size, key)
    }

    private fun now() = System.currentTimeMillis()
}
