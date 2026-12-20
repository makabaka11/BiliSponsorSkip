package com.retrsoft.bilisponsorskip

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookHealthTest {
    private fun tracker(pkg: String = "com.bilibili.app.in") =
        HookHealthTracker(pkg, "3.20.4", 8_230_800L, clock = { 1_766_000_000_000L })

    @Test
    fun catalogIsGroupedUniquelyAndContainsTwelveRealChecks() {
        assertEquals(12, HookHealthCatalog.definitions.size)
        assertEquals(12, HookHealthCatalog.definitions.map { it.id }.toSet().size)
        assertEquals(2, HookHealthCatalog.definitions.count { it.group == HookHealthGroup.FRAMEWORK })
        assertEquals(5, HookHealthCatalog.definitions.count { it.group == HookHealthGroup.PLAYER })
        assertEquals(3, HookHealthCatalog.definitions.count { it.group == HookHealthGroup.IDENTITY })
        assertEquals(2, HookHealthCatalog.definitions.count { it.group == HookHealthGroup.UI })
        assertTrue(HookHealthCatalog.definitions.all { it.title.isNotBlank() && it.description.isNotBlank() })
        assertEquals("✓", HookHealthStatus.PASSED.symbol)
        assertEquals("✗", HookHealthStatus.FAILED.symbol)
        assertEquals("…", HookHealthStatus.PENDING.symbol)
    }

    @Test
    fun onlyAllTwelvePassingChecksProduceOneHundredPercent() {
        val tracker = tracker()
        val initial = tracker.snapshot()
        assertEquals(12, initial.total)
        assertEquals(0, initial.passed)
        assertEquals(12, initial.pending)
        assertEquals(0, initial.percent)
        assertFalse(initial.fullyHealthy)

        HookHealthCatalog.definitions.take(11).forEach { tracker.markPassed(it.id) }
        val partial = tracker.snapshot()
        assertEquals(11, partial.passed)
        assertEquals(1, partial.pending)
        assertEquals(91, partial.percent)
        assertFalse(partial.fullyHealthy)

        tracker.markPassed(HookHealthCatalog.definitions.last().id, "ok")
        val complete = tracker.snapshot()
        assertEquals(100, complete.percent)
        assertEquals(12, complete.passed)
        assertEquals(0, complete.failed)
        assertTrue(complete.fullyHealthy)
        assertEquals(1_766_000_000_000L, complete.updatedAt)
    }

    @Test
    fun failedAndUnknownReportsAreHandledWithoutInflatingTheRate() {
        val tracker = tracker()
        tracker.markPassed(HookHealthItem.MODULE_INIT)
        tracker.markFailed(HookHealthItem.MUTE_CONTROL, "no setVolume\nsignature")
        tracker.markFailed("unknown_item", "ignored")
        val snapshot = tracker.snapshot()
        assertEquals(1, snapshot.passed)
        assertEquals(1, snapshot.failed)
        assertEquals(10, snapshot.pending)
        assertEquals(8, snapshot.percent)
        assertEquals("no setVolume signature", snapshot.items.first { it.definition.id == HookHealthItem.MUTE_CONTROL }.detail)
    }

    @Test
    fun fatalInitializationFailsOnlyStillPendingChecks() {
        val tracker = tracker()
        tracker.markPassed(HookHealthItem.MODULE_INIT)
        tracker.markFailed(HookHealthItem.SETTINGS_ENTRY_HOOK, "missing fragment")
        tracker.failPending("后台安装线程启动失败")
        val snapshot = tracker.snapshot()
        assertEquals(1, snapshot.passed)
        assertEquals(11, snapshot.failed)
        assertEquals(0, snapshot.pending)
        assertEquals(8, snapshot.percent)
        assertEquals("missing fragment", snapshot.items.first { it.definition.id == HookHealthItem.SETTINGS_ENTRY_HOOK }.detail)
    }

    @Test
    fun listenersReceiveSnapshotsAndHostMetadataUpdates() {
        val tracker = tracker()
        val updates = mutableListOf<HookHealthSnapshot>()
        val listener: (HookHealthSnapshot) -> Unit = { updates += it }
        tracker.addListener(listener)
        tracker.updateHostInfo("9.24.0", 9_240_300L)
        tracker.markPassed(HookHealthItem.TITLE_TEXT_HOOK, "setText")
        tracker.removeListener(listener)
        tracker.markFailed(HookHealthItem.TITLE_TEXT_HOOK, "after removal")

        assertEquals(2, updates.size)
        assertEquals("9.24.0", updates.last().hostVersionName)
        assertEquals(9_240_300L, updates.last().hostVersionCode)
        assertEquals(HookHealthStatus.PASSED, updates.last().items.first { it.definition.id == HookHealthItem.TITLE_TEXT_HOOK }.status)
        assertEquals(HookHealthStatus.FAILED, tracker.snapshot().items.first { it.definition.id == HookHealthItem.TITLE_TEXT_HOOK }.status)
    }

    @Test
    fun snapshotsRoundTripThroughJsonAndMalformedInputIsRejected() {
        val tracker = tracker()
        tracker.markPassed(HookHealthItem.MODULE_INIT, "ok")
        tracker.markFailed(HookHealthItem.IDENTITY_STORY, "StoryTitleWidget onStart/onStop not found")
        val snapshot = tracker.snapshot()
        val raw = snapshot.toJson()

        val restored = HookHealthSnapshot.fromJson(raw)
        assertNotNull(restored)
        assertEquals(snapshot, restored)
        assertEquals(1, restored!!.passed)
        assertEquals(1, restored.failed)
        assertEquals(10, restored.pending)
        assertEquals(snapshot.items.first { it.definition.id == HookHealthItem.IDENTITY_STORY }.detail,
            restored.items.first { it.definition.id == HookHealthItem.IDENTITY_STORY }.detail)

        assertNull(HookHealthSnapshot.fromJson(null))
        assertNull(HookHealthSnapshot.fromJson("{broken"))
        assertNull(HookHealthSnapshot.fromJson("""{"schema":99,"hostPackage":"x"}"""))
        assertNull(HookHealthSnapshot.fromJson("""{"schema":1,"hostPackage":""}"""))
    }

    @Test
    fun missingOrUnknownStoredItemsDefaultToPendingAndUnknownStatusToFailed() {
        val raw = JSONObject().apply {
            put("schema", 1)
            put("hostPackage", "tv.danmaku.bili")
            put("hostVersionName", "9.24.0")
            put("updatedAt", 42L)
            put("items", org.json.JSONArray().apply {
                put(JSONObject().apply {
                    put("id", HookHealthItem.PLAYER_PROGRESS_HOOK)
                    put("status", "PASSED")
                    put("detail", "Hook 2 methods")
                })
                put(JSONObject().apply {
                    put("id", HookHealthItem.MUTE_CONTROL)
                    put("status", "SOMETHING_NEW")
                })
                put(JSONObject().apply {
                    put("id", "removed_check")
                    put("status", "PASSED")
                })
            })
        }.toString()
        val restored = HookHealthSnapshot.fromJson(raw)!!
        assertEquals(12, restored.total)
        assertEquals(1, restored.passed)
        assertEquals(1, restored.failed)
        assertEquals(10, restored.pending)
        assertEquals("Hook 2 methods", restored.items.first { it.definition.id == HookHealthItem.PLAYER_PROGRESS_HOOK }.detail)
    }

    @Test
    fun overviewAggregatesHostsAndReportsPendingOrFailedStatesHonestly() {
        val international = tracker("com.bilibili.app.in")
        HookHealthCatalog.definitions.forEach { international.markPassed(it.id) }
        val domestic = tracker("tv.danmaku.bili")
        HookHealthCatalog.definitions.take(11).forEach { domestic.markPassed(it.id) }
        domestic.markFailed(HookHealthItem.IDENTITY_STORY, "missing")
        domestic.markFailed(HookHealthItem.MUTE_CONTROL, "missing")

        val overview = HookHealthOverview(listOf(international.snapshot(), domestic.snapshot()))
        assertEquals(24, overview.total)
        assertEquals(21, overview.passed)
        assertEquals(2, overview.failed)
        assertEquals(1, overview.pending)
        assertEquals(87, overview.percent)
        assertFalse(overview.fullyHealthy)
        assertTrue(overview.headline().contains("检查中"))
        assertEquals(
            "部分功能异常\n国际版 3.20.4\n国内版（粉版） 3.20.4",
            overview.summary(),
        )
        assertFalse(overview.summary().contains("%"))
        assertFalse(overview.summary().contains("项通过"))

        val healthySingle = HookHealthOverview(listOf(international.snapshot()))
        assertEquals("全部功能正常", healthySingle.cardStatus())
        assertEquals("国际版 3.20.4", healthySingle.clientVersions())
        assertEquals("全部功能正常\n国际版 3.20.4", healthySingle.summary())
        assertFalse(healthySingle.summary().contains("100%"))

        domestic.failPending("done")
        val finished = HookHealthOverview(listOf(international.snapshot(), domestic.snapshot()))
        assertEquals(87, finished.percent)
        assertEquals(0, finished.pending)
        assertTrue(finished.headline().contains("3 项 Hook 失败"))
        assertEquals("部分功能异常", finished.cardStatus())

        val noData = HookHealthOverview(emptyList())
        assertFalse(noData.hasData)
        assertEquals(0, noData.percent)
        assertTrue(noData.headline().contains("暂无上报"))
        assertTrue(noData.summary().contains("暂无客户端上报"))
    }

    @Test
    fun storedSnapshotsAreLoadedOnlyForTheirDeclaredHost() {
        val tracker = tracker("tv.danmaku.bili")
        HookHealthCatalog.definitions.forEach { tracker.markPassed(it.id) }
        val stored = mapOf(SettingsContract.hookHealthKey("tv.danmaku.bili") to tracker.snapshot().toJson())
        val overview = hookHealthOverviewFromPreferences({ key -> stored[key] }, listOf("tv.danmaku.bili", "com.bilibili.app.in"))
        assertEquals(1, overview.snapshots.size)
        assertTrue(overview.fullyHealthy)
        assertEquals("国内版（粉版）", hostDisplayName("tv.danmaku.bili"))
        assertEquals("国际版", hostDisplayName("com.bilibili.app.in"))
    }
}
