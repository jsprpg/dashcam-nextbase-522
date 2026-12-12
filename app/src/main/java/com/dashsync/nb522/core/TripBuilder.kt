package com.dashsync.nb522.core

/** Données minimales d'un clip nécessaires pour reconstituer les trajets. */
interface TimedClip {
    val name: String
    val startTimeMs: Long
    val durationMs: Long?
    val channel: Channel
}

data class Trip<T : TimedClip>(
    val id: String,
    val channel: Channel,
    val clips: List<T>,
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = endMs - startMs
}

/**
 * Regroupe les clips en trajets : les clips d'une même caméra (avant / arrière) sont triés par heure de début
 * et alignés bout à bout ; un nouveau trajet commence dès que l'écart entre la fin d'un clip et le début du
 * suivant dépasse [maxGapMs].
 */
object TripBuilder {

    fun <T : TimedClip> clipEnd(clip: T, defaultClipMs: Long): Long =
        clip.startTimeMs + (clip.durationMs?.takeIf { it > 0 } ?: defaultClipMs)

    fun <T : TimedClip> build(clips: List<T>, defaultClipMs: Long, maxGapMs: Long): List<Trip<T>> {
        val trips = mutableListOf<Trip<T>>()
        clips.groupBy { if (it.channel == Channel.REAR) Channel.REAR else Channel.FRONT }
            .forEach { (channel, list) ->
                var current = mutableListOf<T>()
                var currentEnd = Long.MIN_VALUE
                fun flush() {
                    if (current.isEmpty()) return
                    val start = current.first().startTimeMs
                    trips += Trip("${channel.name}_$start", channel, current.toList(), start, currentEnd)
                    current = mutableListOf()
                }
                for (clip in list.sortedBy { it.startTimeMs }) {
                    val end = clipEnd(clip, defaultClipMs)
                    if (current.isNotEmpty() && clip.startTimeMs - currentEnd > maxGapMs) flush()
                    currentEnd = if (current.isEmpty()) end else maxOf(currentEnd, end)
                    current += clip
                }
                flush()
            }
        return trips.sortedByDescending { it.startMs }
    }

    /** Retrouve l'index du clip contenant l'instant absolu [timeMs], et la position dans ce clip. */
    fun <T : TimedClip> locate(trip: Trip<T>, timeMs: Long, defaultClipMs: Long): Pair<Int, Long> {
        val clips = trip.clips
        for (i in clips.indices) {
            val c = clips[i]
            val end = clipEnd(c, defaultClipMs)
            if (timeMs < c.startTimeMs) return i to 0L // dans un trou : on saute au clip suivant
            if (timeMs < end) return i to (timeMs - c.startTimeMs)
        }
        val last = clips.lastIndex
        return last to (clipEnd(clips[last], defaultClipMs) - clips[last].startTimeMs - 1000).coerceAtLeast(0)
    }
}
