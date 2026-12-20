package com.retrsoft.bilisponsorskip

import java.lang.reflect.Method
import java.lang.reflect.Field
import java.lang.reflect.Modifier

internal data class StereoVolume(val left: Float, val right: Float) {
    val isSilent: Boolean get() = kotlin.math.abs(left) < SILENCE_THRESHOLD && kotlin.math.abs(right) < SILENCE_THRESHOLD

    companion object {
        private const val SILENCE_THRESHOLD = 0.0001f
        val UNITY = StereoVolume(1f, 1f)
        val SILENT = StereoVolume(0f, 0f)
    }
}

/**
 * Public player volume API shared by the tested host players:
 * `setVolume(float, float)` plus either `getVolume()` or a unique `Pair<Float, Float>` getter
 * whose short obfuscated name changes between host versions (for example R6 in white 3.18.2).
 */
internal class PlayerVolumeBinding private constructor(
    private val player: Any,
    private val setter: Method,
    private val getter: Method?,
    private val pairField: Field?,
) {
    fun read(): StereoVolume? {
        val getterMethod = getter
        val volumeField = pairField
        val raw = when {
            getterMethod != null -> runCatching { getterMethod.invokeUnwrapped(player) }.getOrNull()
            volumeField != null -> runCatching {
                volumeField.isAccessible = true
                volumeField.get(player)
            }.getOrNull()
            else -> return null
        }
        return runCatching { decode(raw) }.getOrNull()
    }

    fun write(volume: StereoVolume): Boolean = runCatching {
        if (setter.parameterTypes.size == 2) {
            setter.invokeUnwrapped(player, volume.left, volume.right)
        } else {
            setter.invokeUnwrapped(player, (volume.left + volume.right) / 2f)
        }
    }.isSuccess

    private fun decode(raw: Any?): StereoVolume? = when (raw) {
        is FloatArray -> when (raw.size) {
            1 -> StereoVolume(raw[0], raw[0])
            2 -> StereoVolume(raw[0], raw[1])
            else -> null
        }
        is Number -> raw.toFloat().let { StereoVolume(it, it) }
        null -> null
        else -> {
            // Match by accessor name rather than Pair::class identity: the host may bundle its
            // own kotlin-stdlib copy in a different ClassLoader than the injected module.
            val accessors = raw.javaClass.methods.filter { it.parameterCount == 0 }
            fun component(names: List<String>): Float? = names.firstNotNullOfOrNull { name ->
                accessors.firstOrNull { it.name == name }?.let { method ->
                    runCatching { (method.invokeUnwrapped(raw) as? Number)?.toFloat() }.getOrNull()
                }
            }
            val left = component(listOf("getFirst", "component1"))
            val right = component(listOf("getSecond", "component2"))
            if (left != null && right != null) StereoVolume(left, right) else null
        }
    }

    companion object {
        fun bind(player: Any): PlayerVolumeBinding? {
            val methods = runCatching { player.javaClass.methods }.getOrNull() ?: return null
            val setter = findSetter(methods) ?: return null
            fun isInstance(method: Method) = !Modifier.isStatic(method.modifiers)
            val namedGetter = methods.firstOrNull { method ->
                isInstance(method) && method.name == "getVolume" && method.parameterCount == 0
            }
            val pairGetters = methods.filter { method ->
                isInstance(method) && method.parameterCount == 0 && method.returnType.name == "kotlin.Pair"
            }
            val getter = namedGetter ?: pairGetters.singleOrNull()
            val pairField = if (getter == null) findPairField(player.javaClass) else null
            return PlayerVolumeBinding(player, setter, getter, pairField)
        }

        fun supports(playerClass: Class<*>): Boolean = runCatching {
            findSetter(playerClass.methods) != null
        }.getOrDefault(false)

        private fun findSetter(methods: Array<Method>): Method? {
            fun isInstance(method: Method) = !Modifier.isStatic(method.modifiers)
            val twoArgSetter = methods.firstOrNull { method ->
                isInstance(method) && method.name == "setVolume" &&
                    method.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType))
            }
            val oneArgSetter = methods.firstOrNull { method ->
                isInstance(method) && method.name == "setVolume" &&
                    method.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType))
            }
            return twoArgSetter ?: oneArgSetter
        }

        /** Both tested host players keep exactly one kotlin.Pair volume snapshot field. */
        private fun findPairField(playerClass: Class<*>): Field? {
            val candidates = mutableListOf<Field>()
            var current: Class<*>? = playerClass
            while (current != null && current != Any::class.java) {
                candidates += current.declaredFields.filter { field ->
                    !Modifier.isStatic(field.modifiers) && field.type.name == "kotlin.Pair"
                }
                current = current.superclass
            }
            return candidates.singleOrNull()
        }
    }
}

/**
 * Owns at most one active mute. The original stereo volume is restored only while the mute is
 * still ours; if the player's volume changes externally (the user unmuted), we relinquish
 * ownership and never overwrite the user's new volume later.
 */
internal class PlaybackMuteGuard {
    private data class ActiveMute(
        val player: Any,
        val visitKey: String,
        val binding: PlayerVolumeBinding,
        val original: StereoVolume,
    )

    private var active: ActiveMute? = null

    @Synchronized
    fun mute(player: Any, visitKey: String): Boolean {
        if (isHolding(player, visitKey)) return true
        if (active != null && !restoreInternal()) return false
        val binding = PlayerVolumeBinding.bind(player) ?: return false
        val original = binding.read() ?: StereoVolume.UNITY
        if (!binding.write(StereoVolume.SILENT)) return false
        active = ActiveMute(player, visitKey, binding, original)
        return true
    }

    @Synchronized
    fun isHolding(player: Any, visitKey: String): Boolean {
        val current = active ?: return false
        if (current.player !== player || current.visitKey != visitKey) return false
        val observed = current.binding.read() ?: return true
        if (observed.isSilent) return true
        // The host or the user changed volume while we were muted. Stop owning it.
        active = null
        return false
    }

    /** Returns true when nothing is muted or the original volume was restored successfully. */
    @Synchronized
    fun restore(): Boolean = restoreInternal()

    @Synchronized
    fun activeVisitKey(): String? = active?.visitKey

    private fun restoreInternal(): Boolean {
        val current = active ?: return true
        if (!current.binding.write(current.original)) return false
        active = null
        return true
    }
}
