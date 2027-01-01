package me.rerere.tts.controller

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsPlaybackInterlockTest {
    @Test
    fun parallelCaptureAndReleaseCannotUnlockASurvivingRecording() = runBlocking {
        val survivor = TtsPlaybackInterlock.beginCapture()
        try {
            List(16) {
                async(Dispatchers.Default) {
                    TtsPlaybackInterlock.beginCapture().use {
                        assertFalse(TtsPlaybackInterlock.tryPlayback {})
                    }
                }
            }.awaitAll()
            assertFalse(TtsPlaybackInterlock.tryPlayback {})
        } finally {
            survivor.close()
        }
        assertTrue(TtsPlaybackInterlock.tryPlayback {})
    }

    @Test
    fun overlappingCapturesKeepLatePlaybackBlockedUntilTheLastOwnerCloses() {
        var starts = 0
        val first = TtsPlaybackInterlock.beginCapture()
        val second = TtsPlaybackInterlock.beginCapture()
        try {
            assertFalse(TtsPlaybackInterlock.tryPlayback { starts++ })
            first.close()
            first.close()
            assertFalse(TtsPlaybackInterlock.tryPlayback { starts++ })
        } finally {
            first.close()
            second.close()
        }
        assertTrue(TtsPlaybackInterlock.tryPlayback { starts++ })
        assertEquals(1, starts)
    }

    @Test
    fun gateIsClosedBeforeStoppingAndAFailedStopOnlyRollsBackItsOwnClaim() {
        val first = TtsPlaybackInterlock.beginCapture()
        val failing = TtsPlaybackInterlock.register {
            assertFalse(TtsPlaybackInterlock.tryPlayback { error("late playback") })
            error("stop failed")
        }
        try {
            val error = assertThrows(IllegalStateException::class.java) { TtsPlaybackInterlock.beginCapture() }
            assertEquals("stop failed", error.suppressed.single().message)
            assertFalse(TtsPlaybackInterlock.tryPlayback {})
        } finally {
            failing.close()
            first.close()
        }
        assertTrue(TtsPlaybackInterlock.tryPlayback {})
    }

    @Test
    fun closingTheSameRegistrationTwiceDoesNotDetachAnotherOwnerOfTheSameCallback() {
        var stops = 0
        val stop = { stops += 1 }
        val first = TtsPlaybackInterlock.register(stop)
        val second = TtsPlaybackInterlock.register(stop)
        try {
            first.close()
            first.close()
            TtsPlaybackInterlock.stopPlayback()
            assertEquals(1, stops)
        } finally {
            second.close()
        }
        TtsPlaybackInterlock.stopPlayback()
        assertEquals(1, stops)
    }

    @Test
    fun disposalDuringAStopSkipsTheDisposedPlayerAndStillStopsTheNextOne() {
        val stops = mutableListOf<String>()
        lateinit var second: AutoCloseable
        val first = TtsPlaybackInterlock.register {
            stops += "first"
            second.close()
        }
        second = TtsPlaybackInterlock.register { stops += "disposed" }
        val last = TtsPlaybackInterlock.register { stops += "last" }
        try {
            TtsPlaybackInterlock.stopPlayback()
            assertEquals(listOf("first", "last"), stops)
        } finally {
            first.close()
            second.close()
            last.close()
        }
    }
}
