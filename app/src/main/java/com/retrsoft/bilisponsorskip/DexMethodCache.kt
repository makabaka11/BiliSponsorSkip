package com.retrsoft.bilisponsorskip

import android.app.Application
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method

/**
 * 一条方法签名。混淆类名在宿主升级后可能变化，因此缓存要跟着宿主版本一起失效。
 */
internal data class DexMethodSignature(
    val className: String,
    val methodName: String,
    val parameterTypes: List<String>,
) {
    /** 在给定 classLoader 中按签名还原方法；类被移除或方法签名变化时返回 null。 */
    fun resolve(classLoader: ClassLoader): Method? {
        val owner = runCatching { Class.forName(className, false, classLoader) }.getOrNull() ?: return null
        var current: Class<*>? = owner
        while (current != null && current != Any::class.java) {
            current.declaredMethods.firstOrNull { method ->
                method.name == methodName && method.parameterTypes.map { it.name } == parameterTypes
            }?.let { return it }
            current = current.superclass
        }
        return null
    }

    companion object {
        fun of(method: Method) = DexMethodSignature(
            className = method.declaringClass.name,
            methodName = method.name,
            parameterTypes = method.parameterTypes.map { it.name },
        )
    }
}

/** 全部还原成功时返回方法列表，任意一条失效则返回 null，提示调用方重新扫描。 */
internal fun List<DexMethodSignature>.resolveAll(classLoader: ClassLoader): List<Method>? {
    val resolved = ArrayList<Method>(size)
    forEach { signature ->
        resolved += signature.resolve(classLoader) ?: return null
    }
    return resolved.distinctBy { it.toGenericString() }
}

/**
 * 持久化 DexKit 扫描结果。
 *
 * 之前的实现每次启动宿主都要重新解析整份 dex 找播放器与播放器通知的方法，冷启动白白
 * 消耗数秒并伴随白屏。现在第一次扫描成功后把方法签名写入模块自己的缓存文件，之后直接
 * 用反射还原，不再触发 DexKit。
 *
 * 作废依据是“宿主版本指纹”：包含宿主包名、versionCode、安装时间与 APK 大小/修改时间，
 * 宿主升级后指纹变化，缓存自动作废并重新扫描一次。模块内匹配逻辑变化时递增 [SCHEMA]。
 */
