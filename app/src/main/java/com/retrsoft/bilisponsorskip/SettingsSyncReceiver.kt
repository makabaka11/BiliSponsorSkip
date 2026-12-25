package com.retrsoft.bilisponsorskip

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import java.io.File

class SettingsSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            SettingsContract.ACTION_UPDATE_MODULE_SETTINGS -> receiveEmbeddedUpdate(context, intent)
            SettingsContract.ACTION_REQUEST_MODULE_SETTINGS -> sendCurrentSettings(context, intent)
        }
    }

    private fun receiveEmbeddedUpdate(context: Context, intent: Intent) {
        val values = intent.getBundleExtra(SettingsContract.EXTRA_SETTINGS) ?: return
        val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
        SettingsContract.BOOLEAN_SETTING_KEYS.forEach { key ->
            if (values.containsKey(key)) editor.putBoolean(key, values.getBoolean(key))
        }
        SettingsContract.STRING_SETTING_KEYS.forEach { key ->
            if (values.containsKey(key)) editor.putString(key, values.getString(key))
        }
        if (!editor.commit()) {
            Log.e("failed to persist settings received from embedded Bili page")
            return
        }
        LauncherIconController.apply(
            context,
            values.getBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, false),
        )

        SettingsContract.TARGET_PACKAGES.forEach { targetPackage ->
            context.sendBroadcast(
                Intent(SettingsContract.ACTION_UPDATE_SETTINGS)
                    .setPackage(targetPackage)
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    .putExtra(SettingsContract.EXTRA_SETTINGS_SOURCE_PACKAGE, context.packageName)
                    .putExtra(SettingsContract.EXTRA_SETTINGS, values),
            )
        }
        Log.d("embedded Bili settings synchronized to the module and target clients")
    }

    private fun sendCurrentSettings(context: Context, intent: Intent) {
        val targetPackage = intent.getStringExtra(SettingsContract.EXTRA_TARGET_PACKAGE)
            ?.takeIf { it in SettingsContract.TARGET_PACKAGES }
            ?: return
        val standaloneScopeActive = sameApkPath(
            intent.getStringExtra(SettingsContract.EXTRA_LOADED_MODULE_PATH),
            context.applicationInfo.sourceDir,
        )
        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
        val defaults = SettingsSnapshot()
        val snapshot = defaults.copy(
            serverUrl = ServerConnection.resolve(preferences.getString(SettingsContract.KEY_SERVER_URL, defaults.serverUrl).orEmpty()),
            enabled = preferences.getBoolean(SettingsContract.KEY_ENABLED, defaults.enabled),
            notifyFound = preferences.getBoolean(SettingsContract.KEY_NOTIFY_FOUND, defaults.notifyFound),
            notifySkipped = preferences.getBoolean(SettingsContract.KEY_NOTIFY_SKIPPED, defaults.notifySkipped),
            notifyFetchFailure = preferences.getBoolean(
                SettingsContract.KEY_NOTIFY_FETCH_FAILURE,
                defaults.notifyFetchFailure,
            ),
            showTitleLabel = preferences.getBoolean(SettingsContract.KEY_SHOW_TITLE_LABEL, defaults.showTitleLabel),
            thumbnailLabels = preferences.getBoolean(
                SettingsContract.KEY_THUMBNAIL_LABELS,
                defaults.thumbnailLabels,
            ),
            showProgressMarkers = preferences.getBoolean(
                SettingsContract.KEY_SHOW_PROGRESS_MARKERS,
                defaults.showProgressMarkers,
            ),
            skipOnSeek = preferences.getBoolean(SettingsContract.KEY_SKIP_ON_SEEK, defaults.skipOnSeek),
            muteSegments = preferences.getBoolean(SettingsContract.KEY_MUTE_SEGMENTS, defaults.muteSegments),
            minDurationSeconds = preferences.getString(SettingsContract.KEY_MIN_DURATION, "0")
                ?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            showSubmissionButton = preferences.getBoolean(
                SettingsContract.KEY_SHOW_SUBMISSION_BUTTON,
                defaults.showSubmissionButton,
            ),
            hideLauncherIcon = preferences.getBoolean(
                SettingsContract.KEY_HIDE_LAUNCHER_ICON,
                defaults.hideLauncherIcon,
            ),
            cacheEnabled = preferences.getBoolean(SettingsContract.KEY_CACHE_ENABLED, defaults.cacheEnabled),
            cacheEpoch = preferences.getString(SettingsContract.KEY_CACHE_EPOCH, defaults.cacheEpoch)
                .orEmpty().trim().ifBlank { "0" },
            username = preferences.getString(SettingsContract.KEY_USERNAME, defaults.username).orEmpty().trim(),
            userId = preferences.getString(SettingsContract.KEY_USER_ID, defaults.userId).orEmpty().trim(),
            categoryColors = SettingsContract.CATEGORIES.mapNotNull { category ->
                CategoryColors.normalize(preferences.getString(SettingsContract.categoryColorKey(category), ""))
                    ?.let { category to it }
            }.toMap(),
            categoryModes = SettingsContract.CATEGORIES.associateWith { category ->
                val default = SettingsContract.defaultCategoryMode(category)
                CategoryMode.fromPersisted(
                    preferences.getString(SettingsContract.categoryModeKey(category), default.persistedValue),
                    default,
                )
            },
        )
        val values = SettingsContract.settingsBundle(snapshot)
        context.sendBroadcast(
            Intent(SettingsContract.ACTION_UPDATE_SETTINGS)
                .setPackage(targetPackage)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra(SettingsContract.EXTRA_SETTINGS_SOURCE_PACKAGE, context.packageName)
                .putExtra(SettingsContract.EXTRA_STANDALONE_SCOPE_ACTIVE, standaloneScopeActive)
                .putExtra(SettingsContract.EXTRA_SETTINGS, values),
        )
        Log.d(
            "module settings sent to $targetPackage on process startup; " +
                "standaloneScopeActive=$standaloneScopeActive",
        )
    }
}

internal fun sameApkPath(loadedModulePath: String?, installedModulePath: String?): Boolean {
    if (loadedModulePath.isNullOrBlank() || installedModulePath.isNullOrBlank()) return false
    return runCatching {
        File(loadedModulePath).canonicalFile == File(installedModulePath).canonicalFile
    }.getOrDefault(false)
}
