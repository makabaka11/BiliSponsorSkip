package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal open class FakeVolumePlayer(
    var left: Float = 0.8f,
    var right: Float = 0.7f,
) {
    fun getVolume(): Pair<Float, Float> = left to right

    fun setVolume(left: Float, right: Float) {
        this.left = left
        this.right = right
    }

    fun changeVolumeExternally(left: Float, right: Float) {
        this.left = left
        this.right = right
    }
}

/** Mirrors old white builds: the getter is obfuscated, but remains the only Pair-returning getter. */
internal class LegacyObfuscatedVolumePlayer(var left: Float = 0.3f, var right: Float = 0.45f) {
    fun setVolume(left: Float, right: Float) {
        this.left = left
        this.right = right
    }

    fun R6(): Pair<Float, Float> = left to right
}

internal class SetterOnlyVolumePlayer(var level: Float = 0.4f) {
    fun setVolume(volume: Float) {
        this.level = volume
    }
}

internal class NoVolumePlayer {
    fun play() = Unit
}

internal class AmbiguousPairGettersPlayer(var left: Float = 0.2f, var right: Float = 0.6f) {
    private val savedVolume = left to right

    fun setVolume(left: Float, right: Float) {
        this.left = left
        this.right = right
    }

    fun firstPair(): Pair<Float, Float> = 1f to 1f
    fun secondPair(): Pair<Float, Float> = 0f to 0f
}

class PlayerVolumeControlTest {
    @Test
    fun mutesBothChannelsAndRestoresTheOriginalStereoVolume() {
        val player = FakeVolumePlayer(0.8f, 0.55f)
        val guard = PlaybackMuteGuard()

        assertTrue(guard.mute(player, "visit-1"))
        assertEquals(0f, player.left, 0f)
        assertEquals(0f, player.right, 0f)
        assertTrue(guard.isHolding(player, "visit-1"))
        assertEquals("visit-1", guard.activeVisitKey())

        assertTrue(guard.restore())
        assertEquals(0.8f, player.left, 0f)
        assertEquals(0.55f, player.right, 0f)
        assertNull(guard.activeVisitKey())
    }

    @Test
    fun repeatedMuteForTheSameVisitDoesNotOverwriteSavedVolumeWithZero() {
        val player = FakeVolumePlayer(0.65f, 0.35f)
        val guard = PlaybackMuteGuard()

        assertTrue(guard.mute(player, "visit-1"))
        assertTrue(guard.mute(player, "visit-1"))
        assertTrue(guard.restore())
        assertEquals(0.65f, player.left, 0f)
        assertEquals(0.35f, player.right, 0f)
    }

    @Test
    fun externalUnmuteIsNotOverwrittenWhenTheVisitEnds() {
        val player = FakeVolumePlayer()
        val guard = PlaybackMuteGuard()
        assertTrue(guard.mute(player, "visit-1"))

        player.changeVolumeExternally(0.25f, 0.25f)
        assertFalse(guard.isHolding(player, "visit-1"))
        assertNull(guard.activeVisitKey())
        assertTrue(guard.restore())
        assertEquals(0.25f, player.left, 0f)
        assertEquals(0.25f, player.right, 0f)
    }

    @Test
    fun switchingVisitsRestoresThePreviousPlayerBeforeMutingTheNext() {
        val first = FakeVolumePlayer(0.9f, 0.8f)
        val second = FakeVolumePlayer(0.4f, 0.3f)
        val guard = PlaybackMuteGuard()

        assertTrue(guard.mute(first, "visit-1"))
        assertTrue(guard.mute(second, "visit-2"))
        assertEquals(0.9f, first.left, 0f)
        assertEquals(0.8f, first.right, 0f)
        assertEquals(0f, second.left, 0f)
        assertEquals(0f, second.right, 0f)
        assertEquals("visit-2", guard.activeVisitKey())
    }

    @Test
    fun findsObfuscatedLegacyGetterAndOneArgumentSetter() {
        val legacy = LegacyObfuscatedVolumePlayer()
        val guard = PlaybackMuteGuard()
        assertTrue(guard.mute(legacy, "legacy"))
        assertEquals(0f, legacy.left, 0f)
        assertTrue(guard.restore())
        assertEquals(0.3f, legacy.left, 0f)
        assertEquals(0.45f, legacy.right, 0f)

        val single = SetterOnlyVolumePlayer(0.4f)
        assertTrue(guard.mute(single, "single"))
        assertEquals(0f, single.level, 0f)
        // No readable original volume on this fallback shape: restore uses unity gain.
        assertTrue(guard.restore())
        assertEquals(1f, single.level, 0f)
    }

    @Test
    fun playerWithoutSetVolumeFailsCleanlyWithoutOwningMute() {
        val guard = PlaybackMuteGuard()
        assertFalse(guard.mute(NoVolumePlayer(), "visit"))
        assertNull(guard.activeVisitKey())
        assertTrue(guard.restore())
    }

    @Test
    fun ambiguousPairGettersFallBackToTheSingleVolumeSnapshotField() {
        val player = AmbiguousPairGettersPlayer()
        val guard = PlaybackMuteGuard()
        assertTrue(guard.mute(player, "ambiguous"))
        assertEquals(0f, player.left, 0f)
        assertTrue(guard.restore())
        assertEquals(0.2f, player.left, 0f)
        assertEquals(0.6f, player.right, 0f)
    }
}
