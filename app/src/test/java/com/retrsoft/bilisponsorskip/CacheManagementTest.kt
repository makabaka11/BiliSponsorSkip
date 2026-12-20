package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheManagementTest {
    private fun host(
        name: String,
        entries: Int,
        size: Long,
        hits: Long = 0,
        read: Long = 0,
        enabled: Boolean = true,
    ) = HostCacheSnapshot(
        hostPackage = name,
        enabled = enabled,
        entryCount = entries,
        sizeBytes = size,
        maxEntries = 1000,
        maxSizeBytes = 500L * 1024L,
        dailyHits = hits,
        dailyBytesRead = read,
    )

    @Test
    fun aggregatesMultipleHostCachesAndFormatsUsageSummary() {
        val aggregate = CacheAggregateStats.from(
            listOf(
                host("tv.danmaku.bili", 12, 20_480L, hits = 3, read = 4_096L),
                host("com.bilibili.app.in", 8, 10_240L, hits = 2, read = 2_048L),
            ),
        )
        assertEquals(2, aggregate.hostCount)
        assertEquals(20L, aggregate.entryCount)
        assertEquals(30_720L, aggregate.sizeBytes)
        assertEquals(2000L, aggregate.maxEntries)
        assertEquals(2L * 500L * 1024L, aggregate.maxSizeBytes)
        assertEquals(5L, aggregate.dailyHits)
        assertEquals(6_144L, aggregate.dailyBytesRead)

        val summary = aggregate.summary()
        assertTrue(summary.contains("2 个客户端合计"))
        assertTrue(summary.contains("20 项"))
        assertTrue(summary.contains("30 KB"))
        assertTrue(summary.contains("今日缓存命中 5 次"))
        assertTrue(summary.contains("6 KB"))
    }

    @Test
    fun emptyAggregateExplainsThatNoHostResponded() {
        val aggregate = CacheAggregateStats.from(emptyList())
        assertEquals(0, aggregate.hostCount)
        assertEquals(0L, aggregate.entryCount)
        assertTrue(aggregate.summary().contains("暂无运行中的客户端"))
    }

    @Test
    fun byteFormattingAndEpochProgressionAreStable() {
        assertEquals("0 B", formatCacheBytes(0))
        assertEquals("1023 B", formatCacheBytes(1023))
        assertEquals("1 KB", formatCacheBytes(1024))
        assertEquals("1.5 KB", formatCacheBytes(1536))
        assertEquals("500 KB", formatCacheBytes(500L * 1024L))
        assertEquals("1.00 MB", formatCacheBytes(1024L * 1024L))
        assertEquals("0 B", formatCacheBytes(-10))

        assertEquals("1", nextCacheEpoch("0"))
        assertEquals("2", nextCacheEpoch("1"))
        assertEquals("1", nextCacheEpoch("invalid"))
        assertTrue(isNewerCacheEpoch("2", "1"))
        assertTrue(isNewerCacheEpoch("1", "invalid"))
        assertTrue(!isNewerCacheEpoch(null, "1"))
        assertTrue(!isNewerCacheEpoch("1", "1"))
        assertTrue(!isNewerCacheEpoch("invalid", "1"))
    }

    @Test
    fun compactServerPresetLabelsKeepOnlyTheHostForSingleLineButtons() {
        assertEquals("bsb.prts.cc", compactServerEndpoint("https://bsb.prts.cc"))
        assertEquals("bsb.mugendaimewtype.com", compactServerEndpoint("https://bsb.mugendaimewtype.com/"))
        assertEquals("127.0.0.1:9876", compactServerEndpoint("http://127.0.0.1:9876"))
        assertEquals("plain-host", compactServerEndpoint("plain-host"))
    }

    @Test
    fun serverDialogPalettesKeepPresetTextAndButtonsReadableInBothThemes() {
        listOf(false, true).forEach { dark ->
            val palette = ServerDialogPalette.fromDarkMode(dark)
            assertEquals(dark, isDarkColor(palette.surface))
            assertTrue(contrastRatio(palette.primaryText, palette.surface) >= 4.5)
            assertTrue(contrastRatio(palette.secondaryText, palette.surface) >= 4.5)
            assertTrue(contrastRatio(palette.primaryText, palette.presetBackground) >= 4.5)
            assertTrue(contrastRatio(palette.onAccent, palette.accent) >= 4.5)
            assertTrue(contrastRatio(palette.accent, palette.surface) >= 4.5)
            assertNotEquals(palette.presetText, palette.presetBackground)
            assertNotEquals(palette.onAccent, palette.accent)
        }
    }
}
