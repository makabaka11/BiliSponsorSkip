package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoryIdentityLifecycleTest {
    @Test
    fun stopEventClearsTheActiveStoryIdentity() {
        assertTrue(storyStopOwnsIdentity(isActive = true, isPaused = false))
    }

    @Test
    fun stopEventAlsoClearsAnIdentityKeptWhileBackgroundPlaybackWasPaused() {
        assertTrue(storyStopOwnsIdentity(isActive = false, isPaused = true))
    }

    @Test
    fun stopEventFromAnUnrelatedRecycledWidgetIsIgnored() {
        assertFalse(storyStopOwnsIdentity(isActive = false, isPaused = false))
    }
}
