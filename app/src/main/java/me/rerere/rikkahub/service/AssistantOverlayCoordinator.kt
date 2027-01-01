package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

data class VoiceOverlaySessionState(
    val sessionToken: Any,
    val conversationId: Uuid? = null,
    val minimized: Boolean = false,
    /** The last explicit visual-route decision, independent of window binding/minimization. */
    val visualVisible: Boolean = true,
    /** The last verified TTS-audibility decision, independent of visual reachability. */
    val systemAudible: Boolean = false,
)

data class VoiceCoordinatorState(
    val activeSession: VoiceOverlaySessionState? = null,
    val captureHideCount: Int = 0,
) {
    val capturingOverlayScreen: Boolean get() = captureHideCount > 0
}

/** Only the current native wake may publish a conversation or a change of tier. */
class AssistantOverlayCoordinator(
    // System.nanoTime is monotonic on Android and is also available to JVM unit tests. Keeping the
    // clock injectable lets tests make revision/timestamp ordering deterministic without mocking
    // an Android framework class.
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val _state = MutableStateFlow(VoiceCoordinatorState())
    val state: StateFlow<VoiceCoordinatorState> = _state.asStateFlow()
    private val revision = AtomicLong(0L)
    private val _notificationPresence = MutableStateFlow(NotificationPresenceSnapshot.Empty)
    val notificationPresence: StateFlow<NotificationPresenceSnapshot> = _notificationPresence.asStateFlow()
    private val notificationPresenceLock = Any()

    fun onVoiceSessionShown(
        sessionToken: Any,
        conversationId: Uuid? = null,
        minimized: Boolean = false,
        visible: Boolean = true,
    ) {
        synchronized(notificationPresenceLock) {
            val session = VoiceOverlaySessionState(sessionToken, conversationId, minimized, visualVisible = visible)
            _state.update { it.copy(activeSession = session) }
            publishPresence(
                sessionToken = sessionToken,
                conversationId = conversationId,
                visible = visible,
                attached = conversationId != null,
                systemAudible = false,
            )
        }
    }

    fun onVoiceSessionConversationBound(sessionToken: Any, conversationId: Uuid) {
        synchronized(notificationPresenceLock) {
            _state.update { state ->
                val session = state.activeSession
                if (session?.sessionToken === sessionToken) {
                    // The first binding can follow playback. A rebind must not inherit another chat's audio.
                    val switched = session.conversationId != null && session.conversationId != conversationId
                    state.copy(
                        activeSession = session.copy(
                            conversationId = conversationId,
                            systemAudible = session.systemAudible && !switched,
                        ),
                    )
                } else {
                    state
                }
            }
            val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
            publishPresence(
                sessionToken = sessionToken,
                conversationId = conversationId,
                visible = session.visualVisible,
                attached = true,
                systemAudible = session.systemAudible,
            )
        }
    }

    fun onVoiceSessionMinimizedChanged(sessionToken: Any, minimized: Boolean) {
        synchronized(notificationPresenceLock) {
            _state.update { state ->
                val session = state.activeSession
                if (session?.sessionToken === sessionToken) {
                    state.copy(activeSession = session.copy(minimized = minimized))
                } else {
                    state
                }
            }
            val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
            publishPresence(
                sessionToken = sessionToken,
                conversationId = session.conversationId,
                visible = session.visualVisible,
                attached = session.conversationId != null,
                systemAudible = session.systemAudible,
            )
        }
    }

    /** Publish whether the attached visual route is currently visible. */
    fun onVoiceSessionVisualChanged(sessionToken: Any, visible: Boolean) {
        synchronized(notificationPresenceLock) {
            val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
            _state.update { state ->
                val active = state.activeSession
                if (active?.sessionToken === sessionToken) {
                    state.copy(activeSession = active.copy(visualVisible = visible))
                } else {
                    state
                }
            }
            publishPresence(
                sessionToken = sessionToken,
                conversationId = session.conversationId,
                visible = visible,
                attached = session.conversationId != null,
                systemAudible = session.systemAudible,
            )
        }
    }

    /** Publish a verified system-audibility result for the currently attached voice session. */
    fun onVoiceSessionAudibilityChanged(sessionToken: Any, systemAudible: Boolean) {
        synchronized(notificationPresenceLock) {
            val session = _state.value.activeSession?.takeIf { it.sessionToken === sessionToken } ?: return
            _state.update { state ->
                val active = state.activeSession
                if (active?.sessionToken === sessionToken) {
                    state.copy(activeSession = active.copy(systemAudible = systemAudible))
                } else {
                    state
                }
            }
            if (_notificationPresence.value.systemAudible == systemAudible) return
            publishPresence(
                sessionToken = sessionToken,
                conversationId = session.conversationId,
                visible = session.visualVisible,
                attached = session.conversationId != null,
                systemAudible = systemAudible,
            )
        }
    }

    /** Publish verified TTS audibility for the currently bound conversation. */
    fun onConversationAudibilityChanged(conversationId: Uuid, systemAudible: Boolean) {
        synchronized(notificationPresenceLock) {
            val session = _state.value.activeSession?.takeIf { it.conversationId == conversationId } ?: return
            onVoiceSessionAudibilityChanged(session.sessionToken, systemAudible)
        }
    }

    fun onVoiceSessionHidden(sessionToken: Any) {
        synchronized(notificationPresenceLock) {
            val ownsSession = _state.value.activeSession?.sessionToken === sessionToken
            if (!ownsSession) return
            _state.update { it.copy(activeSession = null) }
            _notificationPresence.value = NotificationPresenceSnapshot(
                revision = revision.incrementAndGet(),
                timestampMillis = nowMillis(),
            )
        }
    }

    /** Return whether [snapshot] still describes the active overlay and conversation. */
    fun isCurrentPresence(snapshot: NotificationPresenceSnapshot): Boolean {
        synchronized(notificationPresenceLock) {
            val current = _notificationPresence.value
            return current.revision == snapshot.revision &&
                current.conversationId == snapshot.conversationId &&
                current.timestampMillis == snapshot.timestampMillis &&
                current.visible == snapshot.visible &&
                current.attached == snapshot.attached &&
                current.systemAudible == snapshot.systemAudible &&
                current.reachable == snapshot.reachable
        }
    }

    /** Serialize a presence check and its side effect with hide/switch updates. */
    internal fun <T> withNotificationPresenceLock(block: () -> T): T =
        synchronized(notificationPresenceLock) { block() }

    /**
     * Read a presence snapshot only if it is still the current snapshot for [conversationId].
     * [expectedRevision] is the revision observed by the notification consumer before it did any
     * work. A new overlay or conversation invalidates that observation and falls back to loud.
     */
    fun currentPresenceFor(
        conversationId: Uuid,
        expectedRevision: Long? = null,
    ): NotificationPresenceSnapshot? {
        synchronized(notificationPresenceLock) {
            val snapshot = _notificationPresence.value
            val activeConversation = _state.value.activeSession?.conversationId
            if (activeConversation != conversationId || snapshot.conversationId != conversationId) return null
            if (expectedRevision != null && snapshot.revision != expectedRevision) return null
            if (!snapshot.reachable || !isCurrentPresence(snapshot)) return null
            return snapshot
        }
    }

    private fun publishPresence(
        sessionToken: Any,
        conversationId: Uuid?,
        visible: Boolean,
        attached: Boolean,
        systemAudible: Boolean,
    ) {
        if (_state.value.activeSession?.sessionToken !== sessionToken) return
        _notificationPresence.value = NotificationPresenceSnapshot(
            conversationId = conversationId,
            revision = revision.incrementAndGet(),
            timestampMillis = nowMillis(),
            visible = visible,
            attached = attached,
            systemAudible = systemAudible,
        )
    }

    internal fun screenHidden(acting: StateFlow<Boolean>, picking: StateFlow<Boolean>) = combine(
        state.map { it.capturingOverlayScreen }.distinctUntilChanged(),
        acting,
        picking,
    ) { _, _, _ ->
        // The other owner may have acquired a lease before this collector drains a release.
        state.value.capturingOverlayScreen || acting.value || picking.value
    }.distinctUntilChanged()

    internal suspend fun <T> withCaptureHidden(block: suspend () -> T): T {
        beginCaptureHide()
        return try {
            block()
        } finally {
            endCaptureHide()
        }
    }

    fun beginCaptureHide() = _state.update { it.copy(captureHideCount = it.captureHideCount + 1) }

    fun endCaptureHide() = _state.update {
        check(it.captureHideCount > 0) { "Unbalanced overlay capture" }
        it.copy(captureHideCount = it.captureHideCount - 1)
    }
}
