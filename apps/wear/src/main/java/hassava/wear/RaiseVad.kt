package hassava.wear

import hassava.vad.VadDecision
import hassava.vad.VadDetector

/**
 * The VAD decision state machine of one raise-to-talk session (issue #49).
 * Fed every captured 100 ms PCM chunk from the moment the microphone opens
 * on a raise; returns what the session controller should do:
 *
 * - [Event.SPEECH_STARTED]: the speech probability crossed the threshold.
 *   The controller vibrates briefly and starts the Assist run; the audio
 *   captured since the raise is sent first (see [RaiseAudioInput]).
 * - [Event.SPEECH_ENDED]: continuous silence for [endpointSilenceMs] after
 *   speech started. The controller closes the microphone, which marks the
 *   end of speech (spec 01 § Assist pipeline).
 * - [Event.NO_SPEECH]: no speech within [noSpeechWindowMs] of the microphone
 *   opening. The controller aborts the session; nothing leaves the watch.
 *
 * The decision logic lives in the shared [VadDecision] (issue #54) with
 * `bufferPreSpeech = false` — this class adapts its results to the
 * raise-to-talk event pattern. Pre-speech audio is buffered by
 * [RaiseAudioInput], not here.
 *
 * Timing is measured in chunks (each chunk is 100 ms at 16 kHz, 16-bit,
 * mono), so the windows are approximate to within one chunk. A fresh
 * instance is used per session; the detector is reset on creation.
 */
class RaiseVad(
    detector: VadDetector,
    speechThreshold: Float = 0.5f,
    noSpeechWindowMs: Long = 2000,
    endpointSilenceMs: Long = 2000,
    chunkMs: Long = 100,
) {

    enum class Event { SPEECH_STARTED, SPEECH_ENDED, NO_SPEECH }

    private val decision = VadDecision(
        detector,
        speechThreshold,
        noSpeechWindowMs,
        endpointSilenceMs,
        chunkMs,
        bufferPreSpeech = false,
    )

    /** True once speech has been detected in this session. */
    val speechStarted: Boolean get() = decision.speechStarted

    init {
        detector.reset()
    }

    /** Processes one chunk; returns the event, or null to keep capturing. */
    fun process(chunk: ByteArray): Event? =
        when (decision.process(chunk)) {
            is VadDecision.Result.SpeechStarted -> Event.SPEECH_STARTED
            is VadDecision.Result.Send -> null
            VadDecision.Result.Buffer -> null
            VadDecision.Result.Endpoint -> Event.SPEECH_ENDED
            VadDecision.Result.NoSpeech -> Event.NO_SPEECH
        }
}
