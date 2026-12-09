package com.familyvault.app.domain

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Parses the free-form date strings produced by OCR / manual entry. */
object ExpiryDates {

    private val numeric = Regex("^(\\d{1,2})[/.\\- ](\\d{1,2})[/.\\- ](\\d{4})$")
    private val iso = Regex("^(\\d{4})[/.\\-](\\d{1,2})[/.\\-](\\d{1,2})$")
    private val textual = listOf(
        DateTimeFormatter.ofPattern("d MMM uuuu", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d-MMM-uuuu", Locale.ENGLISH),
        DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.ENGLISH)
    )

    fun parse(raw: String?): LocalDate? {
        val s = raw?.trim()?.replace(Regex("\\s+"), " ") ?: return null
        if (s.isEmpty()) return null
        numeric.matchEntire(s)?.let { m ->
            val (d, mo, y) = m.destructured
            return safeDate(y.toInt(), mo.toInt(), d.toInt())
        }
        iso.matchEntire(s)?.let { m ->
            val (y, mo, d) = m.destructured
            return safeDate(y.toInt(), mo.toInt(), d.toInt())
        }
        val titled = s.lowercase(Locale.ENGLISH).split(" ", "-").joinToString(if (s.contains('-')) "-" else " ") {
            it.replaceFirstChar { c -> c.titlecase(Locale.ENGLISH) }
        }
        for (f in textual) {
            try {
                return LocalDate.parse(titled, f)
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun daysUntil(raw: String?, today: LocalDate = LocalDate.now()): Long? =
        parse(raw)?.let { ChronoUnit.DAYS.between(today, it) }

    private fun safeDate(y: Int, m: Int, d: Int): LocalDate? = try {
        if (y !in 1900..2200) null else LocalDate.of(y, m, d)
    } catch (_: Exception) {
        null
    }
}
