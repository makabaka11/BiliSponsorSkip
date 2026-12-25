package com.retrsoft.bilisponsorskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

private interface FakeStoryController

// Shapes mirror the runtime declarations extracted from the actual host APKs.
private class Domestic924TitleWidget {
    fun l0(controller: FakeStoryController) = Unit
    fun onStart(reason: Int) = Unit
    fun onStop(reason: Int) = Unit
}

private class International3204TitleWidget {
    fun K2(controller: FakeStoryController) = Unit
    fun a(reason: Int) = Unit
    fun b(reason: Int) = Unit
}

private class UnknownShortNamesWidget {
    fun K2(controller: FakeStoryController) = Unit
    fun a(reason: Int) = Unit
    fun c(reason: Int) = Unit
}

private class International6110TitleWidget {
    fun x(controller: FakeStoryController) = Unit
    fun J(reason: Int) = Unit
    fun Q(reason: Int) = Unit
    fun U0() = Unit
}

private class WrongBindingForShortNamesWidget {
    fun Z9(controller: FakeStoryController) = Unit
    fun a(reason: Int) = Unit
    fun b(reason: Int) = Unit
}

private class MissingStopWidget {
    fun onStart(reason: Int) = Unit
}

private class UnrelatedSignaturesWidget {
    fun onStart(reason: Int, flag: Boolean) = Unit
    fun onStop(reason: Int) = Unit
    fun onStop() = Unit
}

class StoryLifecycleSelectorTest {
    @Test
    fun domestic924UsesNamedLifecycleCallbacks() {
        val binding = StoryLifecycleSelector.select(Domestic924TitleWidget::class.java, "l0")
        assertNotNull(binding)
        assertEquals("named-onStart-onStop", binding!!.patchId)
        assertEquals("onStart", binding.startMethod.name)
        assertEquals("onStop", binding.stopMethod.name)
        assertEquals(listOf(Int::class.javaPrimitiveType), binding.startMethod.parameterTypes.toList())
    }

    @Test
    fun international3204MapsBToStartAndAToStopWithK2Binding() {
        val binding = StoryLifecycleSelector.select(International3204TitleWidget::class.java, "K2")
        assertNotNull(binding)
        assertEquals("play-3.20.4-b-start-a-stop", binding!!.patchId)
        assertEquals("b", binding.startMethod.name)
        assertEquals("a", binding.stopMethod.name)
    }

    @Test
    fun international6110MapsJToStartAndQToStopWithXBinding() {
        val binding = StoryLifecycleSelector.select(International6110TitleWidget::class.java, "x")
        assertNotNull(binding)
        assertEquals("play-6.11.0-J-start-Q-stop", binding!!.patchId)
        assertEquals("J", binding.startMethod.name)
        assertEquals("Q", binding.stopMethod.name)
    }

    @Test
    fun obfuscatedPatchRequiresTheMatchingControllerBinder() {
        assertNull(StoryLifecycleSelector.select(WrongBindingForShortNamesWidget::class.java, "Z9"))
        assertNull(StoryLifecycleSelector.select(International3204TitleWidget::class.java, "l0"))
    }

    @Test
    fun missingAmbiguousOrWrongSignatureLifecycleIsRejected() {
        assertNull(StoryLifecycleSelector.select(UnknownShortNamesWidget::class.java, "K2"))
        assertNull(StoryLifecycleSelector.select(MissingStopWidget::class.java, "onStart"))
        assertNull(StoryLifecycleSelector.select(UnrelatedSignaturesWidget::class.java, "anything"))
    }
}
