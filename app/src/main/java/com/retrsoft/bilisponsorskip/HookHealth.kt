package com.retrsoft.bilisponsorskip

import android.app.Application
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

internal enum class HookHealthStatus {
    PENDING,
    PASSED,
    FAILED,
}

internal val HookHealthStatus.symbol: String
    get() = when (this) {
        HookHealthStatus.PENDING -> "…"
        HookHealthStatus.PASSED -> "✓"
        HookHealthStatus.FAILED -> "✗"
    }

internal val HookHealthStatus.label: String
    get() = when (this) {
        HookHealthStatus.PENDING -> "检查中"
        HookHealthStatus.PASSED -> "已通过"
        HookHealthStatus.FAILED -> "失败"
    }

internal enum class HookHealthGroup(val title: String) {
    FRAMEWORK("基础框架"),
    PLAYER("播放器与片段控制"),
    IDENTITY("视频身份识别"),
    UI("界面与设置"),
}

internal data class HookHealthDefinition(
    val id: String,
    val group: HookHealthGroup,
    val title: String,
    val description: String,
)

internal object HookHealthItem {
    const val MODULE_INIT = "module_init"
    const val LIFECYCLE_HOOKS = "lifecycle_hooks"
    const val PLAYER_RESOLVE = "player_resolve"
    const val PLAYER_PROGRESS_HOOK = "player_progress_hook"
    const val SEEK_CONTROL = "seek_control"
    const val MUTE_CONTROL = "mute_control"
    const val PLAYER_NOTICE_BRIDGE = "player_notice_bridge"
    const val IDENTITY_PLAYER_UNITE = "identity_player_unite"
    const val IDENTITY_DETAIL_PAGES = "identity_detail_pages"
    const val IDENTITY_STORY = "identity_story"
    const val SETTINGS_ENTRY_HOOK = "settings_entry_hook"
    const val TITLE_TEXT_HOOK = "title_text_hook"
}

internal object HookHealthCatalog {
    val definitions: List<HookHealthDefinition> = listOf(
        HookHealthDefinition(
            HookHealthItem.MODULE_INIT,
            HookHealthGroup.FRAMEWORK,
            "模块加载与初始化",
            "Xposed 入口完成初始化，并调度播放器、界面与系统 Hook",
        ),
        HookHealthDefinition(
            HookHealthItem.LIFECYCLE_HOOKS,
            HookHealthGroup.FRAMEWORK,
            "应用与 Activity 生命周期 Hook",
            "拦截应用创建、Activity 恢复/暂停/销毁以同步播放器页面状态",
        ),
        HookHealthDefinition(
            HookHealthItem.PLAYER_RESOLVE,
            HookHealthGroup.PLAYER,
            "播放器方法定位",
            "定位播放器状态、播放进度、总时长和原生 seek 方法",
        ),
        HookHealthDefinition(
            HookHealthItem.PLAYER_PROGRESS_HOOK,
            HookHealthGroup.PLAYER,
            "播放进度 Hook",
            "监听播放器进度回调并建立 500ms 轮询兜底",
        ),
        HookHealthDefinition(
            HookHealthItem.SEEK_CONTROL,
            HookHealthGroup.PLAYER,
            "原生 seek 跳转控制",
            "自动跳过片段时调用宿主播放器的原生跳转方法",
        ),
        HookHealthDefinition(
            HookHealthItem.MUTE_CONTROL,
            HookHealthGroup.PLAYER,
            "静音片段音量接口",
            "保存并恢复左右声道音量，用于播放 actionType=mute 的片段",
        ),
        HookHealthDefinition(
            HookHealthItem.PLAYER_NOTICE_BRIDGE,
            HookHealthGroup.PLAYER,
            "播放器交互通知 Hook",
            "捕获宿主 ToastService，显示手动跳过/静音和片段写入气泡",
        ),
        HookHealthDefinition(
            HookHealthItem.IDENTITY_PLAYER_UNITE,
            HookHealthGroup.IDENTITY,
            "PlayerMoss 请求/响应 Hook",
            "从播放接口请求与响应中识别当前 BVID 和 CID",
        ),
        HookHealthDefinition(
            HookHealthItem.IDENTITY_DETAIL_PAGES,
            HookHealthGroup.IDENTITY,
            "详情页与分P身份 Hook",
            "旧版详情回调、分P切换或播放源 Hook 中任一可用即可",
        ),
        HookHealthDefinition(
            HookHealthItem.IDENTITY_STORY,
            HookHealthGroup.IDENTITY,
            "短视频 Story 生命周期 Hook",
            "跟随 Story 标题控件的绑定、开始和停止，防止相邻预加载串台",
        ),
        HookHealthDefinition(
            HookHealthItem.SETTINGS_ENTRY_HOOK,
            HookHealthGroup.UI,
            "B 站设置页入口 Hook",
            "在宿主设置页顶部注入“哔哩空降助手”入口",
        ),
        HookHealthDefinition(
            HookHealthItem.TITLE_TEXT_HOOK,
            HookHealthGroup.UI,
            "可展开标题文本 Hook",
            "接管宿主可展开标题的 setText，保持标题标签与原文同步",
        ),
    )

