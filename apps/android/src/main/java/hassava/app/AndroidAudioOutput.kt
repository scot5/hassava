package hassava.app

import android.media.MediaPlayer
import hassava.core.AudioOutput
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred

/**
 * Plays the TTS reply URL with MediaPlayer. [play] returns when playback
 * ends, fails, or [stop] is called; cancellation releases the player.
 */
class AndroidAudioOutput : AudioOutput {

    private val lock = Any()
    private var player: MediaPlayer? = null
    private var completion: CompletableDeferred<Unit>? = null

    override suspend fun play(url: String) {
        val done = CompletableDeferred<Unit>()
        val p = MediaPlayer()
        synchronized(lock) {
            player = p
            completion = done
        }
        p.setOnCompletionListener {
            done.complete(Unit)
        }
        p.setOnErrorListener { _, what, extra ->
            done.completeExceptionally(IOException("MediaPlayer error $what/$extra"))
            true
        }
        try {
            p.setDataSource(url)
            p.setOnPreparedListener { p.start() }
            p.prepareAsync()
        } catch (e: Exception) {
            done.completeExceptionally(IOException(e.message ?: "Playback failed"))
        }
        try {
            done.await()
        } finally {
            // Also runs when the awaiting coroutine is cancelled.
            synchronized(lock) {
                if (player === p) {
                    player = null
                    completion = null
                }
            }
            release(p)
        }
    }

    override fun stop() {
        val (p, done) = synchronized(lock) {
            val p = player
            val d = completion
            player = null
            completion = null
            p to d
        }
        // Completing releases play() normally; release() is idempotent.
        done?.complete(Unit)
        if (p != null) release(p)
    }

    private fun release(p: MediaPlayer) {
        try {
            p.stop()
        } catch (_: Exception) {
            // Not started or already stopped; release still applies.
        }
        p.release()
    }
}
