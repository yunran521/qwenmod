package me.rerere.rikkahub.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FloatingBallRecordingLifecycleTest {
    private val failures = mutableListOf<String>()
    private val handshake = FloatingBallForegroundStartHandshake { message, _ -> failures += message }
    private val events = mutableListOf<String>()

    private fun instance(
        name: String,
        remove: () -> Unit = {},
        stop: () -> Boolean = { true },
        fallback: () -> Boolean = { true },
    ) = handshake.Host(
        enterForeground = { events += "$name enter" },
        removeForeground = {
            events += "$name remove"
            remove()
        },
        stopSelfResult = {
            events += "$name stop $it"
            stop()
        },
        stopService = {
            events += "$name fallback"
            fallback()
        },
    )

    @Test
    fun lateCloseDestroyAndDeliveryFromOldInstanceCannotTouchANewerLease() = runTest {
        val first = instance("a")
        val next = instance("b")
        lateinit var old: String
        val lease = checkNotNull(
            handshake.acquire(
                start = {
                    old = it
                    assertTrue(first.onStartCommand(it, 1))
                },
                onDestroyed = { events += "a lost" },
            ),
        )
        lease.close()
        val retry = checkNotNull(handshake.acquire({ next.onStartCommand(it, 1) }, { events += "b lost" }))
        lease.close()
        first.onDestroy()
        assertFalse(first.onStartCommand(old, 2))
        assertFalse(next.onStartCommand(old, 2))
        next.onTimeout(1)
        assertEquals(listOf("a enter", "a remove", "a stop 1", "b enter", "a stop 2"), events)
        retry.close()
        next.onDestroy()
        assertEquals(listOf("b remove", "b stop 2"), events.takeLast(2))
        assertTrue(failures.isEmpty())
    }

    @Test
    fun destructionBetweenForegroundEntryAndAdmissionDeniesCaptureAndAllowsRetry() = runTest {
        val first = instance("a")
        lateinit var token: String
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            handshake.acquire({ token = it }, { events += "a lost" })
        }
        assertTrue(first.onStartCommand(token, 1))
        first.onDestroy()
        assertNull(waiting.await())
        assertEquals(listOf("a enter", "a remove"), events)
        assertEquals(1, failures.size)
        val next = instance("b")
        checkNotNull(handshake.acquire({ next.onStartCommand(it, 1) }, {})).close()
        assertEquals(listOf("b enter", "b remove", "b stop 1"), events.takeLast(3))
    }

    @Test
    fun rejectedDispatchAndLateCallbackDoNotAdmitOrPreventRetry() = runTest {
        lateinit var token: String
        val rejected = handshake.acquire(
            start = {
                token = it
                throw SecurityException("denied")
            },
            onDestroyed = { events += "lost" },
        )
        assertNull(rejected)
        assertEquals(1, failures.size)
        val host = instance("a")
        assertFalse(host.onStartCommand(token, 1))
        assertEquals(listOf("a enter", "a remove", "a stop 1"), events)
        checkNotNull(handshake.acquire({ host.onStartCommand(it, 2) }, {})).close()
        assertEquals("a stop 2", events.last())
    }

    @Test
    fun timeoutRemovesNotificationStopsOnceAndNotifiesOnlyTheAdmittedOwner() = runTest {
        val host = instance("a")
        val lease = checkNotNull(handshake.acquire({ host.onStartCommand(it, 3) }, { events += "lost" }))
        host.onTimeout(3)
        host.onDestroy()
        lease.close()
        assertEquals(listOf("a enter", "a remove", "a stop 3", "lost"), events)
        assertEquals(1, failures.size)
    }

    @Test
    fun notificationAndStopFailuresAreReportedAndDirectStopIsAttempted() = runTest {
        val host = instance("a", remove = { error("remove") }, stop = { error("stop") }, fallback = { false })
        checkNotNull(handshake.acquire({ host.onStartCommand(it, 1) }, {})).close()
        assertEquals(listOf("a enter", "a remove", "a stop 1", "a fallback"), events)
        assertEquals(3, failures.size)
    }

    @Test
    fun supersededStartNeverTriggersAComponentWideStopOrAdmitsStaleAudio() = runTest {
        val host = instance("a", stop = { false })
        assertFalse(host.onStartCommand(null, 1))
        assertEquals(listOf("a enter", "a remove", "a stop 1"), events)
        assertEquals(1, failures.size)
        val lease = checkNotNull(handshake.acquire({ host.onStartCommand(it, 2) }, {}))
        assertNull(handshake.acquire({ error("overlapping request dispatched") }, {}))
        assertEquals("a enter", events.last())
        lease.close()
        assertEquals("a stop 2", events.last())
        assertFalse(events.contains("a fallback"))
    }

    @Test
    fun cancelledAcknowledgementCanBeReplacedBeforeTheOldWaiterResumes() = runTest {
        val host = instance("a")
        lateinit var token: String
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            handshake.acquire({ token = it }, { events += "lost" })
        }
        assertTrue(host.onStartCommand(token, 1))
        waiting.cancel()
        val retry = checkNotNull(handshake.acquire({ host.onStartCommand(it, 2) }, {}))
        waiting.join()
        assertEquals(listOf("a enter", "a remove", "a stop 1", "a enter"), events)
        retry.close()
        assertEquals("a stop 2", events.last())
    }
}
