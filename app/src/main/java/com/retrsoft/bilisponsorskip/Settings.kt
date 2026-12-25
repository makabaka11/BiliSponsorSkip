package com.retrsoft.bilisponsorskip

import android.annotation.SuppressLint
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import de.robv.android.xposed.XSharedPreferences

internal data class SettingsSnapshot(
    val serverUrl: String = ServerConnection.DEFAULT_URL,
    val enabled: Boolean = true,
    val notifyFound: Boolean = true,
    val notifySkipped: Boolean = true,
    val notifyFetchFailure: Boolean = false,
    val showTitleLabel: Boolean = true,
    val thumbnailLabels: Boolean = true,
    val showProgressMarkers: Boolean = true,
    val skipOnSeek: Boolean = true,
    val muteSegments: Boolean = true,
    val minDurationSeconds: Int = 0,
    val showSubmissionButton: Boolean = false,
    val hideLauncherIcon: Boolean = false,
    val cacheEnabled: Boolean = true,
    val cacheEpoch: String = "0",
    val username: String = "",
    val userId: String = "",
    val categoryModes: Map<String, CategoryMode> = SettingsContract.DEFAULT_CATEGORY_MODES,
    val categoryColors: Map<String, String> = emptyMap(),
)

internal enum class CategoryMode(val persistedValue: String) {
    DISABLED("disabled"),
    SHOW_OVERLAY("show_overlay"),
    MANUAL_SKIP("manual_skip"),
    AUTO_SKIP("auto_skip");

    companion object {
        fun fromPersisted(value: String?, default: CategoryMode): CategoryMode =
            entries.firstOrNull { it.persistedValue == value } ?: default
    }
}

internal fun SettingsSnapshot.categoryMode(category: String): CategoryMode =
    SettingsContract.normalizeCategoryMode(category, categoryModes[category] ?: CategoryMode.DISABLED)

