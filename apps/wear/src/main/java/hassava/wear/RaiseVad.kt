package hassava.wear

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
 * Timing is measured in chunks (each chunk is 100 ms at 16 kHz, 16-bit,
 * mono), so the windows are approximate to within one chunk. A fresh
 * instance is used per session; the detector is reset on creation.
 */
class RaiseVad(
    private val detector: VadDetector,
    private val speechThreshold: Float = 0.5f,
    noSpeechWindowMs: Long = 2000,
    endpointSilenceMs: Long = 2000,
    private val chunkMs: Long = 100,
) {

    enum class Event { SPEECH_STARTED, SPEECH_ENDED, NO_SPEECH }

    private val noSpeechChunks = (noSpeechWindowMs + chunkMs - 1) / chunkMs
    private val silenceChunks = (endpointSilenceMs + chunkMs - 1) / chunkMs
    private var chunksSeen = 0L
    private var silentChunks = 0L

    /** True once speech has been detected in this session. */
    var speechStarted = false
        private set

    init {
        detector.reset()
    }

    /** Processes one chunk; returns the event, or null to keep capturing. */
    fun process(chunk: ByteArray): Event? {
        val probability = detector.process(toSamples(chunk))
        chunksSeen++
        if (!speechStarted) {
            if (probability >= speechThreshold) {
                speechStarted = true
                silentChunks = 0
                return Event.SPEECH_STARTED
            }
            return if (chunksSeen >= noSpeechChunks) Event.NO_SPEECH else null
        }
        if (probability >= speechThreshold) {
            silentChunks = 0
            return null
        }
        silentChunks++
        return if (silentChunks >= silenceChunks) Event.SPEECH_ENDED else null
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
