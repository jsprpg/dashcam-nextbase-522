package com.dashsync.nb522.gps

import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset

data class GpsPoint(val timeMs: Long, val lat: Double, val lon: Double, val speedKmh: Float, val course: Float)

/**
 * Extraction des trames NMEA `$GPRMC` / `$GNRMC` que les dashcams Nextbase écrivent dans leurs fichiers MP4.
 * Le fichier est parcouru en flux (sans le charger en mémoire) ; les doublons (piste stockée deux fois) sont fusionnés.
 */
object NmeaExtractor {

    private const val BUF = 1 shl 20
    private const val OVERLAP = 160

    fun extract(input: InputStream): List<GpsPoint> {
        val points = HashMap<Long, GpsPoint>()
        val buf = ByteArray(BUF + OVERLAP)
        var carried = 0
        while (true) {
            val n = input.read(buf, carried, BUF)
            if (n <= 0) break
            val total = carried + n
            var i = 0
            while (i < total - 6) {
                if (buf[i] == '$'.code.toByte() && buf[i + 1] == 'G'.code.toByte() &&
                    buf[i + 3] == 'R'.code.toByte() && buf[i + 4] == 'M'.code.toByte() && buf[i + 5] == 'C'.code.toByte()
                ) {
                    var j = i + 6
                    val limit = minOf(total, i + 120)
                    while (j < limit) {
                        val b = buf[j].toInt() and 0xff
                        if (b == '*'.code || b < 0x20 || b > 0x7e) break
                        j++
                    }
                    if (j < limit) { // terminaison trouvée dans le tampon : la trame est complète
                        parseRmc(String(buf, i + 1, j - i - 1, Charsets.US_ASCII))?.let { points[it.timeMs] = it }
                        i = j
                        continue
                    }
                }
                i++
            }
            carried = minOf(OVERLAP, total)
            System.arraycopy(buf, total - carried, buf, 0, carried)
        }
        return points.values.sortedBy { it.timeMs }
    }

    /** `GPRMC,hhmmss.sss,A,ddmm.mmmm,N,dddmm.mmmm,E,nœuds,cap,ddmmyy,...` */
    fun parseRmc(sentence: String): GpsPoint? = runCatching {
        val f = sentence.split(',')
        if (f.size < 10 || f[2] != "A") return null
        val t = f[1]
        val time = LocalTime.of(t.substring(0, 2).toInt(), t.substring(2, 4).toInt(), t.substring(4, 6).toInt())
            .plusNanos(((t.substringAfter('.', "0").padEnd(3, '0').take(3)).toLong()) * 1_000_000)
        val d = f[9]
        val date = LocalDate.of(2000 + d.substring(4, 6).toInt(), d.substring(2, 4).toInt(), d.substring(0, 2).toInt())
        val lat = coord(f[3], 2) * if (f[4] == "S") -1 else 1
        val lon = coord(f[5], 3) * if (f[6] == "W") -1 else 1
        if (lat == 0.0 && lon == 0.0) return null
        GpsPoint(
            timeMs = date.atTime(time).toInstant(ZoneOffset.UTC).toEpochMilli(),
            lat = lat,
            lon = lon,
            speedKmh = (f[7].toFloatOrNull() ?: 0f) * 1.852f,
            course = f[8].toFloatOrNull() ?: 0f,
        )
    }.getOrNull()

    private fun coord(v: String, degDigits: Int): Double {
        val deg = v.substring(0, degDigits).toDouble()
        val min = v.substring(degDigits).toDouble()
        return deg + min / 60.0
    }
}

/** Stockage des traces GPS extraites (conservées même après suppression de la vidéo locale). */
class GpsStore(private val dir: File) {
    init { dir.mkdirs() }

    private fun file(clipName: String) = File(dir, clipName.substringBeforeLast('.') + ".csv")

    fun save(clipName: String, points: List<GpsPoint>) {
        if (points.isEmpty()) return
        file(clipName).bufferedWriter().use { w ->
            points.forEach { w.append("${it.timeMs},${it.lat},${it.lon},${it.speedKmh},${it.course}\n") }
        }
    }

    fun load(clipName: String): List<GpsPoint> {
        val f = file(clipName)
        if (!f.exists()) return emptyList()
        return f.readLines().mapNotNull { line ->
            val p = line.split(',')
            if (p.size < 5) null
            else runCatching { GpsPoint(p[0].toLong(), p[1].toDouble(), p[2].toDouble(), p[3].toFloat(), p[4].toFloat()) }.getOrNull()
        }
    }
}
