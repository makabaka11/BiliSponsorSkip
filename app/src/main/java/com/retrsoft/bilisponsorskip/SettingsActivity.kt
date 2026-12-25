package com.retrsoft.bilisponsorskip

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.Locale

/**
 * Standalone module settings. Every visible control is a native Material 3 component from the
 * Material Components library; the injected in-app menu keeps its separate host-style renderer.
 */
class SettingsActivity : AppCompatActivity() {
    private lateinit var preferences: SharedPreferences
    private lateinit var colors: MaterialSettingsPalette
    private val switches = linkedMapOf<String, MaterialSwitch>()
    private val switchDefaults = mapOf(
        SettingsContract.KEY_ENABLED to true,
        SettingsContract.KEY_NOTIFY_FOUND to true,
        SettingsContract.KEY_NOTIFY_SKIPPED to true,
        SettingsContract.KEY_NOTIFY_FETCH_FAILURE to false,
        SettingsContract.KEY_SHOW_TITLE_LABEL to true,
        SettingsContract.KEY_THUMBNAIL_LABELS to true,
        SettingsContract.KEY_SHOW_PROGRESS_MARKERS to true,
        SettingsContract.KEY_SKIP_ON_SEEK to true,
        SettingsContract.KEY_MUTE_SEGMENTS to true,
        SettingsContract.KEY_SHOW_SUBMISSION_BUTTON to false,
        SettingsContract.KEY_HIDE_LAUNCHER_ICON to false,
        SettingsContract.KEY_CACHE_ENABLED to true,
    )
    private val categorySummaryViews = linkedMapOf<String, TextView>()
    private var updatingUi = false

    private lateinit var hookPercent: TextView
    private lateinit var hookSummary: TextView
    private lateinit var minDurationSummary: TextView
    private lateinit var serverSummary: TextView
    private lateinit var cacheStatsText: TextView
    private lateinit var usernameSummary: TextView
    private lateinit var userIdSummary: TextView
    private lateinit var remoteStatsText: TextView
    private lateinit var localStatsText: TextView
    private lateinit var refreshButton: MaterialButton
    private lateinit var versionSummary: TextView

    @Volatile
    private var userIdGenerationInProgress = false
    @Volatile
    private var remoteLoading = false
    private var cacheClient: CacheStatusBroadcastClient? = null
    private var hookHealthClient: HookHealthBroadcastClient? = null
    private val liveHookSnapshots = linkedMapOf<String, HookHealthSnapshot>()

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        when {
            key.startsWith(SettingsContract.KEY_HOOK_HEALTH_PREFIX) -> refreshHookHealth()
            key == SettingsContract.KEY_LOCAL_SKIP_COUNT ||
                key == SettingsContract.KEY_LOCAL_SAVED_MS -> refreshLocalStats()
            key.startsWith(SettingsContract.KEY_LOCAL_STATS_SOURCE_PREFIX) -> Unit
            else -> {
                pushSettingsToTargets()
                when {
                    key.startsWith("category_color_") || key.startsWith("category_mode_") ->
                        refreshCategorySummaries()
                    key == SettingsContract.KEY_USER_ID -> {
                        refreshUserIdSummary()
                        if (Identity.isValid(preferences.getString(key, "").orEmpty())) loadRemoteStats()
                    }
                    key == SettingsContract.KEY_USERNAME -> refreshUsernameSummary()
                    key == SettingsContract.KEY_SERVER_URL -> refreshServerSummary()
                    key == SettingsContract.KEY_MIN_DURATION -> refreshMinDurationSummary()
                    key == SettingsContract.KEY_HIDE_LAUNCHER_ICON -> {
                        syncSwitch(key)
                        applyLauncherIconVisibility(showFailure = true)
                    }
                    key == SettingsContract.KEY_CACHE_ENABLED -> {
                        syncSwitch(key)
                        if (!preferences.getBoolean(key, true)) clearAllSegmentCaches()
                        refreshCacheStatus()
                    }
                    key in switches.keys -> syncSwitch(key)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        colors = materialSettingsPalette(this)
        preferences = getSharedPreferences("${packageName}_preferences", MODE_PRIVATE)
        migrateCategoryModes()
        migrateServerAddress()
        ensureUserId()
        setContentView(buildScreen())
        applyLauncherIconVisibility()
        refreshLocalStats()
        loadRemoteStats()
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        pushSettingsToTargets()
    }

    override fun onStart() {
        super.onStart()
        val client = CacheStatusBroadcastClient(
            applicationContext,
            SettingsContract.TARGET_PACKAGES,
        ) { stats, pending ->
            if (!::cacheStatsText.isInitialized) return@CacheStatusBroadcastClient
            val enabled = preferences.getBoolean(SettingsContract.KEY_CACHE_ENABLED, true)
            cacheStatsText.text = when {
                !enabled -> "缓存已关闭；片段响应不会保存到缓存"
                pending -> "正在读取缓存状态…"
                else -> stats.summary()
            }
        }.also {
            cacheClient = it
            it.start()
        }
        val healthClient = HookHealthBroadcastClient(applicationContext) { snapshot, raw ->
            if (snapshot.hostPackage !in SettingsContract.TARGET_PACKAGES) return@HookHealthBroadcastClient
            liveHookSnapshots[snapshot.hostPackage] = snapshot
            preferences.edit().putString(SettingsContract.hookHealthKey(snapshot.hostPackage), raw).apply()
            if (snapshot.pending > 0) {
                window.decorView.postDelayed({ hookHealthClient?.request() }, 1_200L)
            }
        }.also {
            hookHealthClient = it
            it.start()
            it.request()
        }
        refreshCacheStatus()
        refreshHookHealth()
    }

    override fun onStop() {
        cacheClient?.stop()
        cacheClient = null
        hookHealthClient?.stop()
        hookHealthClient = null
        liveHookSnapshots.clear()
        super.onStop()
    }

    override fun onDestroy() {
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        super.onDestroy()
    }

    private fun buildScreen(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(colors.surface)
        }
        val toolbar = MaterialToolbar(this).apply {
            title = getString(R.string.settings_title)
            subtitle = "播放器片段跳过、提交与投票"
            setTitleTextAppearance(this@SettingsActivity, com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            elevation = 0f
        }
        ViewCompat.setOnApplyWindowInsetsListener(toolbar) { view, insets ->
            val topInset = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            view.setPadding(view.paddingLeft, topInset, view.paddingRight, view.paddingBottom)
            view.layoutParams = view.layoutParams.apply { height = colorDp(72) + topInset }
            insets
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, colorDp(72)))
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(colorDp(16), colorDp(4), colorDp(16), colorDp(32))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body)
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        buildHookHealthCard(body)
        buildBasicSection(body)
        buildServerSection(body)
        buildCacheSection(body)
        buildSubmissionSection(body)
        buildDataSection(body)
        buildCategorySection(body)
        buildUsageAndAboutSections(body)
        refreshHookHealth()
        refreshCacheStatus()
        return root
    }

