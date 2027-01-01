package me.rerere.tts.controller

import java.util.concurrent.CopyOnWriteArrayList

/** Lets microphone entry stop this app's own speech without taking system audio focus. */
object TtsPlaybackInterlock {
    private val players = CopyOnWriteArrayList<Registration>()
    private val captures = mutableSetOf<Any>()

    /** Close admission before stopping current players, including those registered during a stop. */
    fun beginCapture(): AutoCloseable {
        val owner = Any()
        synchronized(captures) { captures.add(owner) }
        try {
            stopPlayback()
        } catch (error: Throwable) {
            synchronized(captures) { captures.remove(owner) }
            throw error
        }
        return AutoCloseable { synchronized(captures) { captures.remove(owner) } }
    }

    /** Serialize the non-suspending player start with acquisition, never the duration of playback. */
    internal fun tryPlayback(start: () -> Unit): Boolean = synchronized(captures) {
        if (captures.isNotEmpty()) return false
        start()
        true
    }

    private class Registration(val stop: () -> Unit) : AutoCloseable {
        override fun close() {
            players.remove(this)
        }
    }

    fun register(stop: () -> Unit): AutoCloseable = Registration(stop).also { players.add(it) }

    fun stopPlayback() {
        var failure: IllegalStateException? = null
        for (player in players) {
            // Stopping one player can synchronously dispose another in the same snapshot.
            if (player !in players) continue
            try {
                player.stop()
            } catch (error: Exception) {
                // Try every player, but do not admit microphone capture after a failed stop.
                if (failure == null) failure = IllegalStateException("Unable to stop speech playback")
                failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
