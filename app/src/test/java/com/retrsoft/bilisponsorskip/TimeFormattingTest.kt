package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Test

class TimeFormattingTest {
    @Test
    fun formatsSubsecondTimestampsWithThreeDecimalPlaces() {
        assertEquals("0:00.000", formatPreciseTimeMs(0))
        assertEquals("0:01.234", formatPreciseTimeMs(1_234))
        assertEquals("0:59.999", formatPreciseTimeMs(59_999))
        assertEquals("1:00.000", formatPreciseTimeMs(60_000))
        assertEquals("59:59.999", formatPreciseTimeMs(3_599_999))
        assertEquals("1:00:00.000", formatPreciseTimeMs(3_600_000))
        assertEquals("0:00.000", formatPreciseTimeMs(-50))
    }
}
