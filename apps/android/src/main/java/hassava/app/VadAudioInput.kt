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
 * - [stop] landing after this wrapper started collecting but before the
 *   delegate registered its recorder session (the dispatcher hop in
 *   [AndroidAudioInput]): a stop before recording, not a release during
 *   capture, so the flow completes silently like a stop before [start]
 *   (issue #67, PR #68 review). The delegate signals that case by completing
 *   [start]'s flow with [StopBeforeStartSignal]; both cases can end the flow
 *   with zero chunks, so the completion cause, not the chunk count,
 *   separates them.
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
     * Set by [stop] when called externally while the flow is running
     * (push-to-talk release, issue #38), before [stop] delegates to the
     * input so the write happens-before any completion the stop causes
     * (PR #68 review follow-up). After the delegate's flow completes, an
     * external stop with no speech detected surfaces
     * [HaError.NoSpeechDetected] locally instead of sending silence to HA.
     * Not set when [stop] is called before [start] (issue #67); a stop that
     * lands after [start] but before the delegate registered its session is
     * suppressed by [StopBeforeStartSignal] at the completion check instead.
     * @Volatile because [stop] runs on the caller's thread while the flow
     * collects on another.
     */
    @Volatile
    private var externalStopRequested = false

    /**
     * True in tap mode (issue #38): the VAD ends the run after
     * [speechEndSilenceMs] of silence following speech. Set to false when
     * the hold gesture crosses the threshold and converts to push-to-talk:
     * recording then continues until release, as before issue #38, while
     * speech detection stays active for the release-time NoSpeechDetected
     * check. @Volatile because it is set from the UI thread while the flow
     * collects on another.
     */
    @Volatile
    var autoEndpointEnabled: Boolean = true

    /** True once [start] has been called and the flow is collecting. */
    @Volatile
    private var flowStarted = false

    private val closeLock = Any()
    private var detectorClosed = false

    /** Closes the detector exactly once, from either [start]'s finally or
     * [stop] when the flow never started (issue #38 review). */
    private fun closeDetector() {
        synchronized(closeLock) {
            if (!detectorClosed) {
                detectorClosed = true
                detector.close()
            }
        }
    }

    override fun start(): Flow<ByteArray> = channelFlow {
        flowStarted = true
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
            var stoppedBeforeStart = false
            try {
                delegate.start().collect { chunk ->
                    if (done) return@collect
                    when (val action = state.process(chunk, autoEndpointEnabled)) {
                        is VadState.Action.Send -> action.chunks.forEach { send(it) }
                        VadState.Action.Buffer -> Unit
                        VadState.Action.Stop -> {
                            // Sustained silence after speech in tap mode: stop the
                            // delegate, which completes its flow and thereby this
                            // one. The core then sends the end-of-speech byte. The
                            // done flag makes this terminal: a chunk already queued
                            // by the recorder is never forwarded.
                            done = true
                            delegate.stop()
                            return@collect
                        }
                        VadState.Action.NoSpeech ->
                            throw HaException(HaError.NoSpeechDetected)
                    }
                }
            } catch (e: StopBeforeStartSignal) {
                // The delegate recorded a stop that arrived before its session
                // was registered (issue #67, PR #68 review): a stop before
                // recording, not a release during capture. The signal travels
                // with the flow completion, so this decision needs no
                // cross-thread flag and cannot race the check below.
                stoppedBeforeStart = true
            }
            // The delegate's flow completed. On an external stop (push-to-talk
            // release) with no speech detected, surface NoSpeechDetected
            // locally rather than sending silence to HA (issue #38). The
            // VAD's own auto-stop (silence after speech) and no-speech
            // timeout never reach this check: auto-stop had speech, and the
            // timeout already threw inside the collect loop. A stop before
            // recording arrives as StopBeforeStartSignal and skips the check.
            if (!stoppedBeforeStart && externalStopRequested && !state.hasDetectedSpeech) {
                throw HaException(HaError.NoSpeechDetected)
            }
        } finally {
            closeDetector()
        }
    }

    override fun stop() {
        // Flag the external stop BEFORE delegating: the write then
        // happens-before any completion this stop causes (the delegate only
        // completes after stop() has marked its session), so the completion
        // check on the flow thread always observes it (PR #68 review
        // follow-up). A stop before start() or before the delegate registered
        // its session is not a release during capture: the delegate signals
        // that case with StopBeforeStartSignal, which skips the check.
        if (flowStarted) {
            externalStopRequested = true
        }
        delegate.stop()
        // The core calls [stop] in runVoice's finally even when cancellation
        // arrived before stt-start, so [start] never ran and its finally
        // never closes the detector (issue #38 review). Close it here when
        // the flow never started; when it did, start's finally handles it.
        if (!flowStarted) closeDetector()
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

    fun process(chunk: ByteArray, autoEndpointEnabled: Boolean): Action {
        chunksSeen++
        val probability = detector.process(toSamples(chunk))
        return when {
            probability >= speechThreshold -> onSpeech(chunk)
            speechStarted -> onSilenceAfterSpeech(chunk, autoEndpointEnabled)
            else -> onSilenceBeforeSpeech(chunk, autoEndpointEnabled)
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

    /** Silence after speech: count it; stop at the silence window in tap
     * mode, keep sending in push-to-talk mode (issue #38). */
    private fun onSilenceAfterSpeech(chunk: ByteArray, autoEndpointEnabled: Boolean): Action {
        silentChunks++
        return if (autoEndpointEnabled && silentChunks >= silenceChunks) {
            Action.Stop
        } else {
            Action.Send(listOf(chunk))
        }
    }

    /** Silence before any speech: buffer, or fail at the no-speech timeout
     * in tap mode. In push-to-talk mode (issue #38 review) the timeout does
     * not apply; the buffer is capped at the timeout window and further
     * silent chunks are dropped, so the opening words are not clipped when
     * speech finally starts. */
    private fun onSilenceBeforeSpeech(chunk: ByteArray, autoEndpointEnabled: Boolean): Action {
        if (chunksSeen >= noSpeechChunks) {
            return if (autoEndpointEnabled) Action.NoSpeech else Action.Buffer
        }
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