    private val byId = definitions.associateBy(HookHealthDefinition::id)

    fun definition(id: String): HookHealthDefinition? = byId[id]
}

internal data class HookHealthItemState(
    val definition: HookHealthDefinition,
    val status: HookHealthStatus,
    val detail: String?,
)

internal data class HookHealthSnapshot(
    val hostPackage: String,
    val hostVersionName: String,
    val hostVersionCode: Long,
    val updatedAt: Long,
    val items: List<HookHealthItemState>,
) {
    val total: Int get() = items.size
    val passed: Int get() = items.count { it.status == HookHealthStatus.PASSED }
    val failed: Int get() = items.count { it.status == HookHealthStatus.FAILED }
    val pending: Int get() = items.count { it.status == HookHealthStatus.PENDING }

    /** Integer floor, so 100% is reserved for a snapshot where every check passed. */
    val percent: Int get() = if (total == 0) 0 else if (passed == total) 100 else passed * 100 / total
    val fullyHealthy: Boolean get() = total > 0 && passed == total

    fun itemsIn(group: HookHealthGroup): List<HookHealthItemState> = items.filter { it.definition.group == group }

    fun toJson(): String = JSONObject().apply {
        put(FIELD_SCHEMA, SCHEMA)
        put(FIELD_HOST_PACKAGE, hostPackage)
        put(FIELD_HOST_VERSION_NAME, hostVersionName)
        put(FIELD_HOST_VERSION_CODE, hostVersionCode)
        put(FIELD_UPDATED_AT, updatedAt)
        put(FIELD_ITEMS, JSONArray().apply {
            items.forEach { item ->
                put(JSONObject().apply {
                    put(FIELD_ID, item.definition.id)
                    put(FIELD_STATUS, item.status.name)
                    item.detail?.let { put(FIELD_DETAIL, it) }
                })
            }
        })
    }.toString()

    companion object {
        private const val SCHEMA = 1
        private const val FIELD_SCHEMA = "schema"
        private const val FIELD_HOST_PACKAGE = "hostPackage"
        private const val FIELD_HOST_VERSION_NAME = "hostVersionName"
        private const val FIELD_HOST_VERSION_CODE = "hostVersionCode"
        private const val FIELD_UPDATED_AT = "updatedAt"
        private const val FIELD_ITEMS = "items"
        private const val FIELD_ID = "id"
        private const val FIELD_STATUS = "status"
        private const val FIELD_DETAIL = "detail"
        private const val MAX_DETAIL_LENGTH = 240

        fun fromJson(raw: String?): HookHealthSnapshot? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val root = JSONObject(raw)
                if (root.optInt(FIELD_SCHEMA) != SCHEMA) return null
                val hostPackage = root.optString(FIELD_HOST_PACKAGE)
                if (hostPackage.isBlank()) return null
                val stored = root.optJSONArray(FIELD_ITEMS) ?: JSONArray()
                val states = HashMap<String, Pair<HookHealthStatus, String?>>()
                for (index in 0 until stored.length()) {
                    val entry = stored.optJSONObject(index) ?: continue
                    val id = entry.optString(FIELD_ID)
                    if (HookHealthCatalog.definition(id) == null) continue
                    val status = runCatching {
                        HookHealthStatus.valueOf(entry.optString(FIELD_STATUS))
                    }.getOrDefault(HookHealthStatus.FAILED)
                    val detail = entry.optString(FIELD_DETAIL).takeIf { it.isNotBlank() }?.take(MAX_DETAIL_LENGTH)
                    states[id] = status to detail
                }
                HookHealthSnapshot(
                    hostPackage = hostPackage,
                    hostVersionName = root.optString(FIELD_HOST_VERSION_NAME).take(MAX_VERSION_LENGTH),
                    hostVersionCode = root.optLong(FIELD_HOST_VERSION_CODE).coerceAtLeast(0L),
                    updatedAt = root.optLong(FIELD_UPDATED_AT).coerceAtLeast(0L),
                    items = HookHealthCatalog.definitions.map { definition ->
                        val state = states[definition.id]
                        HookHealthItemState(
                            definition,
                            state?.first ?: HookHealthStatus.PENDING,
                            state?.second,
                        )
                    },
                )
            }.getOrNull()
        }

        private const val MAX_VERSION_LENGTH = 80
    }
}

