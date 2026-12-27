package hassava.wear

/**
 * On-device voice activity detection (issue #37), mirrored from
 * [hassava.app.VadDetector] in the phone app so the watch module can run
 * Silero VAD without depending on the phone module. Implementations process
 * PCM chunks (16 kHz, 16-bit, mono) and return a speech probability;
 * [RaiseVad] uses it to tell speech from silence on a raise.
 *
 * A follow-up issue tracks sharing this interface and [SileroVadDetector]
 * between the app modules instead of mirroring them.
 */
interface VadDetector {
    /**
     * Processes one chunk of PCM samples and returns the speech probability
     * (0.0 = silence, 1.0 = speech). The chunk size is the caller's; the
     * implementation buffers internally if the model needs smaller blocks.
     */
    fun process(samples: ShortArray): Float

    /** Clears carried state (model hidden state, buffered samples). */
    fun reset()

    /** Releases resources (the TFLite interpreter). */
    fun close()
}
