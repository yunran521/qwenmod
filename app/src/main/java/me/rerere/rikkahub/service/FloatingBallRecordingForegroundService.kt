package me.rerere.rikkahub.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.common.android.RedactedLog
import me.rerere.rikkahub.R
import java.util.UUID

private const val TAG = "FloatingBallRecordingFgs"
private const val START_HANDSHAKE_TIMEOUT_MILLIS = 3_000L

/**
 * AppScope, pointer events and Service callbacks all run on the main thread. Each hold gets
 * its own lease. Only its owner can release it or receive an unexpected destruction callback.
 */
@MainThread
internal class FloatingBallForegroundStartHandshake(
    private val report: (String, Throwable?) -> Unit = { message, error -> RedactedLog.e(TAG, message, error) },
) {
    private class Request(val job: Job, val onDestroyed: () -> Unit) {
        val token = UUID.randomUUID().toString()
        val ready = CompletableDeferred<Boolean>()
        var host: Host? = null
        var admitted = false
    }

    private var current: Request? = null

    suspend fun acquire(start: (String) -> Unit, onDestroyed: () -> Unit): AutoCloseable? {
        // A cancelled waiter may still have its finally block queued behind this retry.
        current?.let {
            if (it.admitted || it.job.isActive) {
                report("Microphone service already requested", null)
                return null
            }
            release(it)
        }
        val request = Request(currentCoroutineContext().job, onDestroyed)
        current = request
        try {
            start(request.token)
            val entered = withTimeoutOrNull(START_HANDSHAKE_TIMEOUT_MILLIS) { request.ready.await() }
            if (entered == null) report("Microphone foreground acknowledgement timed out", null)
            if (entered != true || current !== request) return null
            request.admitted = true
            return AutoCloseable { release(request) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            report("Unable to start microphone foreground service", error)
            return null
        } finally {
            if (!request.admitted) release(request)
        }
    }

    private fun release(request: Request) {
        if (current !== request) return
        current = null
        // Before onStartCommand, invalidate only. Android still requires a foreground transition
        // for the submitted start. A late delivery pairs that transition with immediate teardown.
        request.host?.stop()
    }

    /** One per Android Service instance. A delayed onDestroy must never tear down its replacement. */
    inner class Host(
        private val enterForeground: () -> Unit,
        private val removeForeground: () -> Unit,
        private val stopSelfResult: (Int) -> Boolean,
        private val stopService: () -> Boolean,
    ) {
        private var lastStartId = 0

        fun onStartCommand(token: String?, startId: Int): Boolean {
            lastStartId = maxOf(lastStartId, startId)
            val request = current
            // A duplicate or stale command on a live instance only advances Android's start ID.
            if (request?.host != null) {
                if (request.host !== this) stopInstance()
                return false
            }
            try {
                enterForeground()
            } catch (error: Exception) {
                report("Unable to enter microphone foreground mode", error)
                val rejected = request?.takeIf { it.token == token && current === it }
                if (rejected != null) current = null
                stop()
                rejected?.ready?.complete(false)
                return false
            }
            if (request == null || request.token != token || current !== request || !request.job.isActive) {
                stop()
                return false
            }
            request.host = this
            request.ready.complete(true)
            return true
        }

        fun stop() {
            removeNotification()
            stopInstance()
        }

        private fun stopInstance() {
            try {
                if (!stopSelfResult(lastStartId)) {
                    // Never fall back to a component-wide stop when Android knows about a newer start.
                    report("Microphone service start $lastStartId was superseded or already stopped", null)
                }
            } catch (error: Exception) {
                report("Unable to stop microphone service start $lastStartId", error)
                if (current == null) {
                    try {
                        if (!stopService()) report("No microphone service to stop", null)
                    } catch (fallback: Exception) {
                        report("Direct microphone service stop failed", fallback)
                    }
                }
            }
        }

        fun onTimeout(startId: Int) {
            if (startId == lastStartId) interrupt(stopRequested = true)
        }

        fun onDestroy() = interrupt(stopRequested = false)

        private fun interrupt(stopRequested: Boolean) {
            val request = current ?: return
            if (request.host !== this) return
            current = null
            if (stopRequested) stop() else removeNotification()
            report("Microphone foreground service destroyed during recording", null)
            if (request.admitted) request.onDestroyed()
        }

        private fun removeNotification() {
            try {
                removeForeground()
            } catch (error: Exception) {
                report("Unable to remove microphone foreground notification", error)
            }
        }
    }
}

/** Keeps microphone capture eligible while the floating ball is used over another app. */
class FloatingBallRecordingForegroundService : Service() {
    companion object {
        private const val EXTRA_START_TOKEN = "start_token"
        private val handshake = FloatingBallForegroundStartHandshake()
        const val NOTIFICATION_ID = 2006

        @MainThread
        internal suspend fun acquire(context: Context, onDestroyed: () -> Unit): AutoCloseable? = handshake.acquire(
            start = { token ->
                val intent = Intent(context, FloatingBallRecordingForegroundService::class.java)
                    .putExtra(EXTRA_START_TOKEN, token)
                checkNotNull(ContextCompat.startForegroundService(context, intent)) { "Microphone service missing" }
            },
            onDestroyed = onDestroyed,
        )
    }

    private val host = handshake.Host(
        enterForeground = ::enterForeground,
        removeForeground = { stopForeground(STOP_FOREGROUND_REMOVE) },
        stopSelfResult = ::stopSelfResult,
        stopService = { stopService(Intent(this, FloatingBallRecordingForegroundService::class.java)) },
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        host.onStartCommand(intent?.getStringExtra(EXTRA_START_TOKEN), startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try {
            host.onDestroy()
        } finally {
            super.onDestroy()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        host.onTimeout(startId)
    }

    private fun enterForeground() {
        val notification = ForegroundChannel.ChatLiveUpdate.notificationBuilder(this)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.floating_ball_recording))
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
