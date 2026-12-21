package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconControllerTest {
    @Test
    fun hidingTheIconDisablesOnlyTheLauncherAlias() {
        assertEquals(LauncherAliasAction.DISABLE, launcherAliasAction(hideLauncherIcon = true, aliasEnabled = true))
        assertEquals(LauncherAliasAction.KEEP, launcherAliasAction(hideLauncherIcon = true, aliasEnabled = false))
    }

    @Test
    fun showingTheIconReenablesTheLauncherAlias() {
        assertEquals(LauncherAliasAction.ENABLE, launcherAliasAction(hideLauncherIcon = false, aliasEnabled = false))
        assertEquals(LauncherAliasAction.KEEP, launcherAliasAction(hideLauncherIcon = false, aliasEnabled = true))
    }

    @Test
    fun launcherSwitchDefaultsToVisibleAndIsSynchronizedAsABooleanSetting() {
        assertFalse(SettingsSnapshot().hideLauncherIcon)
        assertTrue(SettingsContract.KEY_HIDE_LAUNCHER_ICON in SettingsContract.BOOLEAN_SETTING_KEYS)
    }
}
