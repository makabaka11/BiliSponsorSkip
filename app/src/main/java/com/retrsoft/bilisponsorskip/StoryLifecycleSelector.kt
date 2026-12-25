package com.retrsoft.bilisponsorskip

import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal data class StoryLifecycleBinding(
    val startMethod: Method,
    val stopMethod: Method,
    val patchId: String,
)

/**
 * Resolves StoryTitleWidget lifecycle callbacks without trusting one host's short obfuscated names.
 *
 * Observed contracts:
 * - Pink 8.41 / 9.24 (domestic): bind l0(controller), onStart(int), onStop(int)
 * - Play/international 3.20.4: bind K2(controller), b(int)=onStart(reportShow), a(int)=onStop(dismiss tab dialog)
 * - Play/international 6.11.0: bind x(controller), J(int)=onStart(report/show), Q(int)=onStop(dismiss tab dialog)
 */
internal object StoryLifecycleSelector {
    private data class Patch(
        val id: String,
        val startName: String,
        val stopName: String,
        val requiredBindName: String? = null,
    )

    private val patches = listOf(
        Patch("named-onStart-onStop", "onStart", "onStop"),
        Patch("play-3.20.4-b-start-a-stop", "b", "a", requiredBindName = "K2"),
        Patch("play-6.11.0-J-start-Q-stop", "J", "Q", requiredBindName = "x"),
    )

    fun select(widgetClass: Class<*>, bindMethodName: String): StoryLifecycleBinding? {
        val lifecycleMethods = widgetClass.declaredMethods.filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.contentEquals(arrayOf(Int::class.javaPrimitiveType))
        }
        for (patch in patches) {
            if (patch.requiredBindName != null && bindMethodName != patch.requiredBindName) continue
            val start = lifecycleMethods.filter { it.name == patch.startName }.singleOrNull() ?: continue
            val stop = lifecycleMethods.filter { it.name == patch.stopName }.singleOrNull() ?: continue
            if (start == stop) continue
            return StoryLifecycleBinding(start, stop, patch.id)
        }
        return null
    }
}