    private fun buildHookHealthCard(body: LinearLayout) {
        val card = materialCard(this, colors, clickable = true)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(colorDp(16), colorDp(16), colorDp(12), colorDp(16))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            text = "Hook 率统计"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setTextColor(colors.onSurface)
        })
        hookSummary = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(colors.onSurfaceVariant)
            setPadding(0, colorDp(4), 0, 0)
        }
        texts.addView(hookSummary)
        content.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        hookPercent = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_HeadlineSmall)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(colorDp(10), 0, colorDp(2), 0)
        }
        content.addView(hookPercent)
        content.addView(TextView(this).apply {
            text = "›"
            textSize = 22f
            setTextColor(colors.onSurfaceVariant)
            setPadding(colorDp(8), 0, 0, 0)
        })
        card.addView(content)
        card.setOnClickListener { showMaterialHookHealthDialog(this, currentHookHealthOverview()) }
        body.addMaterialCard(card, 10)
    }

    private fun buildBasicSection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "基本功能"))
        addToggle(body, SettingsContract.KEY_ENABLED, "启用模块功能", "关闭后仅保留 Hook，不请求片段数据", true)
        addToggle(
            body,
            SettingsContract.KEY_HIDE_LAUNCHER_ICON,
            "隐藏桌面图标",
            "隐藏后仍可从哔哩哔哩内的模块设置重新显示",
            false,
        )
        addToggle(body, SettingsContract.KEY_NOTIFY_FOUND, "发现片段时提示", "打开含特殊片段的视频后显示 Toast", true)
        addToggle(body, SettingsContract.KEY_NOTIFY_SKIPPED, "执行跳过或静音后提示", "显示跳过/静音的分类和大致时长", true)
        addToggle(body, SettingsContract.KEY_NOTIFY_FETCH_FAILURE, "请求失败时提示", "片段服务器暂时不可用时显示 Toast", false)
        addToggle(body, SettingsContract.KEY_SHOW_TITLE_LABEL, "在标题前显示片段标签", "按已启用的片段分类显示彩色标签", true)
        addToggle(
            body,
            SettingsContract.KEY_THUMBNAIL_LABELS,
            "在推荐封面显示整片标签",
            "按上游批量查询整片标签，在推荐卡片封面左上角显示分类徽标",
            true,
        )
        addToggle(body, SettingsContract.KEY_SHOW_PROGRESS_MARKERS, "在进度条标记片段", "使用分类颜色标出特殊片段所在区间", true)
        addToggle(body, SettingsContract.KEY_SKIP_ON_SEEK, "快进到片段中间时仍跳过", "对应网页端的“快进到片段中间时仍然跳过”", true)
        addToggle(
            body,
            SettingsContract.KEY_MUTE_SEGMENTS,
            "允许片段静音而不是跳过",
            "处理静音型片段：片段期间将播放器静音并继续播放，离开后恢复原音量；关闭后忽略这类片段",
            true,
        )
        val minDuration = materialSettingRow(this, "最短片段时长", "", colors)
        minDurationSummary = minDuration.summary
        minDuration.card.setOnClickListener { showMinDurationDialog() }
        body.addMaterialCard(minDuration.card)
        refreshMinDurationSummary()
    }

    private fun buildServerSection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "服务器连接"))
        val serverRow = materialSettingRow(this, "服务器连接", "", colors)
        serverSummary = serverRow.summary
        serverRow.card.setOnClickListener {
            showMaterialServerConnectionDialog(this, serverSummary.text.toString()) { url ->
                preferences.edit().putString(SettingsContract.KEY_SERVER_URL, url).apply()
                refreshServerSummary()
                ensureUserId()
                loadRemoteStats()
            }
        }
        body.addMaterialCard(serverRow.card)
        refreshServerSummary()
    }

    private fun buildCacheSection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "缓存管理"))
        addToggle(
            body,
            SettingsContract.KEY_CACHE_ENABLED,
            "启用缓存",
            "启用缓存可以提高视频片段和标签的加载速度。关闭时会清除所有已存储的缓存数据。",
            true,
        )
        val statsCard = materialCard(this, colors)
        cacheStatsText = TextView(this).apply {
            text = "正在读取缓存状态…"
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(colors.onSurfaceVariant)
            setPadding(colorDp(16), colorDp(14), colorDp(16), colorDp(10))
        }
        statsCard.addView(cacheStatsText)
        body.addMaterialCard(statsCard)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val refresh = materialOutlinedButton(this, "刷新缓存统计").apply {
            setOnClickListener {
                cacheClient?.request()
                refreshCacheStatus()
            }
        }
        val clear = materialOutlinedButton(this, "清除所有缓存").apply {
            setTextColor(colors.error)
            setOnClickListener { confirmClearAllCaches() }
        }
        buttons.addView(refresh, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = colorDp(4) })
        buttons.addView(clear, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = colorDp(4) })
        body.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = colorDp(8) })
    }

    private fun buildSubmissionSection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "片段提交与投票"))
        addToggle(
            body,
            SettingsContract.KEY_SHOW_SUBMISSION_BUTTON,
            "显示提交按钮",
            "在视频播放器控制栏显示片段提交与投票入口",
            false,
        )
        val username = materialSettingRow(this, "用户名", "", colors)
        usernameSummary = username.summary
        username.card.setOnClickListener { showUsernameDialog() }
        body.addMaterialCard(username.card)
        refreshUsernameSummary()
        val userId = materialSettingRow(this, "私有用户 ID（高级）", "", colors)
        userIdSummary = userId.summary
        userId.card.setOnClickListener { showUserIdDialog() }
        body.addMaterialCard(userId.card)
        refreshUserIdSummary()
        addInfo(body, "私有用户 ID 默认在本机随机生成；日常只需设置上方的公开用户名。这是提交和投票使用的私有凭据，应像密码一样保密。")
    }

    private fun buildDataSection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "数据展示"))
        val card = materialCard(this, colors)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(colorDp(16), colorDp(14), colorDp(16), colorDp(14))
        }
        remoteStatsText = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            setTextColor(colors.onSurface)
            text = "正在加载您的贡献数据…"
        }
        localStatsText = TextView(this).apply {
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
            setTextColor(colors.onSurface)
            setPadding(0, colorDp(10), 0, 0)
        }
        refreshButton = materialOutlinedButton(this, "刷新数据").apply {
            setOnClickListener {
                requestLocalStatsSync()
                loadRemoteStats()
            }
        }
        content.addView(remoteStatsText)
        content.addView(localStatsText)
        content.addView(refreshButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = colorDp(12) })
        card.addView(content)
        body.addMaterialCard(card)
    }

    private fun buildCategorySection(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "片段分类行为"))
        addInfo(body, "分类行为与颜色。默认行为与原版浏览器插件一致；“手动跳过”会在进入片段时提供跳过按钮，静音型片段对应显示“静音”。")
        SettingsContract.CATEGORIES.forEach { name ->
            val row = materialSettingRow(this, name.categoryLabel(), "", colors)
            categorySummaryViews[name] = row.summary
            row.card.setOnClickListener {
                val mode = SettingsContract.normalizeCategoryMode(name, CategoryMode.fromPersisted(
                    preferences.getString(SettingsContract.categoryModeKey(name), null),
                    SettingsContract.defaultCategoryMode(name),
                ))
                showMaterialCategorySettings(
                    this,
                    name,
                    mode,
                    preferences.getString(SettingsContract.categoryColorKey(name), ""),
                ) { selectedMode, color ->
                    preferences.edit()
                        .putString(SettingsContract.categoryModeKey(name), selectedMode.persistedValue)
                        .putString(SettingsContract.categoryColorKey(name), color.orEmpty())
                        .apply()
                    refreshCategorySummaries()
                }
            }
            body.addMaterialCard(row.card)
        }
        refreshCategorySummaries()
    }

    private fun buildUsageAndAboutSections(body: LinearLayout) {
        body.addView(materialSectionHeader(this, "使用说明"))
        addInfo(body, "修改设置后重新打开视频即可生效。LSPosed 中需启用模块并勾选对应的 B 站客户端。\nHook 率统计在每次宿主进程启动后自动上报；点击顶部卡片可查看逐项结果。")
        body.addView(materialSectionHeader(this, "关于"))
        val version = materialSettingRow(this, "版本", installedVersionName(), colors)
        versionSummary = version.summary
        version.card.setOnClickListener { openLink(UpdateChecker.LATEST_RELEASE_PAGE_URL) }
        body.addMaterialCard(version.card)
        addLinkRow(body, "支持开发者", "给开发者买瓶冰可乐") { showDeveloperSupportDialog() }
        addLinkRow(body, "作者", "github.com/makabaka11") { openLink("https://github.com/makabaka11") }
        addLinkRow(body, "Telegram 频道", "t.me/bilisponsorskip") { openLink("https://t.me/bilisponsorskip") }
        addLinkRow(body, "联系", "ded000@retr0.xyz") { openLink("mailto:ded000@retr0.xyz") }
    }

    private fun addToggle(
        body: LinearLayout,
        key: String,
        title: String,
        summary: String,
        default: Boolean,
    ) {
        val row = materialToggleRow(this, title, summary, preferences.getBoolean(key, default), colors) { checked ->
            if (!updatingUi) {
                updatingUi = true
                preferences.edit().putBoolean(key, checked).apply()
                updatingUi = false
            }
        }
        switches[key] = row.switch
        body.addMaterialCard(row.card)
    }

    private fun addInfo(body: LinearLayout, text: String) {
        val card = materialCard(this, colors)
        card.strokeWidth = 0
        card.setCardBackgroundColor(colors.surfaceVariant)
        card.addView(TextView(this).apply {
            this.text = text
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(colors.onSurfaceVariant)
            setPadding(colorDp(16), colorDp(12), colorDp(16), colorDp(12))
        })
        body.addMaterialCard(card)
    }

    private fun addLinkRow(body: LinearLayout, title: String, summary: String, onClick: () -> Unit) {
        val row = materialSettingRow(this, title, summary, colors)
        row.card.setOnClickListener { onClick() }
        body.addMaterialCard(row.card)
    }

    private fun syncSwitch(key: String) {
        val toggle = switches[key] ?: return
        val value = preferences.getBoolean(key, switchDefaults[key] ?: false)
        if (toggle.isChecked == value) return
        updatingUi = true
        toggle.isChecked = value
        updatingUi = false
    }

    private fun showMinDurationDialog() {
        val labels = arrayOf("不限制", "1 秒", "2 秒", "5 秒", "10 秒")
        val values = arrayOf("0", "1", "2", "5", "10")
        val current = values.indexOf(preferences.getString(SettingsContract.KEY_MIN_DURATION, "0")).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this)
            .setTitle("最短片段时长")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                preferences.edit().putString(SettingsContract.KEY_MIN_DURATION, values[which]).apply()
                refreshMinDurationSummary()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshMinDurationSummary() {
        if (!::minDurationSummary.isInitialized) return
        val seconds = preferences.getString(SettingsContract.KEY_MIN_DURATION, "0").orEmpty().toIntOrNull() ?: 0
        val label = when (seconds) {
            0 -> "不限制"
            else -> "$seconds 秒"
        }
        minDurationSummary.text = "$label；更短的片段不会提示、跳过或静音"
    }

    private fun refreshServerSummary() {
        if (!::serverSummary.isInitialized) return
        serverSummary.text = ServerConnection.resolve(
            preferences.getString(SettingsContract.KEY_SERVER_URL, ServerConnection.DEFAULT_URL).orEmpty(),
        )
    }

    private fun refreshCategorySummaries() {
        SettingsContract.CATEGORIES.forEach { category ->
            val view = categorySummaryViews[category] ?: return@forEach
            val mode = SettingsContract.normalizeCategoryMode(category, CategoryMode.fromPersisted(
                preferences.getString(SettingsContract.categoryModeKey(category), null),
                SettingsContract.defaultCategoryMode(category),
            ))
            val custom = CategoryColors.normalize(preferences.getString(SettingsContract.categoryColorKey(category), ""))
            view.text = "${categoryModeLabel(category, mode)} · ${custom ?: "默认颜色"}；${categorySummary(category)}"
        }
    }

    private fun refreshUsernameSummary() {
        if (!::usernameSummary.isInitialized) return
        usernameSummary.text = preferences.getString(SettingsContract.KEY_USERNAME, "").orEmpty().trim().ifBlank { "未设置" }
    }

    private fun refreshUserIdSummary() {
        if (!::userIdSummary.isInitialized) return
        val value = preferences.getString(SettingsContract.KEY_USER_ID, "").orEmpty()
        userIdSummary.text = when {
            Identity.isValid(value) -> "已设置（${value.take(4)}••••${value.takeLast(4)}），仅用于提交和投票"
            userIdGenerationInProgress -> "正在生成并通过 API 校验…"
            else -> "未设置"
        }
    }

    private fun showUsernameDialog() {
        val layout = TextInputLayout(this).apply { hint = "公开用户名" }
        val input = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = true
            setText(preferences.getString(SettingsContract.KEY_USERNAME, ""))
        }
        layout.addView(input)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(colorDp(20), colorDp(4), colorDp(20), 0)
            addView(TextView(this@SettingsActivity).apply {
                text = "该名称会绑定到本机的私有用户 ID，并显示在空降助手的用户信息中。"
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(colors.onSurfaceVariant)
                setPadding(0, 0, 0, colorDp(12))
            })
            addView(layout)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("设置公开用户名")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text?.toString()?.trim().orEmpty()
                when {
                    value.isBlank() -> layout.error = "用户名不能为空"
                    value == preferences.getString(SettingsContract.KEY_USERNAME, "").orEmpty().trim() -> dialog.dismiss()
                    else -> updateUsername(value) { dialog.dismiss() }
                }
            }
        }
        dialog.show()
    }

    private fun updateUsername(value: String, onSuccess: () -> Unit) {
        val userId = preferences.getString(SettingsContract.KEY_USER_ID, "").orEmpty()
        if (!Identity.isValid(userId)) {
            toast("私有用户 ID 尚未就绪")
            return
        }
        Thread({
            val result = SponsorBlockClient { currentServerUrl() }.setUsername(userId, value)
            runOnUiThread {
                if (result.successful) {
                    preferences.edit().putString(SettingsContract.KEY_USERNAME, value).apply()
                    refreshUsernameSummary()
                    toast("用户名已更新")
                    onSuccess()
                } else {
                    toast("用户名更新失败：${result.message.replace('\n', ' ').take(100)}", Toast.LENGTH_LONG)
                }
            }
        }, "BiliSponsorSkip-username").apply { isDaemon = true }.start()
    }

    private fun showUserIdDialog() {
        val layout = TextInputLayout(this).apply { hint = "至少 32 位私有用户 ID" }
        val input = TextInputEditText(layout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            isSingleLine = true
            setText(preferences.getString(SettingsContract.KEY_USER_ID, ""))
        }
        layout.addView(input)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(colorDp(20), colorDp(4), colorDp(20), 0)
            addView(TextView(this@SettingsActivity).apply {
                text = "这是提交和投票使用的私有凭据，应像密码一样保密。至少 32 位，请勿填写用户名、账号或手机号。"
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(colors.onSurfaceVariant)
                setPadding(0, 0, 0, colorDp(12))
            })
            addView(layout)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("导入或更换私有用户 ID")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text?.toString()?.trim().orEmpty()
                if (!Identity.isValid(value)) {
                    layout.error = "私有用户 ID 至少需要 32 位"
                } else {
                    preferences.edit().putString(SettingsContract.KEY_USER_ID, value).apply()
                    refreshUserIdSummary()
                    loadRemoteStats()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun refreshLocalStats() {
        if (!::localStatsText.isInitialized) return
        val count = preferences.getLong(SettingsContract.KEY_LOCAL_SKIP_COUNT, 0L).coerceAtLeast(0L)
        val minutes = preferences.getLong(SettingsContract.KEY_LOCAL_SAVED_MS, 0L).coerceAtLeast(0L) / 60_000.0
        localStatsText.text = localStatsSummary(count, minutes)
    }

    private fun loadRemoteStats() {
        if (!::remoteStatsText.isInitialized || remoteLoading) return
        val userId = preferences.getString(SettingsContract.KEY_USER_ID, "").orEmpty()
        if (!Identity.isValid(userId)) {
            remoteStatsText.text = "私有用户 ID 尚未就绪，暂时无法获取贡献数据"
            return
        }
        remoteLoading = true
        refreshButton.isEnabled = false
        refreshButton.text = "刷新中…"
        remoteStatsText.text = "正在加载您的贡献数据…"
        Thread({
            val result = SponsorBlockClient { currentServerUrl() }.getUserContributionStats(userId)
            runOnUiThread {
                remoteLoading = false
                if (isDestroyed || !::refreshButton.isInitialized || !::remoteStatsText.isInitialized) return@runOnUiThread
                refreshButton.isEnabled = true
                refreshButton.text = "刷新数据"
                remoteStatsText.text = when (result) {
                    is SponsorBlockClient.UserStatsResult.Success ->
                        contributionStatsSummary(result.stats.viewCount, result.stats.minutesSaved)
                    is SponsorBlockClient.UserStatsResult.Failure ->
                        "贡献数据暂时无法获取（${result.message.take(80)}）"
                }
            }
        }, "BiliSponsorSkip-user-stats").apply { isDaemon = true }.start()
    }

    private fun formatMinutes(value: Double): String {
        val formatted = String.format(Locale.US, "%.2f", value.coerceAtLeast(0.0))
        return formatted.trimEnd('0').trimEnd('.')
    }

    private fun contributionStatsSummary(count: Long, minutes: Double): CharSequence {
        val countText = count.toString()
        val minutesText = formatMinutes(minutes)
        return boldValues("您为大家节省了 $countText 片段的数据（$minutesText 分钟的生命）", countText, minutesText)
    }

    private fun localStatsSummary(count: Long, minutes: Double): CharSequence {
        val countText = count.toString()
        val minutesText = formatMinutes(minutes)
        return boldValues("您已跳过 $countText 片段（$minutesText 分钟）", countText, minutesText)
    }

    private fun boldValues(text: String, vararg values: String): CharSequence {
        val result = SpannableString(text)
        var searchFrom = 0
        values.forEach { value ->
            val start = text.indexOf(value, searchFrom)
            if (start >= 0) {
                result.setSpan(StyleSpan(Typeface.BOLD), start, start + value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                searchFrom = start + value.length
            }
        }
        return result
    }

    private fun refreshHookHealth() {
        if (!::hookPercent.isInitialized || !::hookSummary.isInitialized) return
        val overview = currentHookHealthOverview()
        hookPercent.text = if (overview.hasData) "${overview.percent}%" else "--"
        hookPercent.setTextColor(
            when {
                !overview.hasData -> colors.onSurfaceVariant
                overview.fullyHealthy -> colors.primary
                overview.failed > 0 -> colors.error
                else -> colors.onSurfaceVariant
            },
        )
        hookSummary.text = overview.summary()
    }

    private fun currentHookHealthOverview(): HookHealthOverview {
        val persisted = hookHealthOverviewFromPreferences({ key -> preferences.getString(key, null) })
            .snapshots.associateBy { it.hostPackage }
        return HookHealthOverview(
            SettingsContract.TARGET_PACKAGES.mapNotNull { host ->
                liveHookSnapshots[host] ?: persisted[host]
            },
        )
    }

    private fun refreshCacheStatus() {
        if (!::cacheStatsText.isInitialized) return
        if (!preferences.getBoolean(SettingsContract.KEY_CACHE_ENABLED, true)) {
            cacheStatsText.text = "缓存已关闭；片段响应不会保存到缓存"
            return
        }
        val client = cacheClient
        if (client == null) {
            cacheStatsText.text = "正在启动缓存状态监听…"
            return
        }
        cacheStatsText.text = "正在读取缓存状态…"
        client.request()
    }

    private fun confirmClearAllCaches() {
        MaterialAlertDialogBuilder(this)
            .setTitle("清除所有缓存")
            .setMessage("确定要清除所有片段响应缓存吗？此操作不可撤销。正在运行的客户端会立即清除，其他客户端在下次启动时清除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ ->
                clearAllSegmentCaches()
                cacheStatsText.text = "正在清除缓存…"
                cacheClient?.clear()
                toast("已清除片段响应缓存")
            }
            .show()
    }

    private fun clearAllSegmentCaches() {
        val current = preferences.getString(SettingsContract.KEY_CACHE_EPOCH, "0").orEmpty()
        preferences.edit().putString(SettingsContract.KEY_CACHE_EPOCH, nextCacheEpoch(current)).apply()
    }

    private fun showDeveloperSupportDialog() {
        val image = ImageView(this).apply {
            setImageResource(R.drawable.developer_donation_qr)
            adjustViewBounds = true
            maxHeight = (resources.displayMetrics.heightPixels * 0.65f).toInt()
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "开发者赞赏码"
        }
        val container = android.widget.FrameLayout(this).apply {
            setPadding(colorDp(16), 0, colorDp(16), 0)
            addView(image, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("支持开发者")
            .setView(container)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun openLink(uri: String) {
        runCatching {
            val action = if (uri.startsWith("mailto:")) Intent.ACTION_SENDTO else Intent.ACTION_VIEW
            startActivity(Intent(action, Uri.parse(uri)))
        }.onFailure { toast("无法打开链接") }
    }

    private fun installedVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "未知"

    private fun ensureUserId() {
        if (
            Identity.isValid(preferences.getString(SettingsContract.KEY_USER_ID, "").orEmpty()) ||
            userIdGenerationInProgress
        ) return
        userIdGenerationInProgress = true
        Thread({
            val client = SponsorBlockClient { currentServerUrl() }
            var failureMessage: String? = null
            var cleanUserId: String? = null
            for (attempt in 1..MAX_USER_ID_GENERATION_ATTEMPTS) {
                val candidate = Identity.generate()
                when (val result = client.getUserContributionStats(candidate)) {
                    is SponsorBlockClient.UserStatsResult.Success -> {
                        if (result.stats.viewCount == 0L && result.stats.minutesSaved == 0.0) {
                            cleanUserId = candidate
                            break
                        }
                        Log.d("generated user ID was already in use; attempt=$attempt")
                    }
                    is SponsorBlockClient.UserStatsResult.Failure -> {
                        failureMessage = result.message
                        break
                    }
                }
            }
            runOnUiThread {
                userIdGenerationInProgress = false
                if (cleanUserId != null && !Identity.isValid(preferences.getString(SettingsContract.KEY_USER_ID, "").orEmpty())) {
                    preferences.edit().putString(SettingsContract.KEY_USER_ID, cleanUserId).apply()
                    refreshUserIdSummary()
                    toast("已生成并确认全新的私有用户 ID")
                    if (::remoteStatsText.isInitialized) loadRemoteStats()
                } else if (cleanUserId == null) {
                    refreshUserIdSummary()
                    val reason = failureMessage?.replace('\n', ' ')?.take(80) ?: "多次生成的 ID 均已有数据"
                    toast("私有用户 ID 校验失败：$reason", Toast.LENGTH_LONG)
                }
            }
        }, "BiliSponsorSkip-user-id").apply { isDaemon = true }.start()
    }

    private fun currentServerUrl(): String = ServerConnection.resolve(
        preferences.getString(SettingsContract.KEY_SERVER_URL, ServerConnection.DEFAULT_URL).orEmpty(),
    )

    private fun requestLocalStatsSync() {
        pushSettingsToTargets()
        window.decorView.postDelayed({ refreshLocalStats() }, 500L)
    }

    private fun pushSettingsToTargets() {
        val values = settingsBundle()
        SettingsContract.TARGET_PACKAGES.forEach { targetPackage ->
            runCatching {
                sendBroadcast(
                    Intent(SettingsContract.ACTION_UPDATE_SETTINGS)
                        .setPackage(targetPackage)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        .putExtra(SettingsContract.EXTRA_SETTINGS_SOURCE_PACKAGE, packageName)
                        .putExtra(SettingsContract.EXTRA_SETTINGS, values),
                )
            }.onFailure { Log.e("failed to push settings to $targetPackage", it) }
        }
    }

    private fun settingsBundle(): Bundle = Bundle().apply {
        putString(SettingsContract.KEY_SERVER_URL, currentServerUrl())
        putBoolean(SettingsContract.KEY_ENABLED, preferences.getBoolean(SettingsContract.KEY_ENABLED, true))
        putBoolean(SettingsContract.KEY_NOTIFY_FOUND, preferences.getBoolean(SettingsContract.KEY_NOTIFY_FOUND, true))
        putBoolean(SettingsContract.KEY_NOTIFY_SKIPPED, preferences.getBoolean(SettingsContract.KEY_NOTIFY_SKIPPED, true))
        putBoolean(SettingsContract.KEY_NOTIFY_FETCH_FAILURE, preferences.getBoolean(SettingsContract.KEY_NOTIFY_FETCH_FAILURE, false))
        putBoolean(SettingsContract.KEY_SHOW_TITLE_LABEL, preferences.getBoolean(SettingsContract.KEY_SHOW_TITLE_LABEL, true))
        putBoolean(SettingsContract.KEY_THUMBNAIL_LABELS, preferences.getBoolean(SettingsContract.KEY_THUMBNAIL_LABELS, true))
        putBoolean(SettingsContract.KEY_SHOW_PROGRESS_MARKERS, preferences.getBoolean(SettingsContract.KEY_SHOW_PROGRESS_MARKERS, true))
        putBoolean(SettingsContract.KEY_SKIP_ON_SEEK, preferences.getBoolean(SettingsContract.KEY_SKIP_ON_SEEK, true))
        putBoolean(SettingsContract.KEY_MUTE_SEGMENTS, preferences.getBoolean(SettingsContract.KEY_MUTE_SEGMENTS, true))
        putString(SettingsContract.KEY_MIN_DURATION, preferences.getString(SettingsContract.KEY_MIN_DURATION, "0"))
        putBoolean(SettingsContract.KEY_SHOW_SUBMISSION_BUTTON, preferences.getBoolean(SettingsContract.KEY_SHOW_SUBMISSION_BUTTON, false))
        putBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, preferences.getBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, false))
        putBoolean(SettingsContract.KEY_CACHE_ENABLED, preferences.getBoolean(SettingsContract.KEY_CACHE_ENABLED, true))
        putString(SettingsContract.KEY_CACHE_EPOCH, preferences.getString(SettingsContract.KEY_CACHE_EPOCH, "0").orEmpty().ifBlank { "0" })
        putString(SettingsContract.KEY_USER_ID, preferences.getString(SettingsContract.KEY_USER_ID, ""))
        putString(SettingsContract.KEY_USERNAME, preferences.getString(SettingsContract.KEY_USERNAME, ""))
        SettingsContract.CATEGORIES.forEach { category ->
            putString(
                SettingsContract.categoryColorKey(category),
                CategoryColors.normalize(preferences.getString(SettingsContract.categoryColorKey(category), "")).orEmpty(),
            )
            val default = SettingsContract.defaultCategoryMode(category)
            putString(
                SettingsContract.categoryModeKey(category),
                CategoryMode.fromPersisted(
                    preferences.getString(SettingsContract.categoryModeKey(category), default.persistedValue),
                    default,
                ).persistedValue,
            )
        }
    }

    private fun applyLauncherIconVisibility(showFailure: Boolean = false) {
        val hidden = preferences.getBoolean(SettingsContract.KEY_HIDE_LAUNCHER_ICON, false)
        if (!LauncherIconController.apply(this, hidden) && showFailure) {
            toast("桌面图标状态更新失败，请重试", Toast.LENGTH_LONG)
        }
    }

    private fun migrateServerAddress() {
        val stored = preferences.getString(SettingsContract.KEY_SERVER_URL, null) ?: return
        if (!ServerConnection.isRetiredPreset(stored)) return
        preferences.edit().putString(SettingsContract.KEY_SERVER_URL, ServerConnection.DEFAULT_URL).apply()
        Log.d("migrated retired server preset to ${ServerConnection.DEFAULT_URL}")
    }

    private fun migrateCategoryModes() {
        val missing = SettingsContract.CATEGORIES.filterNot {
            preferences.contains(SettingsContract.categoryModeKey(it))
        }
        if (missing.isEmpty()) return
        val hasLegacySettings = preferences.contains(SettingsContract.KEY_AUTO_SKIP) ||
            SettingsContract.CATEGORIES.any { preferences.contains(SettingsContract.categoryKey(it)) }
        val legacyAutoSkip = preferences.getBoolean(SettingsContract.KEY_AUTO_SKIP, true)
        val editor = preferences.edit()
        missing.forEach { category ->
            val mode = if (hasLegacySettings && category in SettingsContract.LEGACY_CATEGORIES) {
                val enabled = preferences.getBoolean(SettingsContract.categoryKey(category), category == "sponsor")
                SettingsContract.legacyCategoryMode(enabled, legacyAutoSkip)
            } else {
                SettingsContract.defaultCategoryMode(category)
            }
            editor.putString(SettingsContract.categoryModeKey(category), mode.persistedValue)
        }
        editor.apply()
    }

    private fun categorySummary(category: String): String = when (category) {
        "sponsor" -> "付费推广、推荐和直接广告"
        "selfpromo" -> "捐赠、会员、周边或无偿推广"
        "interaction" -> "点赞、投币、关注等提醒"
        "intro" -> "没有实际内容的过场或开场动画"
        "outro" -> "没有实际内容的致谢或片尾画面"
        "preview" -> "回顾、概要或稍后内容的预告"
        "filler" -> "对理解主题非必需的离题内容"
        "padding" -> "黑屏或与主体无关的填充画面"
        "music_offtopic" -> "音乐视频中的非音乐部分"
        "jumpscare" -> "突发大音量、跳脸、恐怖音效及意外惊吓"
        "exclusive_access" -> "整片标签，仅标记整个视频；适用于免费或获补贴的产品、服务或场地"
        "poi_highlight" -> "多数人寻找的空降时间，例如“封面在 12:34”"
        else -> category
    }

    private fun toast(value: String, duration: Int = Toast.LENGTH_SHORT) = Toast.makeText(this, value, duration).show()

    private companion object {
        const val MAX_USER_ID_GENERATION_ATTEMPTS = 5
    }
}
