package com.retrsoft.bilisponsorskip

import android.os.Process
import org.luckypray.dexkit.DexKitBridge

/**
 * 进程内共享的 DexKit 入口。
 *
 * [DexKitBridge.create] 会解析宿主整份 dex，是本模块启动阶段最贵的操作。播放器解析与
 * 播放器通知解析都需要查询，过去各自 create 一次等于把 dex 解析两遍；这里合并为一个
 * 实例，全部查询在模块自己的初始化线程上串行执行，用完由调用方 [close]。
 *
 * 仅在缓存未命中（首次启动或宿主升级后）时才会真正创建，命中缓存的启动完全不碰这里。
 */
internal class DexKitScanner(
    private val apkPath: String,
    private val ensureDexKitLoaded: () -> Unit,
) : AutoCloseable {
    private var bridge: DexKitBridge? = null

    fun <T> query(block: (DexKitBridge) -> T): T = synchronized(this) {
        block(bridge ?: create())
    }

    private fun create(): DexKitBridge {
        ensureDexKitLoaded()
        val created = DexKitBridge.create(apkPath)
        if (!Process.is64Bit()) {
            created.setThreadNum(2)
            created.setMaxConcurrentQueries(1)
            Log.d("DexKit constrained for 32-bit process: threads=2; concurrentQueries=1")
        }
        bridge = created
        Log.d("DexKit bridge created for dex scanning")
        return created
    }

    override fun close() {
        synchronized(this) {
            val current = bridge ?: return
            bridge = null
            runCatching { current.close() }.onFailure { Log.e("failed to close DexKit bridge", it) }
        }
    }
}
