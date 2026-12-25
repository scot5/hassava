@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [VadAudioInput] (issue #37): speech-then-silence completes
 * the flow, the no-speech timeout surfaces [HaError.NoSpeechDetected], and
 * speech resuming within the silence window does not complete the flow.
 *
 * The detector is a fake returning scripted probabilities; the delegate is
 * a fake emitting 100 ms chunks until stopped. Timing is measured in chunks
 * (100 ms each), so 2 s of silence is 20 chunks and 5 s is 50 chunks.
 */
class VadAudioInputTest {

    @Test
    fun speechThenSilenceCompletesFlow() = runTest {
        // 5 chunks of speech, then 25 chunks of silence (2.5 s > 2 s window).
        val probabilities = List(5) { 0.9f } + List(25) { 0.1f }
        val detector = FakeVadDetector(probabilities)
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        input.start().collect { received.add(it) }

        // Speech onset at chunk 0 flushes the (empty) pre-speech buffer;
        // chunks 0-4 are speech, chunks 5-24 are sent as trailing silence.
        // Chunk 24 crosses the 20-chunk silence threshold: the wrapper stops
        // the delegate and completes the flow without sending chunk 24.
        assertEquals(24, received.size, "flow completes after 2 s of silence")
        assertTrue(delegate.stopped, "delegate is stopped on silence")
        assertTrue(detector.closed, "detector is closed when the flow ends")
    }

    @Test
    fun noSpeechTimeoutSurfacesNoSpeechDetected() = runTest {
        // 60 chunks of continuous silence (6 s > 5 s timeout).
        val detector = FakeVadDetector(List(60) { 0.1f })
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val error = assertFailsWith<HaException> {
            input.start().collect { }
        }
        assertEquals(HaError.NoSpeechDetected, error.error)
        assertTrue(detector.closed, "detector is closed on error")
    }

    @Test
    fun speechResumingWithinSilenceWindowDoesNotComplete() = runTest {
        // Speech (5), silence (10 = 1 s < 2 s), speech again (5), then
        // silence (25 = 2.5 s > 2 s). The silence counter resets when speech
        // resumes, so the flow completes only after the second silence run.
        val probabilities =
            List(5) { 0.9f } + List(10) { 0.1f } + List(5) { 0.9f } + List(25) { 0.1f }
        val detector = FakeVadDetector(probabilities)
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        input.start().collect { received.add(it) }

        // Chunks 0-19 are sent (speech + first silence run + speech again).
        // Chunks 20-39 are the second silence run; chunk 39 crosses the
        // 20-chunk threshold and is not sent.
        assertEquals(39, received.size, "silence counter resets on speech resume")
        assertTrue(delegate.stopped)
        assertTrue(detector.closed)
    }

    @Test
    fun preSpeechChunksAreBufferedAndFlushedOnSpeechOnset() = runTest {
        // 3 chunks of silence, then speech. The buffered silence is sent
        // first so the opening words are not clipped.
        val probabilities = List(3) { 0.1f } + List(5) { 0.9f } + List(25) { 0.1f }
        val detector = FakeVadDetector(probabilities)
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        input.start().collect { received.add(it) }

        // 3 buffered + 5 speech + 19 trailing silence (chunk 27 crosses the
        // 20-chunk threshold and is not sent) = 27 chunks.
        assertEquals(27, received.size)
        assertTrue(delegate.stopped)
    }

    @Test
    fun stopDelegatesToUnderlyingInput() = runTest {
        val detector = FakeVadDetector(List(100) { 0.9f })
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        input.stop()

        assertTrue(delegate.stopped, "stop() delegates to the wrapped input")
    }
}

/** Fake detector returning scripted probabilities, one per chunk. */
private class FakeVadDetector(private val script: List<Float>) : VadDetector {
    private var index = 0
    var closed = false

    override fun process(samples: ShortArray): Float {
        val result = script.getOrElse(index) { 0f }
        index++
        return result
    }

    override fun reset() {
        index = 0
    }

    override fun close() {
        closed = true
    }
}

/**
 * Fake microphone emitting 100 ms chunks (3200 bytes of silence) until
 * [stop] is called, then completing the flow.
 */
private class FakeChunkedAudioInput : AudioInput {
    var stopped = false

    override fun start(): Flow<ByteArray> = flow {
        while (!stopped) {
            emit(ByteArray(3200))
        }
    }

    override fun stop() {
        stopped = true
    }
}
