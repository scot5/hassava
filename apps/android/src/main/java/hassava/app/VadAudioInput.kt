package hassava.app

import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow

/**
 * Wraps an [AudioInput] with on-device voice activity detection (issue #37).
 * Feeds each chunk through a [VadDetector] and ends the run automatically:
 *
 * - Speech started, then [speechEndSilenceMs] of continuous silence passed:
 *   the wrapper stops the delegate, which completes the flow; the core sends
 *   the end-of-speech byte (spec 01 § Assist pipeline).
 * - No speech started within [noSpeechTimeoutMs]: the wrapper throws
 *   [HaException] with [HaError.NoSpeechDetected]; the core surfaces it as
 *   the run's error. No audio chunks are sent in this case.
 * - [stop] called externally (push-to-talk release, issue #38) before any
 *   speech was detected: the wrapper throws [HaException] with
 *   [HaError.NoSpeechDetected] after the delegate's flow completes, so
 *   silence is never sent to HA.
 *
 * Chunks emitted before speech starts are buffered (up to the no-speech
 * timeout) and sent once speech is detected, so the opening words are not
 * clipped. After speech has started, all chunks are sent through, including
 * the silence that follows, until the silence window elapses.
 *
 * Timing is measured in chunks (each chunk is 100 ms at 16 kHz, 16-bit,
 * mono, matching [AndroidAudioInput]); the windows are therefore approximate
 * to within one chunk.
 *
 * The core [AudioInput] interface and [HaClient] are unchanged; the wrapper
 * is purely in the app module. Use a fresh instance per run, like any
 * [AudioInput].
 */
class VadAudioInput(
    private val delegate: AudioInput,
    private val detector: VadDetector,
    private val speechThreshold: Float = 0.5f,
    private val speechEndSilenceMs: Long = 2000,
    private val noSpeechTimeoutMs: Long = 5000,
) : AudioInput {

    /**
     * Set by [stop] when called externally (push-to-talk release, issue
     * #38). After the delegate's flow completes, an external stop with no
     * speech detected surfaces [HaError.NoSpeechDetected] locally instead
     * of sending silence to HA. @Volatile because [stop] runs on the
     * caller's thread while the flow collects on another.
     */
    @Volatile
    private var externalStopRequested = false

    override fun start(): Flow<ByteArray> = channelFlow {
        val state = VadState(
            detector,
            speechThreshold,
            (noSpeechTimeoutMs + CHUNK_MS - 1) / CHUNK_MS,
            (speechEndSilenceMs + CHUNK_MS - 1) / CHUNK_MS,
        )
        // Set when the VAD has ended the run; further chunks from the delegate
        // are ignored so no audio after the endpoint reaches the core.
        var done = false
        try {
            delegate.start().collect { chunk ->
                if (done) return@collect
                when (val action = state.process(chunk)) {
                    is VadState.Action.Send -> action.chunks.forEach { send(it) }
                    VadState.Action.Buffer -> Unit
                    VadState.Action.Stop -> {
                        // Sustained silence after speech: stop the delegate,
                        // which completes its flow and thereby this one. The
                        // core then sends the end-of-speech byte. The done
                        // flag makes this terminal: a chunk already queued by
                        // the recorder is never forwarded.
                        done = true
                        delegate.stop()
                        return@collect
                    }
                    VadState.Action.NoSpeech ->
                        throw HaException(HaError.NoSpeechDetected)
                }
            }
            // The delegate's flow completed. On an external stop (push-to-talk
            // release) with no speech detected, surface NoSpeechDetected
            // locally rather than sending silence to HA (issue #38). The
            // VAD's own auto-stop (silence after speech) and no-speech
            // timeout never reach this check: auto-stop had speech, and the
            // timeout already threw inside the collect loop.
            if (externalStopRequested && !state.hasDetectedSpeech) {
                throw HaException(HaError.NoSpeechDetected)
            }
        } finally {
            detector.close()
        }
    }

    override fun stop() {
        externalStopRequested = true
        delegate.stop()
    }

    private companion object {
        /** Chunk duration in ms: 100 ms at 16 kHz, 16-bit, mono (3200 bytes). */
        const val CHUNK_MS = 100L
    }
}

/**
 * The VAD decision state machine of [VadAudioInput] (issue #37). Extracted
 * from the flow builder to keep its cognitive complexity within the Sonar
 * limit (kotlin:S3776). Each call to [process] returns the [Action] the flow
 * builder should take for that chunk.
 */
private class VadState(
    private val detector: VadDetector,
    private val speechThreshold: Float,
    private val noSpeechChunks: Long,
    private val silenceChunks: Long,
) {
    private var chunksSeen = 0L
    private var speechStarted = false
    private var silentChunks = 0L
    private val preSpeechBuffer = mutableListOf<ByteArray>()

    /** True once speech has been detected (issue #38: external stop check). */
    val hasDetectedSpeech: Boolean get() = speechStarted

    /** What the flow builder should do with a processed chunk. */
    sealed interface Action {
        /** Send these chunks downstream (speech, or silence after speech). */
        data class Send(val chunks: List<ByteArray>) : Action
        /** Buffer the chunk; no speech yet, within the timeout. */
        data object Buffer : Action
        /** Stop the delegate; sustained silence after speech. */
        data object Stop : Action
        /** Throw NoSpeechDetected; the no-speech timeout elapsed. */
        data object NoSpeech : Action
    }

    fun process(chunk: ByteArray): Action {
        chunksSeen++
        val probability = detector.process(toSamples(chunk))
        return when {
            probability >= speechThreshold -> onSpeech(chunk)
            speechStarted -> onSilenceAfterSpeech(chunk)
            else -> onSilenceBeforeSpeech(chunk)
        }
    }

    /** Speech detected: flush any buffered pre-speech chunks, then this one. */
    private fun onSpeech(chunk: ByteArray): Action {
        val toSend = mutableListOf<ByteArray>()
        if (!speechStarted) {
            // Speech onset: flush the buffered pre-speech chunks first so the
            // opening words are not clipped.
            speechStarted = true
            toSend.addAll(preSpeechBuffer)
            preSpeechBuffer.clear()
        }
        silentChunks = 0
        toSend.add(chunk)
        return Action.Send(toSend)
    }

    /** Silence after speech: count it; stop the flow at the silence window. */
    private fun onSilenceAfterSpeech(chunk: ByteArray): Action {
        silentChunks++
        return if (silentChunks >= silenceChunks) {
            Action.Stop
        } else {
            Action.Send(listOf(chunk))
        }
    }

    /** Silence before any speech: buffer, or fail at the no-speech timeout. */
    private fun onSilenceBeforeSpeech(chunk: ByteArray): Action {
        if (chunksSeen >= noSpeechChunks) return Action.NoSpeech
        preSpeechBuffer.add(chunk)
        return Action.Buffer
    }

    /** Converts a little-endian 16-bit PCM chunk to samples. */
    private fun toSamples(chunk: ByteArray): ShortArray {
        val samples = ShortArray(chunk.size / 2)
        for (i in samples.indices) {
            val lo = chunk[i * 2].toInt() and 0xFF
            val hi = chunk[i * 2 + 1].toInt()
            samples[i] = ((hi shl 8) or lo).toShort()
        }
        return samples
    }
}
