package com.dashsync.nb522.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object Format {
    private val zone get() = ZoneId.systemDefault()
    private val fr = Locale.FRENCH
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", fr)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", fr)
    private val timeSecFmt = DateTimeFormatter.ofPattern("HH:mm:ss", fr)
    private val dateTimeFmt = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss", fr)

    fun day(ms: Long): String = dayFmt.format(Instant.ofEpochMilli(ms).atZone(zone)).replaceFirstChar { it.uppercase() }
    fun time(ms: Long): String = timeFmt.format(Instant.ofEpochMilli(ms).atZone(zone))
    fun timeSec(ms: Long): String = timeSecFmt.format(Instant.ofEpochMilli(ms).atZone(zone))
    fun dateTime(ms: Long): String = dateTimeFmt.format(Instant.ofEpochMilli(ms).atZone(zone))

    fun duration(ms: Long): String {
        val totalMin = ms / 60_000
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "${h} h ${"%02d".format(m)}" else "${m.coerceAtLeast(1)} min"
    }

    fun bytes(b: Long): String {
        val units = listOf("o", "Ko", "Mo", "Go", "To")
        var v = b.toDouble()
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return if (i == 0) "$b o" else String.format(fr, "%.1f %s", v, units[i])
    }
}
