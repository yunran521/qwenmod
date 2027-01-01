package me.rerere.rikkahub.ui.hooks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class TTSLifecycleTest {
    @Test
    fun speakingCollectorStopsObservingAfterCleanupCancellation() = runTest {
        val speaking = MutableStateFlow(false)
        val observed = mutableListOf<Boolean>()
        val job = backgroundScope.collectTtsSpeaking(speaking) { observed += it }
        runCurrent()
        speaking.value = true
        runCurrent()
        job.cancel()
        speaking.value = false
        runCurrent()

        assertEquals(listOf(false, true), observed)
    }
}
