package com.familyvault.app

import com.familyvault.app.domain.ExpiryDates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class ExpiryDatesTest {
    @Test fun parsesIndianNumericFormats() {
        assertEquals(LocalDate.of(2030, 12, 31), ExpiryDates.parse("31/12/2030"))
        assertEquals(LocalDate.of(2030, 1, 5), ExpiryDates.parse("05-01-2030"))
        assertEquals(LocalDate.of(2030, 1, 5), ExpiryDates.parse("5.1.2030"))
    }

    @Test fun parsesIsoAndTextual() {
        assertEquals(LocalDate.of(2031, 3, 9), ExpiryDates.parse("2031-03-09"))
        assertEquals(LocalDate.of(2031, 3, 9), ExpiryDates.parse("09 MAR 2031"))
        assertEquals(LocalDate.of(2031, 3, 9), ExpiryDates.parse("9-Mar-2031"))
    }

    @Test fun rejectsGarbage() {
        assertNull(ExpiryDates.parse(""))
        assertNull(ExpiryDates.parse(null))
        assertNull(ExpiryDates.parse("31/02/2030"))
        assertNull(ExpiryDates.parse("UNPARSED-NO"))
    }

    @Test fun daysUntil() {
        val today = LocalDate.of(2026, 12, 1)
        assertEquals(30L, ExpiryDates.daysUntil("31/12/2026", today))
        assertEquals(-1L, ExpiryDates.daysUntil("30/11/2026", today))
    }
}
