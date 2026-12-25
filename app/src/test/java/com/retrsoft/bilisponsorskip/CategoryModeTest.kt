package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Test

class CategoryModeTest {
    @Test
    fun defaultsMatchOriginalBrowserExtension() {
        assertEquals(CategoryMode.AUTO_SKIP, SettingsContract.defaultCategoryMode("sponsor"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.defaultCategoryMode("selfpromo"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.defaultCategoryMode("interaction"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.defaultCategoryMode("intro"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.defaultCategoryMode("outro"))
        assertEquals(CategoryMode.SHOW_OVERLAY, SettingsContract.defaultCategoryMode("preview"))
        assertEquals(CategoryMode.DISABLED, SettingsContract.defaultCategoryMode("filler"))
        assertEquals(CategoryMode.AUTO_SKIP, SettingsContract.defaultCategoryMode("padding"))
        assertEquals(CategoryMode.AUTO_SKIP, SettingsContract.defaultCategoryMode("music_offtopic"))
        assertEquals(CategoryMode.AUTO_SKIP, SettingsContract.defaultCategoryMode("jumpscare"))
        assertEquals(CategoryMode.SHOW_OVERLAY, SettingsContract.defaultCategoryMode("exclusive_access"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.defaultCategoryMode("poi_highlight"))
        assertEquals("惊吓", "jumpscare".categoryLabel())
        assertEquals("独家访问/抢先体验", "exclusive_access".categoryLabel())
        assertEquals("精彩时刻/重点", "poi_highlight".categoryLabel())
    }

    @Test
    fun invalidPersistedModeFallsBackToCategoryDefault() {
        val default = SettingsContract.defaultCategoryMode("preview")
        assertEquals(default, CategoryMode.fromPersisted("unexpected", default))
        assertEquals(CategoryMode.MANUAL_SKIP, CategoryMode.fromPersisted("manual_skip", default))
    }

    @Test
    fun everySupportedCategoryHasAnExplicitDefault() {
        assertEquals(SettingsContract.CATEGORIES.toSet(), SettingsContract.DEFAULT_CATEGORY_MODES.keys)
        assertEquals(12, SettingsContract.CATEGORIES.size)
        assertEquals(CategoryMode.AUTO_SKIP, SettingsSnapshot().categoryMode("jumpscare"))
        assertEquals(CategoryMode.SHOW_OVERLAY, SettingsSnapshot().categoryMode("exclusive_access"))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsSnapshot().categoryMode("poi_highlight"))
    }

    @Test
    fun newlyAddedCategoryIsNotMisreadAsLegacyDisabledPreference() {
        assertEquals(
            SettingsContract.CATEGORIES.toSet(),
            SettingsContract.LEGACY_CATEGORIES + setOf("jumpscare", "exclusive_access", "poi_highlight"),
        )
        assertEquals(false, "exclusive_access" in SettingsContract.LEGACY_CATEGORIES)
        assertEquals(false, "poi_highlight" in SettingsContract.LEGACY_CATEGORIES)
        assertEquals(CategoryMode.AUTO_SKIP, SettingsSnapshot(categoryModes = mapOf("jumpscare" to CategoryMode.AUTO_SKIP)).categoryMode("jumpscare"))
    }

    @Test
    fun exclusiveAccessIsAWholeVideoLabelAndNeverASkipMode() {
        assertEquals(
            listOf(CategoryMode.DISABLED, CategoryMode.SHOW_OVERLAY),
            SettingsContract.allowedCategoryModes("exclusive_access"),
        )
        assertEquals(
            CategoryMode.SHOW_OVERLAY,
            SettingsSnapshot(categoryModes = mapOf("exclusive_access" to CategoryMode.AUTO_SKIP)).categoryMode("exclusive_access"),
        )
        assertEquals(
            CategoryMode.SHOW_OVERLAY,
            SettingsSnapshot(categoryModes = mapOf("exclusive_access" to CategoryMode.MANUAL_SKIP)).categoryMode("exclusive_access"),
        )
        assertEquals(
            CategoryMode.DISABLED,
            SettingsSnapshot(categoryModes = mapOf("exclusive_access" to CategoryMode.DISABLED)).categoryMode("exclusive_access"),
        )
        assertEquals("显示整片标签", categoryModeLabel("exclusive_access", CategoryMode.SHOW_OVERLAY))
        assertEquals("自动跳过", categoryModeLabel("poi_highlight", CategoryMode.AUTO_SKIP))
        assertEquals(listOf(CategoryMode.DISABLED, CategoryMode.SHOW_OVERLAY, CategoryMode.MANUAL_SKIP, CategoryMode.AUTO_SKIP),
            SettingsContract.allowedCategoryModes("poi_highlight"))
    }

    @Test
    fun unknownServerCategoryIsDisabled() {
        assertEquals(CategoryMode.DISABLED, SettingsSnapshot().categoryMode("unknown"))
    }

    @Test
    fun legacySwitchesPreserveTheirPreviousBehavior() {
        assertEquals(CategoryMode.DISABLED, SettingsContract.legacyCategoryMode(enabled = false, autoSkip = true))
        assertEquals(CategoryMode.AUTO_SKIP, SettingsContract.legacyCategoryMode(enabled = true, autoSkip = true))
        assertEquals(CategoryMode.MANUAL_SKIP, SettingsContract.legacyCategoryMode(enabled = true, autoSkip = false))
    }
}
