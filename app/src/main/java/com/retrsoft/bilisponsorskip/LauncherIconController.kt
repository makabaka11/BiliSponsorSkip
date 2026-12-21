package com.retrsoft.bilisponsorskip

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

internal enum class LauncherAliasAction {
    ENABLE,
    DISABLE,
    KEEP,
}

/**
 * Only the launcher alias is toggled. SettingsActivity stays available through Bilibili's
 * embedded settings entry and the explicit OPEN_SETTINGS intent, so hiding the icon can always
 * be undone without reinstalling the module.
 */
internal fun launcherAliasAction(hideLauncherIcon: Boolean, aliasEnabled: Boolean): LauncherAliasAction =
    when {
        hideLauncherIcon && aliasEnabled -> LauncherAliasAction.DISABLE
        !hideLauncherIcon && !aliasEnabled -> LauncherAliasAction.ENABLE
        else -> LauncherAliasAction.KEEP
    }

internal object LauncherIconController {
    const val ALIAS_CLASS = "${SettingsContract.MODULE_PACKAGE}.LauncherAlias"

    fun apply(context: Context, hideLauncherIcon: Boolean): Boolean = runCatching {
        val packageManager = context.packageManager
        val alias = ComponentName(context.packageName, ALIAS_CLASS)
        val state = packageManager.getComponentEnabledSetting(alias)
        val enabled = state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ||
            state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val newState = when (launcherAliasAction(hideLauncherIcon, enabled)) {
            LauncherAliasAction.ENABLE -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            LauncherAliasAction.DISABLE -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            LauncherAliasAction.KEEP -> null
        }
        if (newState != null) {
            packageManager.setComponentEnabledSetting(alias, newState, PackageManager.DONT_KILL_APP)
        }
        true
    }.onFailure {
        Log.e("failed to update launcher icon visibility", it)
    }.getOrDefault(false)
}
