package hassava.vad

/**
 * The shared VAD decision state machine (issue #54). Captures the common
 * logic of the phone's `VadAudioInput.VadState` (issue #37) and the watch's
 * `RaiseVad` (issue #49): speech threshold crossing, no-speech timeout,
 * endpoint silence window, pre-speech buffering, and PCM byte-to-sample
 * conversion. Each app module adapts the [Result] to its own integration
 * pattern instead of owning a full copy of the logic.
 *
 * Timing is measured in chunks (each chunk is 100 ms at 16 kHz, 16-bit,
 * mono), so the windows are approximate to within one chunk.
 *
 * @param bufferPreSpeech when true, silent chunks before speech onset are
 *   buffered and returned in [Result.SpeechStarted.chunks] so the opening
 *   words are not clipped (the phone wraps `AudioInput` and sends them).
 *   When false they are dropped (the watch buffers them in
 *   `RaiseAudioInput` instead).
 */
class VadDecision(
    private val detector: VadDetector,
    private val speechThreshold: Float = 0.5f,
    noSpeechTimeoutMs: Long = 5000,
    endpointSilenceMs: Long = 2000,
    chunkMs: Long = 100,
    private val bufferPreSpeech: Boolean = true,
) {

    /**
     * When false (push-to-talk, issue #38), the silence endpoint and the
     * no-speech timeout do not fire; recording continues until an external
     * stop. The pre-speech buffer is still capped at the no-speech window.
     * @Volatile because it is set from the UI thread while [process] runs
     * on the capture thread.
     */
    @Volatile
    var autoEndpointEnabled: Boolean = true

    private val noSpeechChunks = (noSpeechTimeoutMs + chunkMs - 1) / chunkMs
    private val silenceChunks = (endpointSilenceMs + chunkMs - 1) / chunkMs
    private var chunksSeen = 0L
    private var silentChunks = 0L
    private val preSpeechBuffer = mutableListOf<ByteArray>()

    /** True once speech has been detected. */
    var speechStarted = false
        private set

    /** What the caller should do with a processed chunk. */
    sealed interface Result {
        /**
         * Speech onset: [chunks] are the buffered pre-speech chunks (when
         * [bufferPreSpeech]) plus this chunk, to send first so the opening
         * words are not clipped.
         */
        data class SpeechStarted(val chunks: List<ByteArray>) : Result

        /** A chunk to send downstream (speech, or silence after speech). */
        data class Send(val chunk: ByteArray) : Result

        /** Pre-speech silence within the timeout: buffered or dropped. */
        data object Buffer : Result

        /** Sustained silence after speech; the endpoint fired (only when
         * [autoEndpointEnabled]). */
        data object Endpoint : Result

        /** The no-speech timeout elapsed (only when [autoEndpointEnabled]). */
        data object NoSpeech : Result
    }

    /** Processes one chunk; returns what the caller should do with it. */
    fun process(chunk: ByteArray): Result {
        chunksSeen++
        val probability = detector.process(toSamples(chunk))
        return when {
            probability >= speechThreshold -> onSpeech(chunk)
            speechStarted -> onSilenceAfterSpeech(chunk)
            else -> onSilenceBeforeSpeech(chunk)
        }
    }

    /** Speech detected: flush any buffered pre-speech chunks, then this one. */
    private fun onSpeech(chunk: ByteArray): Result {
        silentChunks = 0
        if (!speechStarted) {
            speechStarted = true
            val buffered = if (bufferPreSpeech) preSpeechBuffer.toList() else emptyList()
            preSpeechBuffer.clear()
            return Result.SpeechStarted(buffered + chunk)
        }
        return Result.Send(chunk)
    }

    /** Silence after speech: count it; fire the endpoint at the silence
     * window when auto-endpointing, keep sending otherwise (push-to-talk,
     * issue #38). */
    private fun onSilenceAfterSpeech(chunk: ByteArray): Result {
        silentChunks++
        return if (autoEndpointEnabled && silentChunks >= silenceChunks) {
            Result.Endpoint
        } else {
            Result.Send(chunk)
        }
    }

    /** Silence before any speech: buffer, or fail at the no-speech timeout
     * when auto-endpointing. In push-to-talk mode (issue #38 review) the
     * timeout does not apply; the buffer is capped at the timeout window
     * and further silent chunks are dropped, so the opening words are not
     * clipped when speech finally starts. */
    private fun onSilenceBeforeSpeech(chunk: ByteArray): Result {
        if (chunksSeen >= noSpeechChunks) {
            return if (autoEndpointEnabled) Result.NoSpeech else Result.Buffer
        }
        if (bufferPreSpeech) {
            preSpeechBuffer.add(chunk)
        }
        return Result.Buffer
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