internal class SettingsRepository(
    private val application: Application,
    val moduleApkPath: String?,
) {
    private val preferences = XSharedPreferences(MODULE_PACKAGE)
    private val mirrorPreferences = application.getSharedPreferences(MIRROR_PREFERENCES, Context.MODE_PRIVATE)

    @Volatile
    var current = SettingsSnapshot()
        private set

    @Volatile
    var onLocalStatsSyncRequested: (() -> Unit)? = null

    @Volatile
    var onSettingsChanged: (() -> Unit)? = null

    @Volatile
    var standaloneModuleScopeConfirmed: Boolean = false
        private set

    fun refresh(): SettingsSnapshot {
        val updated = loadCurrentSettings()
        val changed = updated != current
        current = updated
        if (changed) onSettingsChanged?.invoke()
        return current
    }

    fun updateFromEmbeddedSettings(snapshot: SettingsSnapshot) {
        val persisted = mirrorPreferences.edit()
            .clear()
            .putBoolean(MIRROR_READY, true)
            .putString(SettingsContract.KEY_SERVER_URL, snapshot.serverUrl)
            .putBoolean(SettingsContract.KEY_ENABLED, snapshot.enabled)
            .putBoolean(SettingsContract.KEY_NOTIFY_FOUND, snapshot.notifyFound)
            .putBoolean(SettingsContract.KEY_NOTIFY_SKIPPED, snapshot.notifySkipped)
            .putBoolean(SettingsContract.KEY_NOTIFY_FETCH_FAILURE, snapshot.notifyFetchFailure)
            .putBoolean(SettingsContract.KEY_SHOW_TITLE_LABEL, snapshot.showTitleLabel)
            .putBoolean(SettingsContract.KEY_THUMBNAIL_LABELS, snapshot.thumbnailLabels)
            .putBoolean(SettingsContract.KEY_SHOW_PROGRESS_MARKERS, snapshot.showProgressMarkers)
            .putBoolean(SettingsContract.KEY_SKIP_ON_SEEK, snapshot.skipOnSeek)
            .putBoolean(SettingsContract.KEY_MUTE_SEGMENTS, snapshot.muteSegments)
            .putString(SettingsContract.KEY_MIN_DURATION, snapshot.minDurationSeconds.toString())
            .putBoolean(SettingsContract.KEY_SHOW_SUBMISSION_BUTTON, snapshot.showSubmissionButton)
            .putBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, snapshot.hideLauncherIcon)
            .putBoolean(SettingsContract.KEY_CACHE_ENABLED, snapshot.cacheEnabled)
            .putString(SettingsContract.KEY_CACHE_EPOCH, snapshot.cacheEpoch)
            .putString(SettingsContract.KEY_USERNAME, snapshot.username)
            .putString(SettingsContract.KEY_USER_ID, snapshot.userId)
            .apply {
                SettingsContract.CATEGORIES.forEach { category ->
                    putString(SettingsContract.categoryColorKey(category), snapshot.categoryColors[category].orEmpty())
                    putString(
                        SettingsContract.categoryModeKey(category),
                        snapshot.categoryMode(category).persistedValue,
                    )
                }
            }
            .commit()
        if (!persisted) {
            Log.e("failed to persist embedded settings mirror")
        }
        val changed = current != snapshot
        current = snapshot
        if (changed) onSettingsChanged?.invoke()
        Log.d(
            "embedded settings updated: enabled=${snapshot.enabled}; " +
                "submission=${snapshot.showSubmissionButton}; " +
                "userIdConfigured=${Identity.isValid(snapshot.userId)}",
        )
        application.sendBroadcast(
            Intent(SettingsContract.ACTION_UPDATE_MODULE_SETTINGS)
                .setClassName(
                    SettingsContract.MODULE_PACKAGE,
                    "${SettingsContract.MODULE_PACKAGE}.SettingsSyncReceiver",
                )
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra(SettingsContract.EXTRA_SETTINGS, SettingsContract.settingsBundle(snapshot)),
        )
        onLocalStatsSyncRequested?.invoke()
    }

    init {
        registerMirrorReceiver()
        current = loadCurrentSettings()
        // The host mirror may predate a cache clear or cache disable performed while the host was
        // stopped. XSharedPreferences gives us the newer epoch synchronously so stale entries are
        // invalidated before the first host request, instead of waiting for the async mirror sync.
        val moduleEpoch = runCatching {
            preferences.reload()
            preferences.getString(SettingsContract.KEY_CACHE_EPOCH, null)
        }.getOrNull()
        if (isNewerCacheEpoch(moduleEpoch, current.cacheEpoch)) {
            current = current.copy(
                cacheEpoch = moduleEpoch!!,
                cacheEnabled = preferences.getBoolean(SettingsContract.KEY_CACHE_ENABLED, current.cacheEnabled),
            )
        }
        Log.d(
            "settings initialized: mirror=${mirrorPreferences.getBoolean(MIRROR_READY, false)}; " +
                "submission=${current.showSubmissionButton}; " +
                "userIdConfigured=${Identity.isValid(current.userId)}",
        )
        requestModuleSettings()
    }

    private fun loadCurrentSettings(): SettingsSnapshot = runCatching {
        readFromMirror() ?: readFromLegacyPreferences()
    }.onFailure { Log.e("failed to read module settings; using defaults", it) }
        .getOrDefault(SettingsSnapshot())

    private fun requestModuleSettings() {
        application.sendBroadcast(
            Intent(SettingsContract.ACTION_REQUEST_MODULE_SETTINGS)
                .setClassName(
                    SettingsContract.MODULE_PACKAGE,
                    "${SettingsContract.MODULE_PACKAGE}.SettingsSyncReceiver",
                )
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra(SettingsContract.EXTRA_TARGET_PACKAGE, application.packageName)
                .putExtra(SettingsContract.EXTRA_LOADED_MODULE_PATH, moduleApkPath),
        )
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerMirrorReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != SettingsContract.ACTION_UPDATE_SETTINGS) return
                val values = intent.getBundleExtra(SettingsContract.EXTRA_SETTINGS) ?: return
                if (
                    intent.getStringExtra(SettingsContract.EXTRA_SETTINGS_SOURCE_PACKAGE) ==
                    SettingsContract.MODULE_PACKAGE &&
                    intent.getBooleanExtra(SettingsContract.EXTRA_STANDALONE_SCOPE_ACTIVE, false)
                ) {
                    standaloneModuleScopeConfirmed = true
                }
                val editor = mirrorPreferences.edit().clear().putBoolean(MIRROR_READY, true)
                values.keySet().forEach { key ->
                    when (val value = values.get(key)) {
                        is Boolean -> editor.putBoolean(key, value)
                        is String -> editor.putString(key, value)
                    }
                }
                editor.apply()
                val updated = readFromMirror() ?: SettingsSnapshot()
                val changed = updated != current
                current = updated
                if (changed) onSettingsChanged?.invoke()
                Log.d(
                    "settings mirror updated: submission=${current.showSubmissionButton}; " +
                        "userIdConfigured=${Identity.isValid(current.userId)}",
                )
                onLocalStatsSyncRequested?.invoke()
            }
        }
        val filter = android.content.IntentFilter(SettingsContract.ACTION_UPDATE_SETTINGS)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            application.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            application.registerReceiver(receiver, filter)
        }
    }

    private fun readFromMirror(): SettingsSnapshot? {
        if (!mirrorPreferences.getBoolean(MIRROR_READY, false)) return null
        return snapshot(
            mirrorPreferences::getBoolean,
            { key, default -> mirrorPreferences.getString(key, default) ?: default },
            mirrorPreferences::contains,
        )
    }

    private fun readFromLegacyPreferences(): SettingsSnapshot {
        preferences.reload()
        return snapshot(
            preferences::getBoolean,
            { key, default -> preferences.getString(key, default) ?: default },
            preferences::contains,
        )
    }

    private fun snapshot(
        getBoolean: (String, Boolean) -> Boolean,
        getString: (String, String) -> String,
        contains: (String) -> Boolean,
    ) = SettingsSnapshot(
        serverUrl = ServerConnection.resolve(getString(SettingsContract.KEY_SERVER_URL, ServerConnection.DEFAULT_URL)),
        enabled = getBoolean(SettingsContract.KEY_ENABLED, true),
        notifyFound = getBoolean(SettingsContract.KEY_NOTIFY_FOUND, true),
        notifySkipped = getBoolean(SettingsContract.KEY_NOTIFY_SKIPPED, true),
        notifyFetchFailure = getBoolean(SettingsContract.KEY_NOTIFY_FETCH_FAILURE, false),
        showTitleLabel = getBoolean(SettingsContract.KEY_SHOW_TITLE_LABEL, true),
        thumbnailLabels = getBoolean(SettingsContract.KEY_THUMBNAIL_LABELS, true),
        showProgressMarkers = getBoolean(SettingsContract.KEY_SHOW_PROGRESS_MARKERS, true),
        skipOnSeek = getBoolean(SettingsContract.KEY_SKIP_ON_SEEK, true),
        muteSegments = getBoolean(SettingsContract.KEY_MUTE_SEGMENTS, true),
        minDurationSeconds = getString(SettingsContract.KEY_MIN_DURATION, "0")
            .toIntOrNull()?.coerceAtLeast(0) ?: 0,
        showSubmissionButton = getBoolean(SettingsContract.KEY_SHOW_SUBMISSION_BUTTON, false),
        hideLauncherIcon = getBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, false),
        cacheEnabled = getBoolean(SettingsContract.KEY_CACHE_ENABLED, true),
        cacheEpoch = getString(SettingsContract.KEY_CACHE_EPOCH, "0").trim().ifBlank { "0" },
        username = getString(SettingsContract.KEY_USERNAME, "").trim(),
        userId = getString(SettingsContract.KEY_USER_ID, "").trim(),
        categoryColors = SettingsContract.CATEGORIES.mapNotNull { category ->
            CategoryColors.normalize(getString(SettingsContract.categoryColorKey(category), ""))
                ?.let { category to it }
        }.toMap(),
        categoryModes = SettingsContract.CATEGORIES.associateWith { category ->
            val default = SettingsContract.defaultCategoryMode(category)
            when {
                contains(SettingsContract.categoryModeKey(category)) -> CategoryMode.fromPersisted(
                    getString(SettingsContract.categoryModeKey(category), default.persistedValue),
                    default,
                )
                contains(SettingsContract.categoryKey(category)) -> if (
                    getBoolean(SettingsContract.categoryKey(category), category == "sponsor")
                ) {
                    if (getBoolean(SettingsContract.KEY_AUTO_SKIP, true)) {
                        CategoryMode.AUTO_SKIP
                    } else {
                        CategoryMode.MANUAL_SKIP
                    }
                } else {
                    CategoryMode.DISABLED
                }
                else -> default
            }
        },
    )

    private companion object {
        const val MODULE_PACKAGE = "com.retrsoft.bilisponsorskip"
        const val MIRROR_PREFERENCES = "bili_sponsor_skip_settings"
        const val MIRROR_READY = "mirror_ready"
    }
}

