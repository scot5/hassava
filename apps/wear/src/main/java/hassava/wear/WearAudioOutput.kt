package hassava.wear

import android.media.MediaPlayer
import hassava.core.AudioOutput
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred

/**
 * Plays the TTS reply URL with MediaPlayer. [play] returns when playback
 * ends, fails, or [stop] is called; cancellation releases the player.
 * [stop] latches (spec 01): after it has been called, [play] refuses to
 * start, so a retired run's queued reply never plays. Callers use a fresh
 * instance per run.
 *
 * Mirrors [hassava.app.AndroidAudioOutput] on the phone.
 */
class WearAudioOutput : AudioOutput {

    private val lock = Any()
    private var player: MediaPlayer? = null
    private var completion: CompletableDeferred<Unit>? = null
    private var stopped = false

    override suspend fun play(url: String) {
        val done = CompletableDeferred<Unit>()
        val p = MediaPlayer()
        val refused = synchronized(lock) {
            if (stopped) {
                true
            } else {
                player = p
                completion = done
                false
            }
        }
        if (refused) {
            release(p)
            return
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
            stopped = true
            val p = player
            val d = completion
            player = null
            completion = null
            p to d
        }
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
