package com.retrsoft.bilisponsorskip

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.Locale

internal data class HostCacheSnapshot(
    val hostPackage: String,
    val enabled: Boolean,
    val entryCount: Int,
    val sizeBytes: Long,
    val maxEntries: Int,
    val maxSizeBytes: Long,
    val dailyHits: Long,
    val dailyBytesRead: Long,
)

internal data class CacheAggregateStats(
    val hostCount: Int,
    val entryCount: Long,
    val sizeBytes: Long,
    val maxEntries: Long,
    val maxSizeBytes: Long,
    val dailyHits: Long,
    val dailyBytesRead: Long,
) {
    fun summary(): String {
        if (hostCount == 0) return "暂无运行中的客户端上报缓存状态；启动对应的 B 站客户端后可刷新查看"
        val hosts = if (hostCount == 1) "1 个客户端" else "$hostCount 个客户端合计"
        return "$hosts · $entryCount 项片段响应 · ${formatCacheBytes(sizeBytes)} / ${formatCacheBytes(maxSizeBytes)}\n" +
            "今日缓存命中 $dailyHits 次，读取 ${formatCacheBytes(dailyBytesRead)}"
    }

    companion object {
        fun from(hosts: Collection<HostCacheSnapshot>): CacheAggregateStats = CacheAggregateStats(
            hostCount = hosts.size,
            entryCount = hosts.sumOf { it.entryCount.toLong().coerceAtLeast(0L) },
            sizeBytes = hosts.sumOf { it.sizeBytes.coerceAtLeast(0L) },
            maxEntries = hosts.sumOf { it.maxEntries.toLong().coerceAtLeast(0L) },
            maxSizeBytes = hosts.sumOf { it.maxSizeBytes.coerceAtLeast(0L) },
            dailyHits = hosts.sumOf { it.dailyHits.coerceAtLeast(0L) },
            dailyBytesRead = hosts.sumOf { it.dailyBytesRead.coerceAtLeast(0L) },
        )
    }
}

internal fun formatCacheBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe < 1024L) return "$safe B"
    val kb = safe / 1024.0
    if (kb < 1024.0) {
        return if (kb == kb.toLong().toDouble()) "${kb.toLong()} KB"
        else String.format(Locale.US, "%.1f KB", kb)
    }
    return String.format(Locale.US, "%.2f MB", kb / 1024.0)
}

internal fun nextCacheEpoch(current: String): String {
    val value = current.trim().toLongOrNull() ?: 0L
    return (value + 1L).coerceAtLeast(1L).toString()
}

internal fun isNewerCacheEpoch(candidate: String?, current: String): Boolean {
    val candidateValue = candidate?.trim()?.toLongOrNull() ?: return false
    val currentValue = current.trim().toLongOrNull() ?: 0L
    return candidateValue > currentValue
}

/**
 * Queries caches owned by host processes. Android keeps each Bilibili client's files private, so
 * the standalone settings app and injected embedded panel use targeted broadcasts instead of
 * reading another application's storage directly.
 */
internal class CacheStatusBroadcastClient(
    context: Context,
    private val targetPackages: Set<String>,
    private val onUpdate: (CacheAggregateStats, pending: Boolean) -> Unit,
) : BroadcastReceiver() {
    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val responses = linkedMapOf<String, HostCacheSnapshot>()
    private var registered = false
    private var awaitingResponses = false

    private val finish = Runnable {
        if (awaitingResponses) {
            awaitingResponses = false
            onUpdate(CacheAggregateStats.from(responses.values), false)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun start() {
        if (registered) return
        runCatching {
            val filter = IntentFilter(SettingsContract.ACTION_CACHE_STATUS)
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(this, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(this, filter)
            }
            registered = true
        }.onFailure { Log.e("failed to register cache status receiver", it) }
    }

    fun stop() {
        awaitingResponses = false
        handler.removeCallbacks(finish)
        if (registered) {
            runCatching { appContext.unregisterReceiver(this) }
                .onFailure { Log.e("failed to unregister cache status receiver", it) }
            registered = false
        }
    }

    fun request() {
        if (!registered) return
        beginRequest(SettingsContract.ACTION_REQUEST_CACHE_STATUS)
    }

    fun clear() {
        if (!registered) return
        beginRequest(SettingsContract.ACTION_CLEAR_CACHE)
    }

    private fun beginRequest(action: String) {
        responses.clear()
        awaitingResponses = true
        handler.removeCallbacks(finish)
        onUpdate(CacheAggregateStats.from(emptyList()), true)
        targetPackages.forEach { target ->
            runCatching {
                appContext.sendBroadcast(
                    Intent(action)
                        .setPackage(target)
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra(SettingsContract.EXTRA_CACHE_REPLY_PACKAGE, appContext.packageName),
                )
            }.onFailure { Log.e("failed to send $action to $target", it) }
        }
        // A host answers on its main thread. Keep a short collection window for several clients.
        handler.postDelayed(finish, RESPONSE_WINDOW_MS)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != SettingsContract.ACTION_CACHE_STATUS || !awaitingResponses) return
        val host = intent.getStringExtra(SettingsContract.EXTRA_CACHE_HOST_PACKAGE) ?: return
        if (host !in targetPackages) return
        val snapshot = HostCacheSnapshot(
            hostPackage = host,
            enabled = intent.getBooleanExtra(SettingsContract.EXTRA_CACHE_ENABLED, true),
            entryCount = intent.getIntExtra(SettingsContract.EXTRA_CACHE_ENTRIES, 0).coerceAtLeast(0),
            sizeBytes = intent.getLongExtra(SettingsContract.EXTRA_CACHE_SIZE_BYTES, 0L).coerceAtLeast(0L),
            maxEntries = intent.getIntExtra(SettingsContract.EXTRA_CACHE_MAX_ENTRIES, 0).coerceAtLeast(0),
            maxSizeBytes = intent.getLongExtra(SettingsContract.EXTRA_CACHE_MAX_SIZE_BYTES, 0L).coerceAtLeast(0L),
            dailyHits = intent.getLongExtra(SettingsContract.EXTRA_CACHE_DAILY_HITS, 0L).coerceAtLeast(0L),
            dailyBytesRead = intent.getLongExtra(SettingsContract.EXTRA_CACHE_DAILY_BYTES_READ, 0L).coerceAtLeast(0L),
        )
        responses[host] = snapshot
        handler.removeCallbacks(finish)
        onUpdate(CacheAggregateStats.from(responses.values), false)
        handler.postDelayed(finish, RESPONSE_WINDOW_MS)
    }

    companion object {
        private const val RESPONSE_WINDOW_MS = 700L
    }
}
