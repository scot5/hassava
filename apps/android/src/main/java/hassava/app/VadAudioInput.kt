package hassava.app

import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import hassava.vad.VadDecision
import hassava.vad.VadDetector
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
 * The decision logic lives in the shared [VadDecision] (issue #54); this
 * class adapts its results to the `AudioInput` wrapper pattern.
 *
 * The core [AudioInput] interface and [HaClient] are unchanged; the wrapper
 * is purely in the app module. Use a fresh instance per run, like any
 * [AudioInput].
 */
class VadAudioInput(
    private val delegate: AudioInput,
    private val detector: VadDetector,
    speechThreshold: Float = 0.5f,
    speechEndSilenceMs: Long = 2000,
    noSpeechTimeoutMs: Long = 5000,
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

    private val decision = VadDecision(
        detector,
        speechThreshold,
        noSpeechTimeoutMs,
        speechEndSilenceMs,
    )

    /**
     * True in tap mode (issue #38): the VAD ends the run after
     * [speechEndSilenceMs] of silence following speech. Set to false when
     * the hold gesture crosses the threshold and converts to push-to-talk:
     * recording then continues until release, as before issue #38, while
     * speech detection stays active for the release-time NoSpeechDetected
     * check.
     */
    var autoEndpointEnabled: Boolean
        get() = decision.autoEndpointEnabled
        set(value) { decision.autoEndpointEnabled = value }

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
        // Set when the VAD has ended the run; further chunks from the delegate
        // are ignored so no audio after the endpoint reaches the core.
        var done = false
        try {
            var stoppedBeforeStart = false
            try {
                delegate.start().collect { chunk ->
                    if (done) return@collect
                    when (val result = decision.process(chunk)) {
                        is VadDecision.Result.SpeechStarted ->
                            result.chunks.forEach { send(it) }
                        is VadDecision.Result.Send -> send(result.chunk)
                        VadDecision.Result.Buffer -> Unit
                        VadDecision.Result.Endpoint -> {
                            // Sustained silence after speech in tap mode: stop the
                            // delegate, which completes its flow and thereby this
                            // one. The core then sends the end-of-speech byte. The
                            // done flag makes this terminal: a chunk already queued
                            // by the recorder is never forwarded.
                            done = true
                            delegate.stop()
                            return@collect
                        }
                        VadDecision.Result.NoSpeech ->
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
            if (!stoppedBeforeStart && externalStopRequested && !decision.speechStarted) {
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
}
