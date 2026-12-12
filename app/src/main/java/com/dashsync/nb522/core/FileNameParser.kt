package com.dashsync.nb522.core

import java.time.LocalDateTime
import java.time.ZoneId

enum class Channel { FRONT, REAR, UNKNOWN }

data class ParsedName(val startMs: Long?, val channel: Channel)

/**
 * Analyse des noms de fichiers de dashcam.
 *
 * Formats reconnus (exemples) :
 *  - Nextbase série 2 : `200815_142301_037_FH.MP4` (AAMMJJ_HHMMSS_index_CanalQualité)
 *  - Anciens Nextbase : `FILE170101-120000F.MP4`
 *  - Novatek générique : `2020_0815_142301_001.MP4`, `20200815_142301_F.MP4`
 *
 * L'heure inscrite par la caméra est l'heure locale : elle est interprétée dans le fuseau du téléphone.
 */
object FileNameParser {

    private val compact = Regex("""(?<!\d)(\d{4}|\d{2})(\d{2})(\d{2})[_\-]?(\d{2})(\d{2})(\d{2})(?!\d)""")
    private val novatek = Regex("""(?<!\d)(\d{4})_(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})(?!\d)""")
    private val videoExt = setOf("mp4", "mov", "avi", "ts")

    fun isVideo(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in videoExt

    fun parse(fileName: String, zone: ZoneId = ZoneId.systemDefault()): ParsedName =
        ParsedName(parseStart(fileName, zone), parseChannel(fileName))

    fun parseStart(fileName: String, zone: ZoneId = ZoneId.systemDefault()): Long? {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        val m = novatek.find(base) ?: compact.find(base) ?: return null
        val g = m.groupValues
        var year = g[1].toInt()
        if (g[1].length == 2) year += 2000
        val month = g[2].toInt(); val day = g[3].toInt()
        val h = g[4].toInt(); val min = g[5].toInt(); val s = g[6].toInt()
        if (month !in 1..12 || day !in 1..31 || h > 23 || min > 59 || s > 59 || year < 2000 || year > 2100) return null
        return runCatching {
            LocalDateTime.of(year, month, day, h, min, s).atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
    }

    fun parseChannel(fileName: String): Channel {
        val stem = fileName.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').uppercase()
        // Nextbase série 2 : suffixe _F, _FH, _R, _RH...
        Regex("""_([FR])[A-Z]?$""").find(stem)?.let {
            return if (it.groupValues[1] == "F") Channel.FRONT else Channel.REAR
        }
        // Anciens formats : chiffre suivi de F/R en fin de nom.
        Regex("""\d([FR])$""").find(stem)?.let {
            return if (it.groupValues[1] == "F") Channel.FRONT else Channel.REAR
        }
        return Channel.UNKNOWN
    }

    /** Dossiers « protégés » (clips verrouillés par la caméra lors d'un choc ou d'un appui). */
    fun isProtectedPath(path: String): Boolean {
        val p = path.lowercase().replace('\\', '/')
        return listOf("protect", "/event", "/ro/", "/emr", "/lock").any { p.contains(it) }
    }
}
