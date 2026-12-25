package com.retrsoft.bilisponsorskip

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class XposedInit : IXposedHookLoadPackage, IXposedHookZygoteInit {
    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        loadedModulePath = startupParam.modulePath
        Log.d("module loaded from ${startupParam.modulePath}")
    }

    override fun handleLoadPackage(lpparam: LoadPackageParam) {
        if (lpparam.packageName !in TARGET_PACKAGES || lpparam.processName != lpparam.packageName) return

        val health = HookHealthTracker(
            hostPackage = lpparam.packageName,
        )
        HookHealthRuntime.install(health)
        val uiLifecycle = UiLifecycleRelay()
        val initialized = AtomicBoolean(false)
        val lifecycleCallbacksRegistered = AtomicBoolean(false)
        try {
            installInstrumentationActivityHooks(uiLifecycle)
            XposedHelpers.findAndHookMethod(
                Instrumentation::class.java,
                "callApplicationOnCreate",
                Application::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!initialized.compareAndSet(false, true)) return
                        try {
                            initialize(lpparam, param.args[0] as Application, uiLifecycle, health)
                            health.markPassed(
                                HookHealthItem.MODULE_INIT,
                                "Xposed 入口初始化完成；后台 Hook 安装线程已启动",
                            )
                        } catch (error: Throwable) {
                            health.markFailed(HookHealthItem.MODULE_INIT, error.shortDescription())
                            health.failPending("模块初始化中断：${error.shortDescription()}")
                            throw error
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!lifecycleCallbacksRegistered.compareAndSet(false, true)) return
                        registerActivityLifecycleCallbacks(param.args[0] as Application, uiLifecycle)
                    }
                },
            )
            health.markPassed(
                HookHealthItem.LIFECYCLE_HOOKS,
                "Instrumentation callApplicationOnCreate / callActivityOnResume / callActivityOnPause / callActivityOnDestroy",
            )
        } catch (error: Throwable) {
            health.markFailed(HookHealthItem.LIFECYCLE_HOOKS, error.shortDescription())
            health.failPending("生命周期 Hook 安装失败：${error.shortDescription()}")
            throw error
        }
    }

    private fun installInstrumentationActivityHooks(uiLifecycle: UiLifecycleRelay) {
        XposedHelpers.findAndHookMethod(
            Instrumentation::class.java,
            "callActivityOnResume",
            Activity::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    uiLifecycle.onActivityResumed(param.args[0] as Activity)
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            Instrumentation::class.java,
            "callActivityOnPause",
            Activity::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    uiLifecycle.onActivityPaused(param.args[0] as Activity)
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            Instrumentation::class.java,
            "callActivityOnDestroy",
            Activity::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    uiLifecycle.onActivityDestroyed(param.args[0] as Activity)
                }
            },
        )
    }

    private fun initialize(
        lpparam: LoadPackageParam,
        application: Application,
        uiLifecycle: UiLifecycleRelay,
        health: HookHealthTracker,
    ) {
        Log.d("initializing for ${lpparam.packageName} (${lpparam.appInfo.sourceDir})")
        runCatching {
            @Suppress("DEPRECATION")
            val packageInfo = application.packageManager.getPackageInfo(lpparam.packageName, 0)
            val versionCode = if (Build.VERSION.SDK_INT >= 28) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
            health.updateHostInfo(packageInfo.versionName.orEmpty(), versionCode)
        }.onFailure { Log.e("failed to read host version for hook health", it) }
        val hookHealthPublisher = HookHealthPublisher(application, health)
        hookHealthPublisher.start()
        val settings = SettingsRepository(application, loadedModulePath)
        val controller = SkipController(
            application = application,
            settings = settings,
            localStatsStore = LocalSkipStatsStore(application),
            responseCache = SegmentResponseCache.open(
                application,
                settings.current.serverUrl,
                settings.current.cacheEpoch,
            ),
        )
        val videoLabelRepository = VideoLabelRepository(
            client = SponsorBlockClient { settings.current.serverUrl },
            settings = settings,
            cache = VideoLabelCache.open(
                application,
                settings.current.serverUrl,
                settings.current.cacheEpoch,
            ),
        )
        val feedThumbnailUi = FeedThumbnailInjector(application, settings, videoLabelRepository)
        installCacheManagementReceiver(application, controller, hookHealthPublisher) {
            videoLabelRepository.clearCache()
            feedThumbnailUi.clearCachedLabels()
        }
        // dex 扫描结果按宿主版本持久化，DexKit 实例在本次初始化内共享，用完立即释放。
        val dexMethodCache = DexMethodCache.open(application, lpparam.packageName, lpparam.appInfo.sourceDir)
        val dexScanner = DexKitScanner(lpparam.appInfo.sourceDir) {
            DexKitNativeLoader.ensureLoaded(application)
        }
        val playerNotice = BiliPlayerNoticeBridge(
            packageName = lpparam.packageName,
            classLoader = lpparam.classLoader,
            scanner = dexScanner,
            cache = dexMethodCache,
        )
        controller.bindPlayerNotice(playerNotice)
        settings.onLocalStatsSyncRequested = controller::syncLocalStats
        controller.syncLocalStats()
        val playerUi = PlayerUiInjector(application, controller).also(PlayerUiInjector::start)
        val submissionUi = SubmissionUiInjector(application, controller).also(SubmissionUiInjector::start)
        uiLifecycle.attach(playerUi, submissionUi)
        uiLifecycle.attachFeedThumbnail(feedThumbnailUi)
        installTargetActivityHooks(lpparam.classLoader, uiLifecycle)

        runCatching {
            BiliSettingsEntryInjector(settings, lpparam.classLoader).install()
        }.onFailure {
            Log.e("failed to install Bili settings entry hook", it)
            health.markFailed(HookHealthItem.SETTINGS_ENTRY_HOOK, it.shortDescription())
        }

        runCatching {
            val identityHook = VideoIdentityHook(lpparam.classLoader, controller)
            uiLifecycle.attachIdentity(identityHook)
            identityHook.install()
        }.onFailure {
            Log.e("failed to install video identity hooks", it)
            health.markFailed(HookHealthItem.IDENTITY_PLAYER_UNITE, it.shortDescription())
            health.markFailed(HookHealthItem.IDENTITY_DETAIL_PAGES, it.shortDescription())
            health.markFailed(HookHealthItem.IDENTITY_STORY, it.shortDescription())
        }

        Thread({
            try {
                runCatching { playerNotice.install() }
                    .onFailure {
                        Log.e("failed to install interactive player notice bridge", it)
                        health.markFailed(HookHealthItem.PLAYER_NOTICE_BRIDGE, it.shortDescription())
                    }
                runCatching {
                    PlayerHook(
                        lpparam.classLoader,
                        controller,
                        dexScanner,
                        dexMethodCache,
                    ).install()
                }.onFailure {
                    controller.reportPlayerFailure("Hook 安装", it)
                    health.failPending("播放器 Hook 安装失败：${it.shortDescription()}")
                }
            } finally {
                dexScanner.close()
            }
        }, "BiliSponsorSkip-dex").apply { isDaemon = true }.start()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun installCacheManagementReceiver(
        application: Application,
        controller: SkipController,
        hookHealthPublisher: HookHealthPublisher,
        onClearAdditional: () -> Unit,
    ) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == SettingsContract.ACTION_REQUEST_HOOK_HEALTH) {
                    val replyPackage = intent.getStringExtra(SettingsContract.EXTRA_HOOK_HEALTH_REPLY_PACKAGE) ?: return
                    runCatching { hookHealthPublisher.publishTo(replyPackage) }
                        .onFailure { Log.e("failed to answer hook health request", it) }
                    return
                }
                if (
                    action != SettingsContract.ACTION_REQUEST_CACHE_STATUS &&
                    action != SettingsContract.ACTION_CLEAR_CACHE
                ) return
                val replyPackage = intent.getStringExtra(SettingsContract.EXTRA_CACHE_REPLY_PACKAGE) ?: return
                if (
                    replyPackage != SettingsContract.MODULE_PACKAGE &&
                    replyPackage !in SettingsContract.TARGET_PACKAGES
                ) return
                runCatching {
                    if (action == SettingsContract.ACTION_CLEAR_CACHE) {
                        controller.clearSegmentCaches()
                        onClearAdditional()
                    }
                    controller.publishCacheStatus(replyPackage)
                }.onFailure { Log.e("failed to handle segment cache request $action", it) }
            }
        }
        val filter = IntentFilter().apply {
            addAction(SettingsContract.ACTION_REQUEST_CACHE_STATUS)
            addAction(SettingsContract.ACTION_CLEAR_CACHE)
            addAction(SettingsContract.ACTION_REQUEST_HOOK_HEALTH)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            application.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            application.registerReceiver(receiver, filter)
        }
    }

    private fun installTargetActivityHooks(
        classLoader: ClassLoader,
        uiLifecycle: UiLifecycleRelay,
    ) {
        TARGET_ACTIVITY_CLASSES.forEach { className ->
            val activityClass = XposedHelpers.findClassIfExists(className, classLoader) ?: return@forEach
            if (!Activity::class.java.isAssignableFrom(activityClass)) return@forEach

            val installed = mutableListOf<String>()
            listOf("onResume", "onPause", "onDestroy").forEach { methodName ->
                val method = findLifecycleMethod(activityClass, methodName) ?: return@forEach
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        when (methodName) {
                            "onResume" -> uiLifecycle.onActivityResumed(activity)
                            "onPause" -> uiLifecycle.onActivityPaused(activity)
                            "onDestroy" -> uiLifecycle.onActivityDestroyed(activity)
                        }
                    }
                })
                installed += "$methodName@${method.declaringClass.name}"
            }
            Log.d("target activity lifecycle hooks installed: $className (${installed.joinToString()})")
        }
    }

    private fun findLifecycleMethod(activityClass: Class<*>, name: String): Method? {
        var current: Class<*>? = activityClass
        while (current != null && Activity::class.java.isAssignableFrom(current)) {
            current.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 0 }?.let { return it }
            current = current.superclass
        }
        return null
    }

    private fun registerActivityLifecycleCallbacks(
        application: Application,
        uiLifecycle: UiLifecycleRelay,
    ) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = uiLifecycle.onActivityResumed(activity)

            override fun onActivityPaused(activity: Activity) = uiLifecycle.onActivityPaused(activity)

            override fun onActivityDestroyed(activity: Activity) = uiLifecycle.onActivityDestroyed(activity)

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
        Log.d("activity lifecycle callbacks registered")
    }

    private class UiLifecycleRelay {
        @Volatile
        private var identityHook: VideoIdentityHook? = null

        fun attachIdentity(identityHook: VideoIdentityHook) {
            this.identityHook = identityHook
        }
        @Volatile
        private var playerUi: PlayerUiInjector? = null

        @Volatile
        private var submissionUi: SubmissionUiInjector? = null
        @Volatile
        private var feedThumbnailUi: FeedThumbnailInjector? = null

        fun attach(playerUi: PlayerUiInjector, submissionUi: SubmissionUiInjector) {
            this.playerUi = playerUi
            this.submissionUi = submissionUi
        }

        fun attachFeedThumbnail(value: FeedThumbnailInjector) {
            feedThumbnailUi = value
        }

        fun onActivityResumed(activity: Activity) {
            identityHook?.onActivityResumed(activity)
            playerUi?.onActivityResumed(activity)
            submissionUi?.onActivityResumed(activity)
            feedThumbnailUi?.onActivityResumed(activity)
        }

        fun onActivityPaused(activity: Activity) {
            identityHook?.onActivityPaused(activity)
            playerUi?.onActivityPaused(activity)
            submissionUi?.onActivityPaused(activity)
            feedThumbnailUi?.onActivityPaused(activity)
        }

        fun onActivityDestroyed(activity: Activity) {
            identityHook?.onActivityDestroyed(activity)
            playerUi?.onActivityDestroyed(activity)
            submissionUi?.onActivityDestroyed(activity)
        }
    }

    private companion object {
        @Volatile
        var loadedModulePath: String? = null

        val TARGET_ACTIVITY_CLASSES = listOf(
            "com.bilibili.video.videodetail.VideoDetailsActivity",
        )

        val TARGET_PACKAGES = setOf(
            "tv.danmaku.bili",
            "com.bilibili.app.blue",
            "com.bilibili.app.in",
            "tv.danmaku.bilibilihd",
        )
    }
}

private fun Throwable.shortDescription(): String =
    "${javaClass.simpleName}: ${message.orEmpty().replace('\n', ' ').take(160)}".trimEnd(':', ' ')
