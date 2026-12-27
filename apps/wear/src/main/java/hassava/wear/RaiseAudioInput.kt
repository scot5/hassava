package hassava.wear

import hassava.core.AudioInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * The microphone of one raise-to-talk session (issue #49). Unlike a plain
 * [AudioInput], capture starts at [open] — the moment of the raise — while
 * the core only calls [start] once HA is ready for audio (after connect and
 * stt-start, spec 01 § Assist pipeline). Chunks captured in between wait in
 * a buffered channel, so [start] replays them first and the opening word is
 * not cut off; if the user finishes speaking before the connection is up,
 * the buffered audio is still sent when the run gets there (owner decision
 * 2026-12-27: connect on raise).
 *
 * Every captured chunk also goes to [onChunk] (the VAD feed of
 * [RaiseSessionController]) the moment it is read, whether or not a run has
 * started yet.
 *
 * The buffer is bounded at [maxBufferedChunks] chunks (300 = 30 s of audio
 * at 100 ms per chunk): when it fills with no collector draining it — for
 * example HA unreachable while the user keeps talking — capture aborts and
 * the channel closes, which ends the audio flow gracefully instead of
 * growing memory without bound.
 *
 * [stop] is idempotent and safe before [open] or before [start]: a stop
 * before the core collects still delivers the buffered chunks and then
 * completes the flow, so the core sends the end-of-speech byte after them.
 *
 * A failure inside the capture (microphone permission lost, AudioRecord
 * error) is reported through [onError] instead of propagating as an
 * uncaught exception that would kill the process; the channel then closes,
 * so a run waiting for audio sees the end of speech.
 */
class RaiseAudioInput(
    private val delegate: AudioInput,
    private val scope: CoroutineScope,
    private val onChunk: (ByteArray) -> Unit,
    maxBufferedChunks: Int = 300,
    private val onError: (Throwable) -> Unit = {},
) : AudioInput {

    private val chunks = Channel<ByteArray>(maxBufferedChunks)

    @Volatile
    private var stopped = false

    private var captureJob: Job? = null

    /** Starts capturing; call once, at the raise. */
    fun open() {
        if (stopped || captureJob != null) return
        captureJob = scope.launch {
            try {
                delegate.start().collect { chunk ->
                    if (stopped) return@collect
                    // Buffer before the VAD callback: the callback runs
                    // under the controller lock, and a wrist drop on another
                    // thread can close the microphone while it runs. A chunk
                    // accepted before that must still reach the run
                    // (CodeRabbit review, PR #56).
                    val buffered = chunks.trySend(chunk).isSuccess
                    onChunk(chunk)
                    if (!buffered) {
                        // Buffer full with no collector: abort the capture.
                        stopped = true
                        delegate.stop()
                        chunks.close()
                        return@collect
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Report, don't crash: the session ends gracefully.
                onError(e)
            } finally {
                chunks.close()
            }
        }
    }

    /**
     * The flow the core collects: the chunks buffered since [open], then
     * live chunks, until [stop] closes the channel.
     */
    override fun start(): Flow<ByteArray> = chunks.receiveAsFlow()

    override fun stop() {
        stopped = true
        delegate.stop()
        // If capture never started (or already ended), no coroutine is left
        // to close the channel; close it here so a later [start] completes.
        if (captureJob == null) chunks.close()
    }
}