internal class HookHealthTracker(
    private val hostPackage: String,
    private var hostVersionName: String = "未知版本",
    private var hostVersionCode: Long = 0L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val states = LinkedHashMap<String, Pair<HookHealthStatus, String?>>().apply {
        HookHealthCatalog.definitions.forEach { put(it.id, HookHealthStatus.PENDING to null) }
    }
    private val listeners = CopyOnWriteArrayList<(HookHealthSnapshot) -> Unit>()

    fun updateHostInfo(versionName: String, versionCode: Long) {
        val snapshot: HookHealthSnapshot
        synchronized(lock) {
            hostVersionName = versionName.ifBlank { "未知版本" }
            hostVersionCode = versionCode
            snapshot = buildSnapshot()
        }
        listeners.forEach { runCatching { it(snapshot) } }
    }

    fun markPassed(id: String, detail: String? = null) = update(id, HookHealthStatus.PASSED, detail)

    fun markFailed(id: String, detail: String? = null) = update(id, HookHealthStatus.FAILED, detail)

    fun report(id: String, passed: Boolean, detail: String? = null) =
        update(id, if (passed) HookHealthStatus.PASSED else HookHealthStatus.FAILED, detail)

    fun failPending(reason: String) {
        val snapshot: HookHealthSnapshot
        synchronized(lock) {
            states.forEach { (id, state) ->
                if (state.first == HookHealthStatus.PENDING) {
                    states[id] = HookHealthStatus.FAILED to reason.take(MAX_DETAIL_LENGTH)
                }
            }
            snapshot = buildSnapshot()
        }
        listeners.forEach { runCatching { it(snapshot) } }
    }

    fun snapshot(): HookHealthSnapshot = synchronized(lock) { buildSnapshot() }

    fun addListener(listener: (HookHealthSnapshot) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (HookHealthSnapshot) -> Unit) {
        listeners -= listener
    }

    private fun update(id: String, status: HookHealthStatus, detail: String?) {
        val snapshot: HookHealthSnapshot
        synchronized(lock) {
            if (!states.containsKey(id)) return
            states[id] = status to normalizeDetail(detail)
            snapshot = buildSnapshot()
        }
        listeners.forEach { runCatching { it(snapshot) } }
    }

    private fun buildSnapshot() = HookHealthSnapshot(
        hostPackage = hostPackage,
        hostVersionName = hostVersionName,
        hostVersionCode = hostVersionCode,
        updatedAt = clock(),
        items = HookHealthCatalog.definitions.map { definition ->
            val state = states.getValue(definition.id)
            HookHealthItemState(definition, state.first, state.second)
        },
    )

    private fun normalizeDetail(detail: String?): String? =
        detail?.replace('\n', ' ')?.replace('\r', ' ')?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_DETAIL_LENGTH)

    private companion object {
        const val MAX_DETAIL_LENGTH = 240
    }
}