internal object SettingsContract {
    const val MODULE_PACKAGE = "com.retrsoft.bilisponsorskip"
    const val KEY_SERVER_URL = "server_url"
    const val KEY_ENABLED = "enabled"
    const val KEY_AUTO_SKIP = "auto_skip"
    const val KEY_NOTIFY_FOUND = "notify_found"
    const val KEY_NOTIFY_SKIPPED = "notify_skipped"
    const val KEY_NOTIFY_FETCH_FAILURE = "notify_fetch_failure"
    const val KEY_SHOW_TITLE_LABEL = "show_title_label"
    const val KEY_THUMBNAIL_LABELS = "thumbnail_labels"
    const val KEY_SHOW_PROGRESS_MARKERS = "show_progress_markers"
    const val KEY_SKIP_ON_SEEK = "skip_on_seek"
    const val KEY_MUTE_SEGMENTS = "mute_segments"
    const val KEY_MIN_DURATION = "min_duration"
    const val KEY_SHOW_SUBMISSION_BUTTON = "show_submission_button"
    const val KEY_HIDE_LAUNCHER_ICON = "hide_launcher_icon"
    const val KEY_CACHE_ENABLED = "cache_enabled"
    const val KEY_CACHE_EPOCH = "cache_epoch"
    const val KEY_USER_ID = "user_id"
    const val KEY_USERNAME = "username"
    const val ACTION_UPDATE_SETTINGS = "com.retrsoft.bilisponsorskip.UPDATE_SETTINGS"
    const val ACTION_OPEN_SETTINGS = "com.retrsoft.bilisponsorskip.OPEN_SETTINGS"
    const val ACTION_UPDATE_MODULE_SETTINGS = "com.retrsoft.bilisponsorskip.UPDATE_MODULE_SETTINGS"
    const val ACTION_REQUEST_MODULE_SETTINGS = "com.retrsoft.bilisponsorskip.REQUEST_MODULE_SETTINGS"
    const val ACTION_RECORD_LOCAL_SKIP = "com.retrsoft.bilisponsorskip.RECORD_LOCAL_SKIP"
    const val ACTION_REQUEST_CACHE_STATUS = "com.retrsoft.bilisponsorskip.REQUEST_CACHE_STATUS"
    const val ACTION_CACHE_STATUS = "com.retrsoft.bilisponsorskip.CACHE_STATUS"
    const val ACTION_CLEAR_CACHE = "com.retrsoft.bilisponsorskip.CLEAR_CACHE"
    const val ACTION_HOOK_HEALTH_UPDATE = "com.retrsoft.bilisponsorskip.HOOK_HEALTH_UPDATE"
    const val ACTION_REQUEST_HOOK_HEALTH = "com.retrsoft.bilisponsorskip.REQUEST_HOOK_HEALTH"
    const val EXTRA_SETTINGS = "settings"
    const val EXTRA_SETTINGS_SOURCE_PACKAGE = "settings_source_package"
    const val EXTRA_LOADED_MODULE_PATH = "loaded_module_path"
    const val EXTRA_STANDALONE_SCOPE_ACTIVE = "standalone_scope_active"
    const val EXTRA_TARGET_PACKAGE = "target_package"
    const val EXTRA_SAVED_DURATION_MS = "saved_duration_ms"
    const val EXTRA_STATS_PACKAGE = "stats_package"
    const val EXTRA_STATS_PROCESS = "stats_process"
    const val EXTRA_STATS_GENERATION = "stats_generation"
    const val EXTRA_STATS_COUNT = "stats_count"
    const val EXTRA_STATS_SAVED_MS = "stats_saved_ms"
    const val EXTRA_CACHE_REPLY_PACKAGE = "cache_reply_package"
    const val EXTRA_CACHE_HOST_PACKAGE = "cache_host_package"
    const val EXTRA_CACHE_ENABLED = "cache_enabled"
    const val EXTRA_CACHE_ENTRIES = "cache_entries"
    const val EXTRA_CACHE_SIZE_BYTES = "cache_size_bytes"
    const val EXTRA_CACHE_MAX_ENTRIES = "cache_max_entries"
    const val EXTRA_CACHE_MAX_SIZE_BYTES = "cache_max_size_bytes"
    const val EXTRA_CACHE_DAILY_HITS = "cache_daily_hits"
    const val EXTRA_CACHE_DAILY_BYTES_READ = "cache_daily_bytes_read"
    const val EXTRA_HOOK_HEALTH_HOST_PACKAGE = "hook_health_host_package"
    const val EXTRA_HOOK_HEALTH_JSON = "hook_health_json"
    const val EXTRA_HOOK_HEALTH_REPLY_PACKAGE = "hook_health_reply_package"
    const val KEY_LOCAL_SKIP_COUNT = "local_skip_count"
    const val KEY_LOCAL_SAVED_MS = "local_saved_ms"
    const val KEY_LOCAL_STATS_SOURCE_PREFIX = "local_stats_source_v2_"
    const val KEY_HOOK_HEALTH_PREFIX = "hook_health_snapshot_v1_"

