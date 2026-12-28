package hassava.vad

/**
 * On-device voice activity detection (issue #37, shared since issue #54).
 * Implementations process PCM chunks (16 kHz, 16-bit, mono) and return a
 * speech probability. The phone app's `VadAudioInput` uses it to end a
 * voice run on silence or to surface
 * [hassava.core.HaError.NoSpeechDetected]; the watch app's `RaiseVad` uses
 * it to tell speech from silence on a raise.
 *
 * Use a fresh instance per run, like any [hassava.core.AudioInput]: a run
 * retires the previous run's endpoints, and sharing one detector between
 * runs would let that retirement carry state into the new run. (The watch
 * reuses one detector across raise sessions and calls [reset] between
 * them.)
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
