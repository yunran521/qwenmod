package me.rerere.rikkahub.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneGestureSegment
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneNodeAction
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import me.rerere.rikkahub.ui.assistant.GeminiAssistantPageToolsTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongScreenshotCapturerTest {
    private val phone = PhoneUseManager()
    private var hidden = false
    private var overlayHidden = { hidden }
    private var restorations = 0
    private var captures = 0
    private var gestures = 0
    private var writes = 0
    private var screenshot: suspend () -> ByteArray = { byteArrayOf(captures.toByte()) }
    private var gesture: suspend () -> Boolean = { true }
    private val hide: HideAssistantOverlay = { block ->
        assertTrue(phone.acting.value)
        hidden = true
        try {
            block()
        } finally {
            hidden = false
            restorations++
        }
    }
    private val controller = object : PhoneController {
        override suspend fun screenshot(maxSide: Int): ByteArray {
            assertTrue(overlayHidden() && phone.acting.value)
            captures++
            return this@LongScreenshotCapturerTest.screenshot.invoke()
        }

        override suspend fun captureScreen() = PhoneScreen(
            packageName = null,
            appLabel = null,
            packages = emptySet(),
            width = 1080,
            height = 2400,
            keyboardVisible = false,
            elements = emptyList(),
            truncated = false,
        )

        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            assertTrue(overlayHidden() && phone.acting.value)
            assertEquals(540f, fromX, 0.01f)
            assertEquals(fromX, toX, 0.01f)
            assertEquals(1776f, fromY, 0.01f)
            assertEquals(672f, toY, 0.01f)
            assertEquals(320L, durationMs)
            gestures++
            return this@LongScreenshotCapturerTest.gesture.invoke()
        }

        override fun visiblePackages(): Set<String> = error("unused")
        override suspend fun strokeGesture(segments: List<PhoneGestureSegment>) = error("unused")
        override suspend fun nodeAction(
            snapshot: PhoneScreen,
            elementIndex: Int,
            action: PhoneNodeAction
        ) = error("unused")
        override suspend fun awaitUiIdle(quietMs: Long, timeoutMs: Long) = error("unused")
        override suspend fun setText(snapshot: PhoneScreen, elementIndex: Int, text: String) = error("unused")
        override suspend fun pressKey(key: PhoneKey) = error("unused")
        override fun listApps() = error("unused")
        override fun openApp(packageName: String) = error("unused")
    }

    private fun TestScope.capturer(
        connected: Boolean = true,
        systemSource: (suspend () -> ByteArray?)? = null,
        store: ScreenStore = ScreenStore({
            assertFalse(hidden || phone.acting.value)
            writes++
            "file:///long.jpg"
        }, { error("unexpected deletion") }),
    ): LongScreenshotCapturer {
        if (connected) phone.attach(controller)
        return LongScreenshotCapturer(
            phoneUseManager = phone,
            store = store,
            strings = { it.toString() },
            systemSource = systemSource,
            decode = { longPage((it.single().toInt() - 1) * 85) },
            encode = { LongScreenshotJpeg(byteArrayOf(it.frameCount.toByte()), it.width, it.height) },
            worker = StandardTestDispatcher(testScheduler),
        )
    }

    private fun assertRestored(expectedWrites: Int) {
        assertFalse(hidden)
        assertFalse(phone.acting.value)
        assertEquals(maxOf(1, captures), restorations)
        assertEquals(expectedWrites, writes)
    }

    @Test fun wakeDriverShowsProgressBetweenSamplesAndCanStopBeforeNextFrame() = runTest {
        val wake = GeminiAssistantPageToolsTest.Wake(backgroundScope, capturer().asRunner())
        overlayHidden = { wake.hidden }
        val driver = wake.driver
        driver.captureLongScreenshot()
        for (count in 1..2) {
            advanceTimeBy(if (count == 1) 100L else 440L)
            runCurrent()
            assertTrue(driver.state.value.isCapturingLongScreenshot)
            assertEquals(count, driver.state.value.longScreenshotFrameCount)
            assertFalse(wake.hidden || phone.acting.value)
            assertFalse(driver.state.value.hasAttachments)
        }
        driver.stopLongScreenshot()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(2, captures)
        assertEquals(1, writes)
        assertFalse(driver.state.value.isCapturingLongScreenshot)
        assertEquals(0, driver.state.value.longScreenshotFrameCount)
        assertEquals(UIMessagePart.Image("file:///long.jpg"), driver.state.value.userAttachments.single())
        assertTrue(wake.sent.isEmpty())
    }

    @Test fun runnerPreservesLocalizedProtectionFailureCancellationAndSingleFrameNotice() = runTest {
        suspend fun run(source: (suspend () -> ByteArray?)?, stop: Boolean = false): LongScreenshotOutcome =
            capturer(connected = false, systemSource = source).asRunner().capture(hide, { stop }, {})

        assertEquals(LongScreenshotOutcome.Cancelled, run(null, stop = true))
        assertEquals(LongScreenshotOutcome.Failed(R.string.assistant_long_screenshot_unavailable.toString()), run(null))
        assertEquals(
            LongScreenshotOutcome.Failed(R.string.assistant_long_screenshot_protected.toString()),
            run({ null })
        )
        assertEquals(0, writes)
        val single = run({ byteArrayOf(1) }) as LongScreenshotOutcome.Attached
        assertTrue(single.fallbackSinglePage)
        assertEquals(1, single.frameCount)
        assertEquals(R.string.assistant_long_screenshot_no_accessibility.toString(), single.notice)
        assertEquals(1, writes)
    }

    @Test fun stopAfterThirdFrameSavesThreeFramesWithoutAnotherGesture() = runTest {
        val result = capturer().capture(hide) { captures >= 3 } as LongScreenshotResult.Attached
        assertEquals(3, captures)
        assertEquals(2, gestures)
        assertEquals(3, result.frameCount)
        assertEquals(96, result.width)
        assertEquals(450, result.height)
        assertEquals("file:///long.jpg", result.imageUri)
        assertFalse(result.fallbackSinglePage)
        assertNull(result.notice)
        assertRestored(1)
    }

    @Test fun stopDuringGestureDoesNotRequestAnotherFrame() = runTest {
        val result = capturer().capture(hide) { gestures == 2 } as LongScreenshotResult.Attached
        assertEquals(2, result.frameCount)
        assertEquals(2, captures)
        assertEquals(2, gestures)
        assertRestored(1)
    }

    @Test fun identicalFirstScrollStopsImmediatelyAndSavesSinglePage() = runTest {
        screenshot = { byteArrayOf(1) }
        val result = capturer().capture(hide) as LongScreenshotResult.Attached
        assertEquals(2, captures)
        assertEquals(1, gestures)
        assertEquals(1, result.frameCount)
        assertTrue(result.fallbackSinglePage)
        assertEquals(R.string.assistant_long_screenshot_no_scroll.toString(), result.notice)
        assertRestored(1)
    }

    @Test fun missingAccessibilityUsesSystemAssistFrameOnly() = runTest {
        val result = capturer(connected = false, systemSource = {
            assertTrue(hidden)
            byteArrayOf(1)
        }).capture(hide) as LongScreenshotResult.Attached
        assertEquals(0, captures)
        assertEquals(0, gestures)
        assertEquals(1, result.frameCount)
        assertTrue(result.fallbackSinglePage)
        assertEquals(R.string.assistant_long_screenshot_no_accessibility.toString(), result.notice)
        assertRestored(1)
    }

    @Test fun noScreenshotSourceCannotClaimASavedFile() = runTest {
        val result = capturer(connected = false).capture(hide)
        assertEquals(LongScreenshotResult.Failed(R.string.assistant_long_screenshot_unavailable.toString()), result)
        assertEquals(0, writes)
    }

    @Test fun nullSystemFrameReportsProtectionAndRestoresOverlay() = runTest {
        val result = capturer(connected = false, systemSource = { null }).capture(hide)
        assertEquals(
            LongScreenshotResult.ProtectedScreen(R.string.assistant_long_screenshot_protected.toString()),
            result
        )
        assertRestored(0)
    }

    @Test fun secureWindowDoesNotRetryThroughAnotherSource() = runTest {
        screenshot = { error("Screenshot failed (code 6).") }
        val result = capturer(systemSource = { error("must not fall back") }).capture(hide)
        assertTrue(result is LongScreenshotResult.ProtectedScreen)
        assertEquals(0, gestures)
        assertRestored(0)
    }

    @Test fun unexpectedCaptureErrorRestoresOverlay() = runTest {
        screenshot = { error("platform error") }
        assertTrue(capturer().capture(hide) is LongScreenshotResult.Failed)
        assertRestored(0)
    }

    @Test fun stopBeforeCaptureDoesNotScrollOrWrite() = runTest {
        assertEquals(LongScreenshotResult.Cancelled, capturer().capture(hide) { true })
        assertEquals(0, captures)
        assertEquals(0, writes)
        assertFalse(phone.acting.value)
    }

    @Test fun stoppingCancellableGestureFinalizesFramesWhileSessionIsActive() = runTest {
        var stop = false
        gesture = {
            if (gestures == 2) {
                stop = true
                throw CancellationException("gesture stopped")
            }
            true
        }
        val result = capturer().capture(hide) { stop } as LongScreenshotResult.Attached
        assertEquals(2, result.frameCount)
        assertEquals(2, captures)
        assertRestored(1)
    }

    @Test fun sessionCancellationDuringGestureDoesNotSavePartialCapture() = runTest {
        val started = CompletableDeferred<Unit>()
        gesture = {
            started.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        val runner = capturer()
        val pending = async { runner.capture(hide) }
        started.await()
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
        assertRestored(0)
    }

    @Test fun cancellingSaveCleansUpUnattachedFile() = runTest {
        val saving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val deleted = mutableListOf<String>()
        val runner = capturer(store = ScreenStore({
            saving.complete(Unit)
            release.await()
            "file:///discard.jpg"
        }, { deleted.add(it) }))
        val pending = async { runner.capture(hide) { captures >= 2 } }
        saving.await()
        pending.cancel(CancellationException("session dismissed"))
        release.complete(Unit)
        pending.join()
        assertEquals(listOf("file:///discard.jpg"), deleted)
        assertRestored(0)
    }
}
