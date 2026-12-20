package com.retrsoft.bilisponsorskip

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SegmentResponseCacheTest {
    private var now = 1_766_000_000_000L
    private var today = "2026-12-20"
    private val tempFiles = mutableListOf<File>()
    private val errors = mutableListOf<String>()

    @After
    fun cleanUp() {
        tempFiles.forEach { it.deleteRecursively() }
    }

    private fun newCache(
        file: File? = null,
        serverUrl: String = "https://a.example",
        epoch: String = "0",
        ttlMs: Long = 60_000L,
        maxEntries: Int = 10,
        maxSizeBytes: Long = 10_000L,
    ) = SegmentResponseCache(
        file = file,
        serverUrl = serverUrl,
        epoch = epoch,
        clock = { now },
        dayOf = { today },
        ttlMs = ttlMs,
        maxEntries = maxEntries,
        maxSizeBytes = maxSizeBytes,
        onError = { message, _ -> errors += message },
    )

    private fun tempDir(): File = Files.createTempDirectory("bilisponsorskip-cache-test").toFile().also(tempFiles::add)

    private fun CachedSegmentResponse.byteSize() = body.toByteArray(Charsets.UTF_8).size.toLong()

    @Test
    fun hitStatisticsCountOnlyReadsAndMatchReturnedBytes() {
        val cache = newCache()
        val payload = CachedSegmentResponse(200, "[]")
        cache.put("abcd", payload)

        assertEquals(payload, cache.get("abcd"))
        assertEquals(0L, cache.stats().dailyHits)

        assertEquals(payload, cache.get("abcd", countAsHit = true))
        val stats = cache.stats()
        assertEquals(1, stats.entryCount)
        assertEquals(payload.byteSize(), stats.sizeBytes)
        assertEquals(1L, stats.dailyHits)
        assertEquals(payload.byteSize(), stats.dailyBytesRead)
        assertEquals(10, stats.maxEntries)
        assertEquals(10_000L, stats.maxSizeBytes)
        assertEquals(today, stats.day)
    }

    @Test
    fun entriesExpireAtAbsoluteTtlAnd404IsCacheable() {
        val cache = newCache(ttlMs = 1_000L)
        cache.put("abcd", CachedSegmentResponse(404, ""))
        now += 999
        assertNotNull(cache.get("abcd", countAsHit = true))
        now += 1
        assertNull(cache.get("abcd"))
        assertEquals(0, cache.stats().entryCount)
        assertEquals(0L, cache.stats().sizeBytes)

        cache.put("bad", CachedSegmentResponse(500, "oops"))
        assertNull(cache.get("bad"))
        assertEquals(0, cache.stats().entryCount)
    }

    @Test
    fun evictsOldestCreatedEntryWhenEntryLimitIsExceededEvenAfterReads() {
        val cache = newCache(maxEntries = 2)
        cache.put("a", CachedSegmentResponse(200, "a"))
        now += 1_000
        cache.put("b", CachedSegmentResponse(200, "b"))
        assertNotNull(cache.get("a", countAsHit = true))
        now += 1_000
        cache.put("c", CachedSegmentResponse(200, "c"))

        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertEquals(2, cache.stats().entryCount)
    }

    @Test
    fun sizeCapEvictsOldestEntriesAndAnOversizedPayloadIsNotRetained() {
        val cache = newCache(maxEntries = 100, maxSizeBytes = 10)
        cache.put("a", CachedSegmentResponse(200, "123456"))
        now += 1
        cache.put("b", CachedSegmentResponse(200, "1234"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertEquals(10L, cache.stats().sizeBytes)

        now += 1
        cache.put("c", CachedSegmentResponse(200, "12345"))
        assertNull(cache.get("a"))
        assertNotNull(cache.get("b"))
        assertNotNull(cache.get("c"))
        assertEquals(9L, cache.stats().sizeBytes)

        now += 1
        cache.put("huge", CachedSegmentResponse(200, "x".repeat(20)))
        assertNull(cache.get("huge"))
        assertEquals(0, cache.stats().entryCount)
        assertEquals(0L, cache.stats().sizeBytes)
    }

    @Test
    fun dailyStatisticsResetOnANewDayWhileEntriesRemainUsable() {
        val cache = newCache()
        cache.put("abcd", CachedSegmentResponse(200, "segment-data"))
        cache.get("abcd", countAsHit = true)
        assertEquals(1L, cache.stats().dailyHits)

        today = "2026-12-21"
        val reset = cache.stats()
        assertEquals("2026-12-21", reset.day)
        assertEquals(1, reset.entryCount)
        assertEquals(0L, reset.dailyHits)
        assertEquals(0L, reset.dailyBytesRead)

        cache.get("abcd", countAsHit = true)
        assertEquals(1L, cache.stats().dailyHits)
    }

    @Test
    fun clearResetsEntriesAndDailyStats() {
        val file = File(tempDir(), "cache.json")
        val cache = newCache(file)
        cache.put("abcd", CachedSegmentResponse(200, "[]"))
        cache.get("abcd", countAsHit = true)
        assertTrue(cache.clear())
        val stats = cache.stats()
        assertEquals(0, stats.entryCount)
        assertEquals(0L, stats.sizeBytes)
        assertEquals(0L, stats.dailyHits)
        assertEquals(0L, stats.dailyBytesRead)
        assertNull(cache.get("abcd"))

        val reopened = newCache(file)
        assertEquals(0, reopened.stats().entryCount)
        assertEquals(0L, reopened.stats().dailyHits)
    }

    @Test
    fun persistedPayloadAndStatisticsSurviveReloadButKeepOriginalExpiry() {
        val file = File(tempDir(), "cache.json")
        val first = newCache(file, ttlMs = 5_000L)
        val payload = CachedSegmentResponse(200, "{\"segments\":[]}中文")
        first.put("abcd", payload)
        first.get("abcd", countAsHit = true)
        val persisted = first.stats()

        now += 2_000
        val reopened = newCache(file, ttlMs = 5_000L)
        assertEquals(payload, reopened.get("abcd"))
        val restored = reopened.stats()
        assertEquals(1, restored.entryCount)
        assertEquals(persisted.sizeBytes, restored.sizeBytes)
        assertEquals(1L, restored.dailyHits)
        assertEquals(persisted.dailyBytesRead, restored.dailyBytesRead)

        now += 3_000
        val expired = newCache(file, ttlMs = 5_000L)
        assertNull(expired.get("abcd"))
        assertEquals(0, expired.stats().entryCount)
    }

    @Test
    fun serverOrEpochChangeInvalidatesStoredResponses() {
        val file = File(tempDir(), "cache.json")
        val cache = newCache(file)
        cache.put("abcd", CachedSegmentResponse(200, "[]"))
        cache.get("abcd", countAsHit = true)

        cache.rebind("https://a.example", "0")
        assertNotNull(cache.get("abcd"))
        cache.rebind("https://b.example", "0")
        assertNull(cache.get("abcd"))
        assertEquals(0L, cache.stats().dailyHits)
        assertEquals(0, cache.stats().entryCount)

        cache.put("abcd", CachedSegmentResponse(200, "[]"))
        cache.rebind("https://b.example", "1")
        assertNull(cache.get("abcd"))
        assertEquals("1", cache.epoch)

        val reopenedWithOldEpoch = newCache(file, serverUrl = "https://b.example", epoch = "0")
        assertNull(reopenedWithOldEpoch.get("abcd"))
        assertEquals("0", reopenedWithOldEpoch.epoch)
    }

    @Test
    fun corruptStorageFallsBackToEmptyAndIsReplacedByTheNextEntry() {
        val file = File(tempDir(), "cache.json")
        file.writeText("{not valid json")
        val cache = newCache(file)
        assertNull(cache.get("abcd"))
        assertTrue(errors.isNotEmpty())

        cache.put("abcd", CachedSegmentResponse(200, "[]"))
        assertEquals("[]", cache.get("abcd")?.body)
        assertNotNull(newCache(file).get("abcd"))
    }

    @Test
    fun removeInvalidatesOnlyTheRequestedPrefix() {
        val cache = newCache()
        cache.put("aaaa", CachedSegmentResponse(200, "a"))
        cache.put("bbbb", CachedSegmentResponse(200, "b"))
        cache.remove("aaaa")
        assertNull(cache.get("aaaa"))
        assertNotNull(cache.get("bbbb"))
        assertEquals(1, cache.stats().entryCount)
    }
}