    val TARGET_PACKAGES = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.blue",
        "com.bilibili.app.in",
        "tv.danmaku.bilibilihd",
    )

    val CATEGORIES = listOf(
        "sponsor",
        "selfpromo",
        "interaction",
        "intro",
        "outro",
        "preview",
        "filler",
        "padding",
        "music_offtopic",
        "jumpscare",
        "exclusive_access",
        "poi_highlight",
    )

    /** Categories present before the jumpscare category was introduced. */
    val LEGACY_CATEGORIES = setOf(
        "sponsor", "selfpromo", "interaction", "intro", "outro",
        "preview", "filler", "padding", "music_offtopic",
    )

    val DEFAULT_CATEGORY_MODES: Map<String, CategoryMode> = linkedMapOf(
        "sponsor" to CategoryMode.AUTO_SKIP,
        "selfpromo" to CategoryMode.MANUAL_SKIP,
        "interaction" to CategoryMode.MANUAL_SKIP,
        "intro" to CategoryMode.MANUAL_SKIP,
        "outro" to CategoryMode.MANUAL_SKIP,
        "preview" to CategoryMode.SHOW_OVERLAY,
        "filler" to CategoryMode.DISABLED,
        "padding" to CategoryMode.AUTO_SKIP,
        "music_offtopic" to CategoryMode.AUTO_SKIP,
        "jumpscare" to CategoryMode.AUTO_SKIP,
        "exclusive_access" to CategoryMode.SHOW_OVERLAY,
        "poi_highlight" to CategoryMode.MANUAL_SKIP,
    )

    fun categoryKey(category: String) = "category_$category"

    fun categoryModeKey(category: String) = "category_mode_$category"
    fun categoryColorKey(category: String) = "category_color_$category"

    fun defaultCategoryMode(category: String) = DEFAULT_CATEGORY_MODES[category] ?: CategoryMode.DISABLED

    /** Exclusive Access is a whole-video label only; it is either hidden or shown, never skipped. */
    fun normalizeCategoryMode(category: String, mode: CategoryMode): CategoryMode =
        if (category == "exclusive_access") {
            if (mode == CategoryMode.DISABLED) CategoryMode.DISABLED else CategoryMode.SHOW_OVERLAY
        } else {
            mode
        }

    fun allowedCategoryModes(category: String): List<CategoryMode> =
        if (category == "exclusive_access") {
            listOf(CategoryMode.DISABLED, CategoryMode.SHOW_OVERLAY)
        } else {
            CategoryMode.entries
        }

    fun legacyCategoryMode(enabled: Boolean, autoSkip: Boolean): CategoryMode = when {
        !enabled -> CategoryMode.DISABLED
        autoSkip -> CategoryMode.AUTO_SKIP
        else -> CategoryMode.MANUAL_SKIP
    }

    fun settingsBundle(snapshot: SettingsSnapshot) = Bundle().apply {
        putString(KEY_SERVER_URL, snapshot.serverUrl)
        putBoolean(KEY_ENABLED, snapshot.enabled)
        putBoolean(KEY_NOTIFY_FOUND, snapshot.notifyFound)
        putBoolean(KEY_NOTIFY_SKIPPED, snapshot.notifySkipped)
        putBoolean(KEY_NOTIFY_FETCH_FAILURE, snapshot.notifyFetchFailure)
        putBoolean(KEY_SHOW_TITLE_LABEL, snapshot.showTitleLabel)
        putBoolean(KEY_THUMBNAIL_LABELS, snapshot.thumbnailLabels)
        putBoolean(KEY_SHOW_PROGRESS_MARKERS, snapshot.showProgressMarkers)
        putBoolean(KEY_SKIP_ON_SEEK, snapshot.skipOnSeek)
        putBoolean(KEY_MUTE_SEGMENTS, snapshot.muteSegments)
        putString(KEY_MIN_DURATION, snapshot.minDurationSeconds.toString())
        putBoolean(KEY_SHOW_SUBMISSION_BUTTON, snapshot.showSubmissionButton)
        putBoolean(KEY_HIDE_LAUNCHER_ICON, snapshot.hideLauncherIcon)
        putBoolean(KEY_CACHE_ENABLED, snapshot.cacheEnabled)
        putString(KEY_CACHE_EPOCH, snapshot.cacheEpoch)
        putString(KEY_USERNAME, snapshot.username)
        putString(KEY_USER_ID, snapshot.userId)
        CATEGORIES.forEach { category ->
            putString(categoryColorKey(category), CategoryColors.normalize(snapshot.categoryColors[category]).orEmpty())
            putString(categoryModeKey(category), snapshot.categoryMode(category).persistedValue)
        }
    }

    val BOOLEAN_SETTING_KEYS = listOf(
        KEY_ENABLED,
        KEY_NOTIFY_FOUND,
        KEY_NOTIFY_SKIPPED,
        KEY_NOTIFY_FETCH_FAILURE,
        KEY_SHOW_TITLE_LABEL,
        KEY_THUMBNAIL_LABELS,
        KEY_SHOW_PROGRESS_MARKERS,
        KEY_SKIP_ON_SEEK,
        KEY_MUTE_SEGMENTS,
        KEY_SHOW_SUBMISSION_BUTTON,
        KEY_HIDE_LAUNCHER_ICON,
        KEY_CACHE_ENABLED,
    )

    val STRING_SETTING_KEYS: List<String>
        get() = listOf(KEY_SERVER_URL, KEY_MIN_DURATION, KEY_USER_ID, KEY_USERNAME, KEY_CACHE_EPOCH) +
            CATEGORIES.map(::categoryModeKey) + CATEGORIES.map(::categoryColorKey)

    fun sourceStatsKey(source: String, value: String) = "$KEY_LOCAL_STATS_SOURCE_PREFIX${source}_$value"

    fun hookHealthKey(hostPackage: String) = "$KEY_HOOK_HEALTH_PREFIX$hostPackage"
}

internal fun String.categoryLabel(): String = when (this) {
    "sponsor" -> "赞助/恰饭"
    "selfpromo" -> "无偿/自我推广"
    "interaction" -> "三连/互动提醒"
    "intro" -> "过场/开场动画"
    "outro" -> "鸣谢/结束画面"
    "preview" -> "回顾/概要"
    "filler" -> "离题闲聊/玩笑"
    "padding" -> "填充内容/前黑/后黑"
    "music_offtopic" -> "音乐中的非音乐部分"
    "jumpscare" -> "惊吓"
    "exclusive_access" -> "独家访问/抢先体验"
    "poi_highlight" -> "精彩时刻/重点"
    else -> this
}

internal fun categoryModeLabel(category: String, mode: CategoryMode): String =
    if (category == "exclusive_access" && mode == CategoryMode.SHOW_OVERLAY) {
        "显示整片标签"
    } else {
        CATEGORY_BEHAVIOR_LABELS[mode.ordinal]
    }
