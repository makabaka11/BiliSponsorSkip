package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PointNavigationTest {
    private fun segment(
        id: String,
        category: String,
        actionType: String,
        startMs: Int = 0,
        endMs: Int = startMs,
    ) = SponsorBlockClient.Segment(startMs, endMs, id, category, actionType = actionType)

    @Test
    fun exclusiveAccessAndHighlightsSurviveFilteringWithoutIntervalDurationOrSkipSettings() {
        val segments = listOf(
            segment("exclusive", "exclusive_access", SponsorBlockClient.ACTION_FULL),
            segment("sponsor-full", "sponsor", SponsorBlockClient.ACTION_FULL),
            segment("poi", "poi_highlight", SponsorBlockClient.ACTION_POI, 30_000),
            segment("muted", "sponsor", SponsorBlockClient.ACTION_MUTE, 10_000, 15_000),
        )

        val defaults = filterActiveSegments(segments, SettingsSnapshot(minDurationSeconds = 5))
        assertEquals(setOf("exclusive", "sponsor-full", "poi", "muted"), defaults.map { it.uuid }.toSet())

        val withoutMute = filterActiveSegments(segments, SettingsSnapshot(muteSegments = false, minDurationSeconds = 5))
        assertEquals(setOf("exclusive", "sponsor-full", "poi"), withoutMute.map { it.uuid }.toSet())

        val hiddenExclusive = filterActiveSegments(
            segments,
            SettingsSnapshot(
                categoryModes = SettingsContract.DEFAULT_CATEGORY_MODES + ("exclusive_access" to CategoryMode.DISABLED),
            ),
        )
        assertTrue(hiddenExclusive.none { it.uuid == "exclusive" })
        assertTrue(hiddenExclusive.any { it.uuid == "sponsor-full" })
        assertTrue(hiddenExclusive.any { it.uuid == "poi" })
    }

    @Test
    fun manualHighlightsOfferOnlyFuturePointsAndUpstreamChoosesLatestFuturePoint() {
        val segments = listOf(
            segment("past", "poi_highlight", SponsorBlockClient.ACTION_POI, 10_000),
            segment("next", "poi_highlight", SponsorBlockClient.ACTION_POI, 30_000),
            segment("later", "poi_highlight", SponsorBlockClient.ACTION_POI, 50_000),
        )
        val manual = SettingsSnapshot()
        assertEquals(CategoryMode.MANUAL_SKIP, manual.categoryMode("poi_highlight"))
        assertEquals("later", selectUpcomingPoint(segments, 0, CategoryMode.MANUAL_SKIP, manual)?.uuid)
        assertEquals("later", selectUpcomingPoint(segments, 35_000, CategoryMode.MANUAL_SKIP, manual)?.uuid)
        assertNull(selectUpcomingPoint(segments, 50_000, CategoryMode.MANUAL_SKIP, manual))
        assertNull(selectUpcomingPoint(segments, 0, CategoryMode.AUTO_SKIP, manual))
    }

    @Test
    fun automaticHighlightsRequireAutoModeAndIgnoreDisabledOrOverlayPolicies() {
        val points = listOf(
            segment("p1", "poi_highlight", SponsorBlockClient.ACTION_POI, 30_000),
            segment("p2", "poi_highlight", SponsorBlockClient.ACTION_POI, 45_000),
        )
        val auto = SettingsSnapshot(
            categoryModes = SettingsContract.DEFAULT_CATEGORY_MODES + ("poi_highlight" to CategoryMode.AUTO_SKIP),
        )
        assertEquals("p2", selectUpcomingPoint(points, 10_000, CategoryMode.AUTO_SKIP, auto)?.uuid)
        assertNull(selectUpcomingPoint(points, 45_000, CategoryMode.AUTO_SKIP, auto))

        val disabled = SettingsSnapshot(
            categoryModes = SettingsContract.DEFAULT_CATEGORY_MODES + ("poi_highlight" to CategoryMode.DISABLED),
        )
        val overlay = SettingsSnapshot(
            categoryModes = SettingsContract.DEFAULT_CATEGORY_MODES + ("poi_highlight" to CategoryMode.SHOW_OVERLAY),
        )
        assertNull(selectUpcomingPoint(points, 0, CategoryMode.AUTO_SKIP, disabled))
        assertNull(selectUpcomingPoint(points, 0, CategoryMode.MANUAL_SKIP, overlay))
    }
}
