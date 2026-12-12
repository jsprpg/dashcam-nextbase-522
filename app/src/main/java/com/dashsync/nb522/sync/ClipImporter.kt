package com.dashsync.nb522.sync

import com.dashsync.nb522.camera.ClipSource
import com.dashsync.nb522.camera.SourceFile
import com.dashsync.nb522.core.FileNameParser
import com.dashsync.nb522.data.db.ClipDao
import com.dashsync.nb522.data.db.ClipEntity
import com.dashsync.nb522.gps.GpsStore
import com.dashsync.nb522.gps.NmeaExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

data class ImportResult(val found: Int, val downloaded: Int, val skipped: Int)

/** Copie sur le téléphone les nouveaux clips d'une source (caméra ou carte SD) et en extrait la trace GPS. */
class ClipImporter(
    private val dao: ClipDao,
    private val gps: GpsStore,
    private val clipsDir: File,
) {
    suspend fun import(
        source: ClipSource,
        protectedOnly: Boolean,
        isCamera: Boolean,
        onProgress: suspend (name: String, index: Int, total: Int, done: Long, size: Long) -> Unit,
    ): ImportResult = withContext(Dispatchers.IO) {
        clipsDir.mkdirs()
        val files = source.list().filter { !protectedOnly || it.isProtected }
        if (isCamera) dao.clearOnCamera()

        val todo = mutableListOf<SourceFile>()
        for (f in files) {
            val existing = dao.get(f.name)
            val parsed = FileNameParser.parse(f.name)
            val merged = (existing ?: ClipEntity(
                name = f.name,
                startTimeMs = parsed.startMs ?: f.timeMs ?: System.currentTimeMillis(),
                channel = parsed.channel,
            )).copy(
                sourceUri = f.uri,
                onCamera = isCamera || existing?.onCamera == true,
                isProtected = f.isProtected || existing?.isProtected == true,
                sizeBytes = if (f.size > 0) f.size else existing?.sizeBytes ?: 0,
                updatedAt = System.currentTimeMillis(),
            )
            dao.upsert(merged)
            if (merged.localFile == null && merged.megaHandle == null) todo += f
        }
        todo.sortBy { FileNameParser.parseStart(it.name) ?: it.timeMs ?: 0 }

        var downloaded = 0
        todo.forEachIndexed { index, f ->
            ensureActive()
            val needed = f.size.coerceAtLeast(50L shl 20) + (200L shl 20)
            if (clipsDir.usableSpace < needed) {
                throw IOException("Espace insuffisant sur le téléphone pour importer ${f.name}")
            }
            val target = File(clipsDir, f.name)
            val part = File(clipsDir, f.name + ".part")
            val offset = if (part.exists()) part.length() else 0L
            val opened = source.open(f, offset)
            val append = opened.resumed
            var done = if (append) offset else 0L
            val total = if (opened.length > 0) opened.length else f.size
            opened.stream.use { input ->
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var lastReport = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done - lastReport > (2L shl 20)) {
                            lastReport = done
                            onProgress(f.name, index, todo.size, done, total)
                        }
                    }
                }
            }
            if (total > 0 && part.length() != total) throw IOException("Téléchargement incomplet de ${f.name}")
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) throw IOException("Écriture impossible : ${f.name}")

            val points = runCatching { target.inputStream().buffered(1 shl 20).use(NmeaExtractor::extract) }.getOrDefault(emptyList())
            gps.save(f.name, points)
            dao.get(f.name)?.let {
                dao.upsert(it.copy(localPath = target.absolutePath, sizeBytes = target.length(), hasGps = points.isNotEmpty(),
                    lastError = null, updatedAt = System.currentTimeMillis()))
            }
            downloaded++
            onProgress(f.name, index + 1, todo.size, total, total)
        }
        ImportResult(files.size, downloaded, files.size - todo.size)
    }
}
