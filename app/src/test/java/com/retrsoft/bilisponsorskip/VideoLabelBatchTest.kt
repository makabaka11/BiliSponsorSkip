package com.retrsoft.bilisponsorskip

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoLabelBatchTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parsesBatchAndUsesUpstreamWholeVideoCategoryPriority() {
        val labels = SponsorBlockClient().parseVideoLabelsBatch(
            """
            [
              {"videoID":"BV1aaaaaaaaa","segments":[{"category":"aigc_voiceover"},{"category":"exclusive_access"}]},
              {"videoID":"BV1bbbbbbbbb","segments":[{"category":"aigc_script"},{"category":"aigc_video"}]},
              {"videoID":"BV1ccccccccc","segments":[]}
            ]
            """.trimIndent(),
        )
        assertEquals("exclusive_access", labels["BV1aaaaaaaaa"])
        assertEquals("aigc_script", labels["BV1bbbbbbbbb"])
        assertEquals(3, labels.size) // third item is present and maps to the explicit null value
        assertTrue(labels.containsKey("BV1ccccccccc"))
        assertNull(labels["BV1ccccccccc"])
    }

    @Test
    fun prefersOrdinaryFullVideoLabelsOverAigcGroup() {
        assertEquals("exclusive_access", pickPreferredFullVideoCategory(listOf("aigc_video", "exclusive_access")))
        assertEquals("aigc_overall", pickPreferredFullVideoCategory(listOf("", "aigc_overall")))
        assertNull(pickPreferredFullVideoCategory(listOf("", "  ")))
    }

    @Test
    fun parsesPegasusAidUriAndDirectBvidUri() {
        val fromAid = parseThumbnailVideoUri("bilibili://video/117456702087067?cid=42824632769&player_height=1080")
        assertNotNull(fromAid)
        assertEquals(BvId.fromAid(117456702087067L), fromAid!!.bvid)
        assertEquals("42824632769", fromAid.cid)
        assertEquals("BV1iaUoztEWS", parseThumbnailVideoUri("bilibili://video/BV1iaUoztEWS?cid=1")?.bvid)
        assertNull(parseThumbnailVideoUri("bilibili://bangumi/play/123"))
        assertNull(parseThumbnailVideoUri(null))
    }

    @Test
    fun cachePersistsPositiveAndNegativeLabelsAndExpiresByTtl() {
        val file = File(temp.root, "video-label-cache.json")
        var now = 1000L
        val cache = VideoLabelCache(file, "https://a", "epoch", clock = { now }, ttlMs = 100)
        cache.put("BV1aaaaaaaaa", "exclusive_access")
        cache.put("BV1bbbbbbbbb", null)
        assertEquals(CachedVideoLabel("exclusive_access"), cache.get("BV1aaaaaaaaa"))
        assertEquals(CachedVideoLabel(null), cache.get("BV1bbbbbbbbb"))
        assertNull(cache.get("BV1ccccccccc"))

        val reopened = VideoLabelCache(file, "https://a", "epoch", clock = { now }, ttlMs = 100)
        assertEquals("exclusive_access", reopened.get("BV1aaaaaaaaa")?.category)
        assertTrue(reopened.get("BV1bbbbbbbbb") != null)
        now += 101
        assertNull(reopened.get("BV1aaaaaaaaa"))
        assertNull(reopened.get("BV1bbbbbbbbb"))
    }

    @Test
    fun cacheIsScopedByServerEpochAndHonorsCapacity() {
        val file = File(temp.root, "video-label-cache.json")
        val cache = VideoLabelCache(file, "https://a", "1", clock = { 1000L }, maxEntries = 2)
        cache.put("BV1aaaaaaaaa", "sponsor")
        cache.put("BV1bbbbbbbbb", "selfpromo")
        cache.put("BV1ccccccccc", "exclusive_access")
        assertEquals(2, cache.entryCount())
        assertNull(cache.get("BV1aaaaaaaaa"))
        cache.rebind("https://b", "1")
        assertEquals(0, cache.entryCount())

        val reopened = VideoLabelCache(file, "https://b", "2", clock = { 1000L })
        assertEquals(0, reopened.entryCount())
    }

    @Test
    fun thumbnailSettingDefaultsOnAndIsPushedInSettingsBundle() {
        val snapshot = SettingsSnapshot()
        assertTrue(snapshot.thumbnailLabels)
        assertTrue(SettingsContract.KEY_THUMBNAIL_LABELS in SettingsContract.BOOLEAN_SETTING_KEYS)
        assertFalse(snapshot.copy(thumbnailLabels = false).thumbnailLabels)
    }
}