internal class DexMethodCache internal constructor(
    private val file: File,
    private val hostPackage: String,
    private val fingerprint: String,
) {
    private val sections = LinkedHashMap<String, LinkedHashMap<String, List<DexMethodSignature>>>()

    /** 缓存文件是否来自同一宿主版本，即是否可以直接复用。 */
    val reused: Boolean = readFromDisk()

    /** 返回 null 表示没有这条记录（需要扫描）；空列表表示扫描过但确实没有命中。 */
    fun read(section: String, key: String): List<DexMethodSignature>? =
        if (reused) sections[section]?.get(key) else null

    @Synchronized
    fun write(section: String, key: String, signatures: List<DexMethodSignature>) {
        val target = sections.getOrPut(section) { LinkedHashMap() }
        if (target[key] == signatures) return
        target[key] = signatures
        persist()
    }

    private fun readFromDisk(): Boolean {
        if (!file.isFile) return false
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            if (root.optInt(FIELD_SCHEMA) != SCHEMA) return false
            if (root.optString(FIELD_HOST_PACKAGE) != hostPackage) return false
            if (root.optString(FIELD_FINGERPRINT) != fingerprint) return false
            val storedSections = root.optJSONObject(FIELD_SECTIONS) ?: return false
            storedSections.keys().forEach { sectionName ->
                val stored = storedSections.optJSONObject(sectionName) ?: return@forEach
                val section = LinkedHashMap<String, List<DexMethodSignature>>()
                stored.keys().forEach { key ->
                    section[key] = decodeDexMethodSignatures(stored.optJSONArray(key))
                }
                if (section.isNotEmpty()) sections[sectionName] = section
            }
            sections.isNotEmpty()
        } catch (error: Exception) {
            Log.e("failed to read dex method cache; scanning again", error)
            false
        }
    }

    @Synchronized
    private fun persist() {
        if (sections.isEmpty()) return
        try {
            val payload = JSONObject().apply {
                put(FIELD_SCHEMA, SCHEMA)
                put(FIELD_HOST_PACKAGE, hostPackage)
                put(FIELD_FINGERPRINT, fingerprint)
                put(
                    FIELD_SECTIONS,
                    JSONObject().apply {
                        sections.forEach { (name, entries) ->
                            put(
                                name,
                                JSONObject().apply {
                                    entries.forEach { (key, signatures) ->
                                        put(key, encodeDexMethodSignatures(signatures))
                                    }
                                },
                            )
                        }
                    },
                )
            }
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(payload.toString(), Charsets.UTF_8)
            // 原子替换：写坏缓存不能让下次启动读到半截 JSON。
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        } catch (error: Exception) {
            Log.e("failed to persist dex method cache", error)
        }
    }

    companion object {
        /** 模块内的方法匹配逻辑变化时递增，强制所有用户重新扫描一次。 */
        private const val SCHEMA = 1
        private const val CACHE_DIRECTORY = "bilisponsorskip"
        private const val CACHE_FILE_NAME = "dex-methods.json"
        private const val FIELD_SCHEMA = "schema"
        private const val FIELD_HOST_PACKAGE = "hostPackage"
        private const val FIELD_FINGERPRINT = "fingerprint"
        private const val FIELD_SECTIONS = "sections"

        fun open(application: Application, hostPackage: String, apkPath: String): DexMethodCache {
            val directory = File(application.filesDir, CACHE_DIRECTORY)
            return DexMethodCache(
                file = File(directory, CACHE_FILE_NAME),
                hostPackage = hostPackage,
                fingerprint = fingerprintOf(application, hostPackage, apkPath),
            )
        }

        /**
         * 宿主版本指纹。宿主升级时 versionCode 与安装时间必然变化；npatch/LSPatch 重打包后
         * APK 路径与大小也会变化，因此三者一起参与，避免命中旧版本留下的签名。
         */
        private fun fingerprintOf(application: Application, hostPackage: String, apkPath: String): String {
            val info = runCatching {
                @Suppress("DEPRECATION")
                application.packageManager.getPackageInfo(hostPackage, 0)
            }.getOrNull()
            val versionCode = when {
                info == null -> 0L
                Build.VERSION.SDK_INT >= 28 -> info.longVersionCode
                else -> {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
            }
            val apk = runCatching { File(apkPath) }.getOrNull()
            val size = apk?.takeIf { it.isFile }?.length() ?: 0L
            val modified = apk?.takeIf { it.isFile }?.lastModified() ?: 0L
            return "$hostPackage/$versionCode/${info?.lastUpdateTime ?: 0L}/$size/$modified"
        }
    }
}

internal fun encodeDexMethodSignatures(signatures: List<DexMethodSignature>): JSONArray = JSONArray().apply {
    signatures.forEach { signature ->
        put(
            JSONArray().apply {
                put(signature.className)
                put(signature.methodName)
                put(
                    JSONArray().apply {
                        signature.parameterTypes.forEach(::put)
                    },
                )
            },
        )
    }
}

internal fun decodeDexMethodSignatures(array: JSONArray?): List<DexMethodSignature> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val entry = array.optJSONArray(index) ?: return@mapNotNull null
        val className = entry.optString(0, "")
        val methodName = entry.optString(1, "")
        if (className.isEmpty() || methodName.isEmpty()) return@mapNotNull null
        val parameters = entry.optJSONArray(2) ?: JSONArray()
        DexMethodSignature(
            className = className,
            methodName = methodName,
            parameterTypes = (0 until parameters.length()).map(parameters::getString),
        )
    }
}
