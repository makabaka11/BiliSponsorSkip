package com.retrsoft.bilisponsorskip

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

internal interface InteractivePlayerNotice {
    fun showAction(
        message: String,
        actionText: String,
        durationMs: Long,
        onAction: () -> Unit,
        onDismiss: () -> Unit,
    ): Boolean

    fun dismiss()
}

internal class BiliPlayerNoticeBridge(
    private val packageName: String,
    private val classLoader: ClassLoader,
    private val scanner: DexKitScanner,
    private val cache: DexMethodCache,
) : InteractivePlayerNotice {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceRef = AtomicReference<WeakReference<Any>?>()
    private val activeToastRef = AtomicReference<Any?>()
    private val implementationCandidates = LinkedHashSet<Class<*>>()
    private val constructorHookedClasses = LinkedHashSet<Class<*>>()

    private lateinit var playerToastClass: Class<*>
    private lateinit var serviceInterface: Class<*>
    private lateinit var showMethod: Method
    private lateinit var dismissMethod: Method
    private lateinit var symptomPatchId: String

    fun install() {
        playerToastClass = Class.forName(PLAYER_TOAST_CLASS, false, classLoader)
        val binding = resolveServiceBinding()
        serviceInterface = binding.serviceInterface
        showMethod = binding.showMethod
        dismissMethod = binding.dismissMethod
        symptomPatchId = binding.patchId
        installEagerImplementationCaptureHooks()
        val startedAt = SystemClock.elapsedRealtime()
        // 命中缓存时只做反射还原，不再创建 DexKit；缓存未命中才扫描并写回。
        val cachedGetters = cache.read(SECTION, KEY_GETTER)?.resolveAll(classLoader)
        val cachedShowMethods = cache.read(SECTION, KEY_SHOW)?.resolveAll(classLoader)
        val captureHooks = if (cachedGetters != null && cachedShowMethods != null) {
            Log.d(
                "interactive notice methods restored from dex cache in " +
                    "${SystemClock.elapsedRealtime() - startedAt} ms; dex scan skipped",
            )
            CaptureHooks(cachedGetters, cachedShowMethods)
        } else {
            scanner.query { bridge -> scanServiceCaptureHooks(bridge) }.also { scanned ->
                Log.d(
                    "interactive notice methods resolved by dex scan in " +
                        "${SystemClock.elapsedRealtime() - startedAt} ms",
                )
                runCatching {
                    cache.write(SECTION, KEY_GETTER, scanned.getterMethods.map(DexMethodSignature::of))
                    cache.write(SECTION, KEY_SHOW, scanned.showMethods.map(DexMethodSignature::of))
                }.onFailure { Log.e("failed to cache interactive notice methods", it) }
            }
        }
        installCaptureHooks(captureHooks)
        Log.d(
            "interactive player notice bridge installed: patch=$symptomPatchId; " +
                "service=${serviceInterface.name}; " +
                "show=${showMethod.name}; dismiss=${dismissMethod.name}",
        )
        HookHealthRuntime.report(
            HookHealthItem.PLAYER_NOTICE_BRIDGE,
            true,
            "service=${serviceInterface.name}; patch=$symptomPatchId",
        )
    }

    override fun showAction(
        message: String,
        actionText: String,
        durationMs: Long,
        onAction: () -> Unit,
        onDismiss: () -> Unit,
    ): Boolean {
        val service = serviceRef.get()?.get() ?: return false
        mainHandler.post {
            runCatching {
                activeToastRef.getAndSet(null)?.let { dismissMethod.invokeUnwrapped(service, it) }
                val toast = createActionToast(message, actionText, durationMs, onAction, onDismiss)
                activeToastRef.set(toast)
                showMethod.invokeUnwrapped(service, toast)
            }.onFailure {
                activeToastRef.set(null)
                Log.e("failed to show interactive player notice", it)
            }
        }
        return true
    }

    override fun dismiss() {
        val service = serviceRef.get()?.get() ?: return
        val toast = activeToastRef.getAndSet(null) ?: return
        mainHandler.post {
            runCatching { dismissMethod.invokeUnwrapped(service, toast) }
                .onFailure { Log.e("failed to dismiss interactive player notice", it) }
        }
    }

    private fun resolveServiceBinding(): PlayerNoticeServiceBinding {
        val candidates = LinkedHashSet<Class<*>>()
        KNOWN_TOAST_SERVICE_INTERFACES.forEach { className ->
            runCatching { Class.forName(className, false, classLoader) }
                .getOrNull()
                ?.let(candidates::add)
        }
        runCatching { Class.forName(WHITE_TOAST_SERVICE_IMPLEMENTATION, false, classLoader) }
            .getOrNull()
            ?.let { implementation ->
                implementationCandidates.add(implementation)
                candidates.addAll(implementation.interfaces)
            }
        return PlayerNoticePatchSelector.select(
            playerToastClass = playerToastClass,
            serviceCandidates = candidates,
            context = packageName,
        )
    }

    private fun installEagerImplementationCaptureHooks() {
        implementationCandidates
            .filter(serviceInterface::isAssignableFrom)
            .forEach(::hookServiceConstructors)
    }

    private fun hookServiceConstructors(implementation: Class<*>) {
        if (implementation.isInterface || Modifier.isAbstract(implementation.modifiers)) return
        if (!constructorHookedClasses.add(implementation)) return
        XposedBridge.hookAllConstructors(implementation, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                captureService(param.thisObject)
            }
        })
        Log.d("interactive notice constructor capture installed: ${implementation.name}")
    }

    private data class CaptureHooks(
        val getterMethods: List<Method>,
        val showMethods: List<Method>,
    )

    /** 只做查询，不挂 Hook：结果要能直接写进缓存，供后续启动复用。 */
    private fun scanServiceCaptureHooks(bridge: DexKitBridge): CaptureHooks {
        val getterMethods = bridge.findMethod {
            matcher {
                returnType = serviceInterface.name
                paramTypes = emptyList()
            }
        }.mapNotNull { data ->
            runCatching { data.getMethodInstance(classLoader) }.getOrNull()
        }
        val showMethods = bridge.findMethod {
            matcher {
                name = showMethod.name
                returnType = "void"
                paramTypes = listOf(PLAYER_TOAST_CLASS)
            }
        }.mapNotNull { data ->
            runCatching { data.getMethodInstance(classLoader) }.getOrNull()
        }
        return CaptureHooks(getterMethods, showMethods)
    }

    private fun installCaptureHooks(captureHooks: CaptureHooks) {
        val hookedMethods = LinkedHashSet<String>()
        captureHooks.getterMethods.forEach { method ->
            if (Modifier.isStatic(method.modifiers) || Modifier.isAbstract(method.modifiers)) return@forEach
            if (!hookedMethods.add(method.toGenericString())) return@forEach
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    captureService(param.result)
                }
            })
        }

        val hookedClasses = LinkedHashSet<Class<*>>()
        captureHooks.showMethods.forEach { method ->
            val declaringClass = method.declaringClass
            if (!declaringClass.isInterface && !Modifier.isAbstract(declaringClass.modifiers) && hookedClasses.add(declaringClass)) {
                hookServiceConstructors(declaringClass)
            }
            if (Modifier.isAbstract(method.modifiers) || !hookedMethods.add(method.toGenericString())) return@forEach
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    captureService(param.thisObject)
                }
            })
        }
        Log.d(
            "interactive notice capture hooks: getters=${captureHooks.getterMethods.size}; " +
                "showMethods=${captureHooks.showMethods.size}; classes=${hookedClasses.size}",
        )
    }

    private fun captureService(candidate: Any?) {
        if (candidate == null || !serviceInterface.isInstance(candidate)) return
        val previous = serviceRef.get()?.get()
        if (previous === candidate) return
        serviceRef.set(WeakReference(candidate))
        Log.d("interactive player notice service captured: ${candidate.javaClass.name}")
    }

    private fun createActionToast(
        message: String,
        actionText: String,
        durationMs: Long,
        onAction: () -> Unit,
        onDismiss: () -> Unit,
    ): Any {
        val constructor = playerToastClass.declaredConstructors.firstOrNull {
            it.parameterTypes.firstOrNull() == Bundle::class.java
        } ?: error("PlayerToast Bundle constructor not found")
        constructor.isAccessible = true
        val toast = when (constructor.parameterTypes.size) {
            1 -> constructor.newInstance(Bundle())
            2 -> constructor.newInstance(Bundle(), null)
            else -> error("unsupported PlayerToast constructor")
        }
        playerToastClass.getMethod("setLevel", Int::class.javaPrimitiveType).invokeUnwrapped(toast, 2)
        playerToastClass.getMethod("setQueueType", Int::class.javaPrimitiveType).invokeUnwrapped(toast, 48)
        playerToastClass.getMethod("setToastType", Int::class.javaPrimitiveType).invokeUnwrapped(toast, 18)
        playerToastClass.getMethod("setLocation", Int::class.javaPrimitiveType).invokeUnwrapped(toast, 32)
        playerToastClass.getMethod("setDuration", Long::class.javaPrimitiveType).invokeUnwrapped(
            toast,
            durationMs.coerceIn(1_000L, 100_000L),
        )
        playerToastClass.getMethod("setCreateTime", Long::class.javaPrimitiveType)
            .invokeUnwrapped(toast, System.currentTimeMillis())
        playerToastClass.getMethod("setExtraString", String::class.java, String::class.java)
            .invokeUnwrapped(toast, "extra_title", message)
        playerToastClass.getMethod("setExtraString", String::class.java, String::class.java)
            .invokeUnwrapped(toast, "extra_action_text", actionText)
        playerToastClass.getMethod("setExtraBoolean", String::class.java, Boolean::class.javaPrimitiveType)
            .invokeUnwrapped(toast, "extra_need_close", true)

        val listenerMethod = playerToastClass.methods.firstOrNull {
            it.name == "setClickListener" && it.parameterCount == 1 && it.parameterTypes[0].isInterface
        } ?: error("PlayerToast click listener setter not found")
        val listenerType = listenerMethod.parameterTypes[0]
        val listener = Proxy.newProxyInstance(classLoader, arrayOf(listenerType)) { proxy, method, args ->
            when {
                method.name == "toString" -> "BiliSponsorSkipPlayerToastListener"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === args?.firstOrNull()
                method.name == "onDismiss" -> {
                    activeToastRef.compareAndSet(toast, null)
                    onDismiss()
                    null
                }
                method.parameterTypes.contentEquals(
                    arrayOf(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType),
                ) -> {
                    activeToastRef.compareAndSet(toast, null)
                    onAction()
                    null
                }
                else -> null
            }
        }
        listenerMethod.invokeUnwrapped(toast, listener)
        return toast
    }

    private companion object {
        const val PLAYER_TOAST_CLASS = "tv.danmaku.biliplayerv2.widget.toast.PlayerToast"
        const val WHITE_TOAST_SERVICE_IMPLEMENTATION = "tv.danmaku.biliplayerimpl.toast.ToastService"
        val KNOWN_TOAST_SERVICE_INTERFACES = listOf(
            "tv.danmaku.biliplayerv2.service.IToastService",
            "tv.danmaku.biliplayerv2.service.i0",
            "tv.danmaku.biliplayerv2.service.n0",
        )

        const val SECTION = "notice"
        const val KEY_GETTER = "getters"
        const val KEY_SHOW = "showMethods"
    }
}
