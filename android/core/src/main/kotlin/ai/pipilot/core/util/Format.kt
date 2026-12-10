package ai.pipilot.core.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Human formatting helpers. All accept null and render an em dash: missing data is never shown as 0. */
object Fmt {
    const val NA = "—"

    fun bytes(v: Number?): String {
        if (v == null) return NA
        var d = v.toDouble()
        val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
        var i = 0
        while (abs(d) >= 1024 && i < units.lastIndex) { d /= 1024; i++ }
        return if (i == 0) "${d.toLong()} B" else String.format(Locale.US, "%.1f %s", d, units[i])
    }

    fun rate(bytesPerSec: Double?): String {
        if (bytesPerSec == null) return NA
        val bits = bytesPerSec * 8
        return when {
            bits >= 1e9 -> String.format(Locale.US, "%.2f Gb/s", bits / 1e9)
            bits >= 1e6 -> String.format(Locale.US, "%.1f Mb/s", bits / 1e6)
            bits >= 1e3 -> String.format(Locale.US, "%.1f kb/s", bits / 1e3)
            else -> String.format(Locale.US, "%.0f b/s", bits)
        }
    }

    fun pct(v: Double?, digits: Int = 0): String = if (v == null) NA else String.format(Locale.US, "%.${digits}f%%", v)
    fun temp(v: Double?): String = if (v == null) NA else String.format(Locale.US, "%.1f°C", v)
    fun num(v: Double?, digits: Int = 2): String = if (v == null) NA else String.format(Locale.US, "%.${digits}f", v)

    fun duration(seconds: Double?): String {
        if (seconds == null) return NA
        val s = seconds.toLong()
        val d = s / 86_400; val h = (s % 86_400) / 3600; val m = (s % 3600) / 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${s % 60}s"
            else -> "${s}s"
        }
    }

    fun time(epochMs: Long?): String = if (epochMs == null) NA else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(epochMs))
    fun dateTime(epochMs: Long?): String = if (epochMs == null) NA else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))

    fun ago(epochMs: Long?, now: Long = System.currentTimeMillis()): String {
        if (epochMs == null) return NA
        val s = (now - epochMs) / 1000
        return when {
            s < 60 -> "${s}s ago"
            s < 3600 -> "${s / 60}m ago"
            s < 86_400 -> "${s / 3600}h ago"
            else -> "${s / 86_400}d ago"
        }
    }
}