/** Process-wide tracker for the currently hooked host. Null in the standalone settings process. */
internal object HookHealthRuntime {
    @Volatile
    private var tracker: HookHealthTracker? = null

    fun install(value: HookHealthTracker) {
        tracker = value
    }

    fun current(): HookHealthTracker? = tracker

    fun report(id: String, passed: Boolean, detail: String? = null) {
        tracker?.report(id, passed, detail)
    }

    fun fail(id: String, detail: String?) {
        tracker?.markFailed(id, detail)
    }
}

/** Keeps the standalone module app informed while the hooked host stays in another process. */
internal class HookHealthPublisher(
    private val application: Application,
    private val tracker: HookHealthTracker,
) {
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val listener: (HookHealthSnapshot) -> Unit = { snapshot -> publish(snapshot) }

    fun start() {
        tracker.addListener(listener)
        val current = tracker.snapshot()
        Log.d(
            "hook health publisher started: ${current.passed}/${current.total} passed; " +
                "pending=${current.items.filter { it.status == HookHealthStatus.PENDING }.joinToString { it.definition.id }}",
        )
        if (current.pending == 0) publish(current)
    }

    private fun publish(snapshot: HookHealthSnapshot) {
        // Hooks are installed synchronously and on a short-lived background thread. Publishing
        // only the settled snapshot avoids waking a stopped module process with several partial
        // broadcasts in quick succession (some of which Android may coalesce or drop).
        if (snapshot.pending > 0) {
            Log.d(
                "hook health waiting: passed=${snapshot.passed}; failed=${snapshot.failed}; " +
                    "pending=${snapshot.items.filter { it.status == HookHealthStatus.PENDING }.joinToString { it.definition.id }}",
            )
            return
        }
        if (snapshot.hostPackage != application.packageName) return
        Log.d("hook health final snapshot: ${snapshot.percent}% (${snapshot.passed}/${snapshot.total}); failed=${snapshot.failed}")
        // The last check runs on the DexKit worker. Deliver from the main thread while the host is
        // still in callApplicationOnCreate; background-thread broadcasts at this stage can be
        // discarded before the module process is brought out of cache.
        mainHandler.post { deliver(snapshot, replyPackage = null) }
    }

    /** Answers a live settings query even when the module app was recently force-stopped. */
    fun publishTo(replyPackage: String) {
        if (replyPackage != SettingsContract.MODULE_PACKAGE && replyPackage !in SettingsContract.TARGET_PACKAGES) return
        val snapshot = tracker.snapshot()
        if (snapshot.hostPackage != application.packageName) return
        mainHandler.post { deliver(snapshot, replyPackage) }
    }

    private fun deliver(snapshot: HookHealthSnapshot, replyPackage: String?) {
        val raw = runCatching { snapshot.toJson() }.getOrElse {
            Log.e("failed to serialize hook health snapshot", it)
            return
        }
        runCatching {
            val intent = Intent(SettingsContract.ACTION_HOOK_HEALTH_UPDATE)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra(SettingsContract.EXTRA_HOOK_HEALTH_HOST_PACKAGE, snapshot.hostPackage)
                .putExtra(SettingsContract.EXTRA_HOOK_HEALTH_JSON, raw)
            if (replyPackage != null) {
                intent.setPackage(replyPackage)
            } else {
                intent.setComponent(ComponentName(
                    SettingsContract.MODULE_PACKAGE,
                    "${SettingsContract.MODULE_PACKAGE}.HookHealthReceiver",
                ))
            }
            application.sendBroadcast(intent)
            Log.d("hook health broadcast dispatched for ${snapshot.hostPackage}; reply=${replyPackage ?: "module-receiver"}")
        }.onFailure { Log.e("failed to publish hook health snapshot", it) }
    }
}

