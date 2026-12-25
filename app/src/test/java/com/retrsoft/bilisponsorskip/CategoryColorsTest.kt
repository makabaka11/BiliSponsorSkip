package com.retrsoft.bilisponsorskip

import org.junit.Assert.*
import org.junit.Test

class CategoryColorsTest {
    @Test fun normalizesValidRgbAndRejectsMalformedOrTransparentValues() {
        assertEquals("#AABBCC", CategoryColors.normalize(" aabbcc "))
        assertEquals("#00D400", CategoryColors.normalize("#00d400"))
        listOf(null, "", "#123", "#AAFFFFFF", "red", "#ZZ0000").forEach {
            assertNull(CategoryColors.normalize(it))
        }
    }

    @Test fun defaultsAndResetRetainOriginalTrackAndLabelColors() {
        assertEquals(0xFF00D400.toInt(), CategoryColors.resolve("sponsor"))
        assertEquals(0xFF007800.toInt(), CategoryColors.resolve("sponsor", preview = true))
        assertEquals(0xFFBFBF35.toInt(), CategoryColors.resolve("selfpromo", preview = true))
        assertEquals(CategoryColors.resolve("sponsor"), CategoryColors.resolve("sponsor", ""))
        assertEquals(CategoryColors.resolve("sponsor"), CategoryColors.resolve("sponsor", "invalid"))
        assertEquals(0xFFE53935.toInt(), CategoryColors.resolve("jumpscare"))
        assertEquals(0xFF8E2424.toInt(), CategoryColors.resolve("jumpscare", preview = true))
        assertEquals(0xFFE53935.toInt(), SettingsSnapshot().categoryColor("jumpscare"))
        assertEquals(0xFF008A5C.toInt(), CategoryColors.resolve("exclusive_access"))
        assertEquals(0xFF005539.toInt(), CategoryColors.resolve("exclusive_access", preview = true))
        assertEquals(0xFFFF1684.toInt(), CategoryColors.resolve("poi_highlight"))
        assertEquals(0xFF9B044C.toInt(), CategoryColors.resolve("poi_highlight", preview = true))
    }

    @Test fun categoryOverridesAreIndependentAndTitleEligibilityIsUnchanged() {
        val snapshot = SettingsSnapshot(categoryColors = mapOf("sponsor" to "#448AFF", "interaction" to "#FF5252"))
        assertEquals(0xFF448AFF.toInt(), snapshot.categoryColor("sponsor"))
        assertEquals(0xFFFF5252.toInt(), snapshot.categoryColor("interaction"))
        assertEquals(CategoryColors.resolve("intro"), snapshot.categoryColor("intro"))
        assertNotEquals(snapshot.categoryColor("sponsor"), snapshot.categoryColor("sponsor", preview = true))
        assertEquals(0xFF000000.toInt(), CategoryColors.resolve("sponsor", "#000000"))
        assertEquals("#000000", CategoryColors.hex(0xFF000000.toInt()))
    }

    @Test fun textAlwaysChoosesAnAccessibleBlackOrWhiteForeground() {
        listOf("#FFFF00", "#00D400", "#FFFFFF", "#000000", "#448AFF", "#CC00FF", "#E53935", "#8E2424", "#008A5C", "#005539", "#FF1684", "#9B044C").forEach {
            val background = CategoryColors.resolve("sponsor", it, preview = true)
            assertTrue(contrastRatio(CategoryColors.foreground(background), background) >= 4.5)
        }
    }
}
