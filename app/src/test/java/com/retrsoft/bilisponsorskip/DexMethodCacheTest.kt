package com.retrsoft.bilisponsorskip

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

private open class FakePlayerBase {
    fun getCurrentPosition(): Int = 0

    fun getDuration(): Int = 1_000
}

private class FakePlayer : FakePlayerBase() {
    fun seekTo(position: Int, smooth: Boolean) = Unit

    fun seekTo(position: Int) = Unit
}

class DexMethodCacheTest {
    private val classLoader: ClassLoader = DexMethodCacheTest::class.java.classLoader!!

    @Test
    fun restoresMethodFromCachedSignature() {
        val seek = FakePlayer::class.java.getDeclaredMethod(
            "seekTo",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        val signature = DexMethodSignature.of(seek)

        assertEquals(FakePlayer::class.java.name, signature.className)
        assertEquals("seekTo", signature.methodName)
        assertEquals(listOf("int", "boolean"), signature.parameterTypes)
        assertEquals(seek, signature.resolve(classLoader))
    }

    @Test
    fun resolveFindsMethodDeclaredInSuperclass() {
        val signature = DexMethodSignature(
            className = FakePlayer::class.java.name,
            methodName = "getCurrentPosition",
            parameterTypes = emptyList(),
        )
        assertEquals(FakePlayerBase::class.java.getDeclaredMethod("getCurrentPosition"), signature.resolve(classLoader))
    }

    @Test
    fun dropsSignaturesThatNoLongerMatchTheHost() {
        val missingClass = DexMethodSignature("com.example.Removed", "seekTo", listOf("int", "boolean"))
        assertNull(missingClass.resolve(classLoader))
        assertNull(listOf(missingClass).resolveAll(classLoader))

        val wrongParameters = DexMethodSignature(
            className = FakePlayer::class.java.name,
            methodName = "seekTo",
            parameterTypes = listOf("long"),
        )
        assertNull(wrongParameters.resolve(classLoader))

        val position = DexMethodSignature.of(FakePlayerBase::class.java.getDeclaredMethod("getCurrentPosition"))
        assertEquals(1, listOf(position).resolveAll(classLoader)?.size)
    }

    @Test
    fun roundTripsSignaturesThroughCacheJson() {
        val signatures = listOf(
            DexMethodSignature.of(
                FakePlayer::class.java.getDeclaredMethod(
                    "seekTo",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                ),
            ),
            DexMethodSignature(FakePlayer::class.java.name, "getDuration", emptyList()),
        )
        val decoded = decodeDexMethodSignatures(JSONArray(encodeDexMethodSignatures(signatures).toString()))

        assertEquals(signatures, decoded)
        assertEquals(2, decoded.resolveAll(classLoader)?.size)
    }

    @Test
    fun skipsMalformedCacheEntries() {
        val payload = JSONArray(
            """
            [
              ["a.B", "c", ["int"]],
              ["", "noClass", []],
              ["a.D"],
              42
            ]
            """.trimIndent(),
        )
        val decoded = decodeDexMethodSignatures(payload)

        assertEquals(listOf(DexMethodSignature("a.B", "c", listOf("int"))), decoded)
        assertTrue(decodeDexMethodSignatures(null).isEmpty())
        assertTrue(decodeDexMethodSignatures(JSONArray()).isEmpty())
    }
}
