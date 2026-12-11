package com.anectico.sdk

import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

internal object TimeFmt {
    private val timestamp =
        Regex(
            "([0-9]{4})-([0-9]{2})-([0-9]{2})[Tt]([0-9]{2}):([0-9]{2})" +
                "(?::([0-9]{2})(?:\\.([0-9]{0,9}))?)?([Zz]|[+-][0-9]{2}(?::[0-9]{2}(?::[0-9]{2})?)?)",
        )

    data class Timestamp(
        val atMs: Long,
        val subMillisecondNs: Int = 0,
    ) : Comparable<Timestamp> {
        override fun compareTo(other: Timestamp): Int =
            if (atMs == other.atMs) subMillisecondNs.compareTo(other.subMillisecondNs) else atMs.compareTo(other.atMs)
    }

    fun parse(value: String): Timestamp {
        val parts = requireNotNull(timestamp.matchEntire(value)) { "invalid timestamp" }.groupValues
        val nanos = parts[7].padEnd(9, '0').toInt()
        val year = parts[1].toInt()
        val calendar = calendar()
        calendar.set(Calendar.ERA, if (year == 0) GregorianCalendar.BC else GregorianCalendar.AD)
        calendar.set(
            if (year == 0) 1 else year,
            parts[2].toInt() - 1,
            parts[3].toInt(),
            parts[4].toInt(),
            parts[5].toInt(),
        )
        calendar.set(Calendar.SECOND, parts[6].ifEmpty { "0" }.toInt())
        calendar.set(Calendar.MILLISECOND, nanos / 1_000_000)
        return Timestamp(calendar.timeInMillis - offsetSeconds(parts[8]) * 1000L, nanos % 1_000_000)
    }

    private fun offsetSeconds(value: String): Int {
        if (value.equals("Z", ignoreCase = true)) return 0
        val parts = value.substring(1).split(':').map(String::toInt)
        val hours = parts[0]
        val minutes = parts.getOrElse(1) { 0 }
        val seconds = parts.getOrElse(2) { 0 }
        require(hours <= 18 && minutes <= 59 && seconds <= 59) { "invalid offset" }
        require(hours != 18 || minutes + seconds == 0) { "invalid offset" }
        return (hours * 3600 + minutes * 60 + seconds) * if (value[0] == '-') -1 else 1
    }

    private fun calendar(): GregorianCalendar =
        GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
            clear()
        }

    fun rfc3339(epochMs: Long): String = rfc3339(Timestamp(epochMs), 3)

    fun rfc3339(
        value: Timestamp,
        fractionalDigits: Int = instantDigits(value),
    ): String {
        require(fractionalDigits in 0..9) { "invalid fractional precision" }
        return buildString(40) {
            civilDate(Math.floorDiv(value.atMs, 86_400_000L))
            val second = Math.floorMod(value.atMs, 86_400_000L).toInt() / 1000
            append('T')
            padded(second / 3600, 2)
            append(':')
            padded(second / 60 % 60, 2)
            append(':')
            padded(second % 60, 2)
            if (fractionalDigits > 0) {
                append('.').append(nanos(value).toString().padStart(9, '0').take(fractionalDigits))
            }
            append('Z')
        }
    }

    private fun StringBuilder.civilDate(epochDay: Long) {
        val shifted = epochDay + 719_468
        val era = Math.floorDiv(shifted, 146_097L)
        val dayOfEra = (shifted - era * 146_097).toInt()
        val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val marchMonth = (5 * dayOfYear + 2) / 153
        val day = dayOfYear - (153 * marchMonth + 2) / 5 + 1
        val month = marchMonth + if (marchMonth < 10) 3 else -9
        val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
        if (year > 9999) append('+')
        padded(year, 4)
        append('-')
        padded(month, 2)
        append('-')
        padded(day, 2)
    }

    private fun StringBuilder.padded(
        value: Int,
        width: Int,
    ) {
        val magnitude = if (value < 0) -value else value
        var rest = magnitude
        var length = if (value < 0) 2 else 1
        while (rest >= 10) {
            rest /= 10
            length++
        }
        if (value < 0) append('-')
        repeat((width - length).coerceAtLeast(0)) { append('0') }
        append(magnitude)
    }

    fun plusMillis(
        value: String,
        durationMs: Long,
    ): Timestamp = parse(value).let { it.copy(atMs = it.atMs + durationMs) }

    private fun nanos(value: Timestamp): Int {
        val millisecond = Math.floorMod(value.atMs, 1000L).toInt()
        return millisecond * 1_000_000 + value.subMillisecondNs
    }

    private fun instantDigits(value: Timestamp): Int =
        when {
            nanos(value) == 0 -> 0
            nanos(value) % 1_000_000 == 0 -> 3
            nanos(value) % 1000 == 0 -> 6
            else -> 9
        }
}
