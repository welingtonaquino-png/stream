package com.streamx.lite.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class XmltvTimeParserTest {

    private fun expectedUtcMillis(
        year: Int,
        month1Based: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        tzId: String
    ): Long {
        return Calendar.getInstance(TimeZone.getTimeZone(tzId)).apply {
            clear()
            set(year, month1Based - 1, day, hour, minute, second)
        }.timeInMillis
    }

    @Test
    fun `parses standard XMLTV timestamps with negative positive and zero offsets`() {
        assertEquals(
            expectedUtcMillis(2026, 4, 15, 20, 30, 0, "GMT-03:00"),
            XmltvEpgFallback.parseXmltvTime("20260415203000 -0300")
        )
        assertEquals(
            expectedUtcMillis(2026, 12, 31, 23, 59, 59, "GMT+00:00"),
            XmltvEpgFallback.parseXmltvTime("20261231235959 +0000")
        )
        assertEquals(
            expectedUtcMillis(2026, 7, 1, 8, 15, 30, "GMT+05:30"),
            XmltvEpgFallback.parseXmltvTime("20260701081530 +0530")
        )
    }

    @Test
    fun `handles leap year date and missing timezone`() {
        assertEquals(
            expectedUtcMillis(2024, 2, 29, 12, 0, 0, "UTC"),
            XmltvEpgFallback.parseXmltvTime("20240229120000")
        )
    }

    @Test
    fun `returns zero for malformed or out of range timestamps`() {
        assertEquals(0L, XmltvEpgFallback.parseXmltvTime(""))
        assertEquals(0L, XmltvEpgFallback.parseXmltvTime("20260415"))
        assertEquals(0L, XmltvEpgFallback.parseXmltvTime("20261301120000 -0300"))
        assertEquals(0L, XmltvEpgFallback.parseXmltvTime("not-a-timestamp"))
    }
}
