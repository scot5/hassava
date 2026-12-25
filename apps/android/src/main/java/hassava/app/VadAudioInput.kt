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

    override fun start(): Flow<ByteArray> = channelFlow {
        val noSpeechChunks = (noSpeechTimeoutMs + CHUNK_MS - 1) / CHUNK_MS
        val silenceChunks = (speechEndSilenceMs + CHUNK_MS - 1) / CHUNK_MS

        var chunksSeen = 0L
        var speechStarted = false
        var silentChunks = 0L
        var done = false
        val preSpeechBuffer = mutableListOf<ByteArray>()

        try {
            delegate.start().collect { chunk ->
                if (done) return@collect
                chunksSeen++
                val probability = detector.process(toSamples(chunk))

                if (probability >= speechThreshold) {
                    if (!speechStarted) {
                        // Speech onset: flush the buffered pre-speech chunks
                        // first so the opening words are not clipped.
                        speechStarted = true
                        for (buffered in preSpeechBuffer) send(buffered)
                        preSpeechBuffer.clear()
                    }
                    silentChunks = 0
                    send(chunk)
                } else if (speechStarted) {
                    silentChunks++
                    if (silentChunks >= silenceChunks) {
                        // Sustained silence after speech: stop the delegate,
                        // which completes its flow and thereby this one. The
                        // core then sends the end-of-speech byte.
                        done = true
                        delegate.stop()
                        return@collect
                    }
                    send(chunk)
                } else {
                    // No speech yet: buffer the chunk; if the timeout
                    // elapses, surface NoSpeechDetected without having sent
                    // any audio.
                    if (chunksSeen >= noSpeechChunks) {
                        throw HaException(HaError.NoSpeechDetected)
                    }
                    preSpeechBuffer.add(chunk)
                }
            }
        } finally {
            detector.close()
        }
    }

    override fun stop() {
        delegate.stop()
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

    private companion object {
        /** Chunk duration in ms: 100 ms at 16 kHz, 16-bit, mono (3200 bytes). */
        const val CHUNK_MS = 100L
    }
}