/** Live request from the standalone settings activity; the host answers with its final snapshot. */
internal class HookHealthBroadcastClient(
    context: Context,
    private val onSnapshot: (HookHealthSnapshot, String) -> Unit,
) : BroadcastReceiver() {
    private val appContext = context.applicationContext
    private var registered = false

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun start() {
        if (registered) return
        runCatching {
            val filter = IntentFilter(SettingsContract.ACTION_HOOK_HEALTH_UPDATE)
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(this, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(this, filter)
            }
            registered = true
        }.onFailure { Log.e("failed to register hook health client", it) }
    }

    fun stop() {
        if (!registered) return
        runCatching { appContext.unregisterReceiver(this) }
            .onFailure { Log.e("failed to unregister hook health client", it) }
        registered = false
    }

    fun request(packages: Collection<String> = SettingsContract.TARGET_PACKAGES) {
        if (!registered) return
        packages.forEach { target ->
            runCatching {
                appContext.sendBroadcast(
                    Intent(SettingsContract.ACTION_REQUEST_HOOK_HEALTH)
                        .setPackage(target)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra(SettingsContract.EXTRA_HOOK_HEALTH_REPLY_PACKAGE, appContext.packageName),
                )
            }.onFailure { Log.e("failed to request hook health from $target", it) }
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent?.action != SettingsContract.ACTION_HOOK_HEALTH_UPDATE) return
        val raw = intent.getStringExtra(SettingsContract.EXTRA_HOOK_HEALTH_JSON) ?: return
        if (raw.length > MAX_SNAPSHOT_LENGTH) return
        val snapshot = HookHealthSnapshot.fromJson(raw) ?: return
        val declared = intent.getStringExtra(SettingsContract.EXTRA_HOOK_HEALTH_HOST_PACKAGE)
        if (declared != snapshot.hostPackage || snapshot.hostPackage !in SettingsContract.TARGET_PACKAGES) return
        onSnapshot(snapshot, raw)
    }

    private companion object {
        const val MAX_SNAPSHOT_LENGTH = 32 * 1024
    }
}

internal data class HookHealthOverview(val snapshots: List<HookHealthSnapshot>) {
    val total: Int = snapshots.sumOf { it.total }
    val passed: Int = snapshots.sumOf { it.passed }
    val failed: Int = snapshots.sumOf { it.failed }
    val pending: Int = snapshots.sumOf { it.pending }
    val hasData: Boolean get() = snapshots.isNotEmpty()
    val percent: Int get() = if (total == 0) 0 else if (passed == total) 100 else passed * 100 / total
    val fullyHealthy: Boolean get() = snapshots.isNotEmpty() && snapshots.all { it.fullyHealthy }

    fun headline(): String = when {
        !hasData -> "暂无上报"
        fullyHealthy -> "100% · 全部功能正常"
        pending > 0 -> "$percent% · $passed/$total 项通过，$pending 项检查中"
        else -> "$percent% · $failed 项 Hook 失败"
    }

    /** Compact status for the top card; the rate itself is rendered once in the large trailing text. */
    fun cardStatus(): String = when {
        !hasData -> "暂无客户端上报"
        fullyHealthy -> "全部功能正常"
        failed > 0 -> "部分功能异常"
        else -> "正在检查…"
    }

    fun clientVersions(): String = snapshots.joinToString("\n") { snapshot ->
        "${hostDisplayName(snapshot.hostPackage)} ${snapshot.hostVersionName.ifBlank { "未知版本" }}"
    }

    fun summary(): String = if (!hasData) {
        "暂无客户端上报；启动已启用模块的 B 站客户端后自动更新"
    } else {
        "${cardStatus()}\n${clientVersions()}"
    }
}

internal fun hostDisplayName(packageName: String): String = when (packageName) {
    "tv.danmaku.bili" -> "国内版（粉版）"
    "com.bilibili.app.in" -> "国际版"
    "com.bilibili.app.blue" -> "概念版"
    "tv.danmaku.bilibilihd" -> "HD 版"
    else -> packageName
}

internal fun hookHealthOverviewFromPreferences(
    getString: (String) -> String?,
    packages: List<String> = SettingsContract.TARGET_PACKAGES.toList(),
): HookHealthOverview = HookHealthOverview(
    packages.mapNotNull { host ->
        HookHealthSnapshot.fromJson(getString(SettingsContract.hookHealthKey(host)))
            ?.takeIf { it.hostPackage == host && it.pending == 0 }
    },
)
