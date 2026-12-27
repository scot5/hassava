package hassava.vad

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 100 ms of 16 kHz, 16-bit, mono PCM, like the app modules emit. */
private fun chunk(index: Int = 0) = ByteArray(3200) { if (it == 0) index.toByte() else 0 }

/** Scriptable [VadDetector]: returns the queued probabilities, then 0. */
private class FakeVadDetector(probabilities: List<Float>) : VadDetector {
    private val queue = ArrayDeque(probabilities)
    var resetCount = 0
    var closed = false

    override fun process(samples: ShortArray): Float =
        if (queue.isEmpty()) 0f else queue.removeFirst()

    override fun reset() {
        resetCount++
    }

    override fun close() {
        closed = true
    }
}

/**
 * Tests of the shared VAD decision state machine (issue #54): threshold
 * crossing, pre-speech buffering, the no-speech timeout, the silence
 * endpoint, and the push-to-talk mode where neither fires.
 */
class VadDecisionTest {

    @Test
    fun speechStartsWhenProbabilityCrossesThreshold() {
        val decision = VadDecision(FakeVadDetector(listOf(0.1f, 0.2f, 0.9f)))
        assertIs<VadDecision.Result.Buffer>(decision.process(chunk()))
        assertIs<VadDecision.Result.Buffer>(decision.process(chunk()))
        val result = decision.process(chunk())
        assertIs<VadDecision.Result.SpeechStarted>(result)
        assertTrue(decision.speechStarted)
    }

    @Test
    fun thresholdBoundaryCountsAsSpeech() {
        val decision = VadDecision(FakeVadDetector(listOf(0.5f)), speechThreshold = 0.5f)
        assertIs<VadDecision.Result.SpeechStarted>(decision.process(chunk()))
    }

    @Test
    fun preSpeechChunksAreBufferedAndFlushedOnSpeechOnset() {
        // 3 chunks of silence, then speech. The buffered silence comes
        // back in SpeechStarted.chunks so the opening words are not clipped.
        val decision = VadDecision(FakeVadDetector(List(3) { 0.1f } + List(5) { 0.9f }))
        repeat(3) { assertIs<VadDecision.Result.Buffer>(decision.process(chunk())) }
        val result = decision.process(chunk(3))
        assertIs<VadDecision.Result.SpeechStarted>(result)
        assertEquals(4, result.chunks.size, "3 buffered + the speech chunk")
        assertEquals(3, result.chunks.last()[0].toInt(), "speech chunk is last")
    }

    @Test
    fun noSpeechAfterTheTimeout() {
        // Default timeout: 5000 ms = 50 chunks of 100 ms.
        val decision = VadDecision(FakeVadDetector(List(60) { 0.1f }))
        repeat(49) { assertIs<VadDecision.Result.Buffer>(decision.process(chunk())) }
        assertIs<VadDecision.Result.NoSpeech>(decision.process(chunk()))
    }

    @Test
    fun endpointAfterTheSilenceWindow() {
        // Default endpoint: 2000 ms of silence = 20 chunks.
        val decision = VadDecision(FakeVadDetector(listOf(0.9f) + List(25) { 0.1f }))
        assertIs<VadDecision.Result.SpeechStarted>(decision.process(chunk()))
        repeat(19) { assertIs<VadDecision.Result.Send>(decision.process(chunk())) }
        assertIs<VadDecision.Result.Endpoint>(decision.process(chunk()))
    }

    @Test
    fun speechAgainResetsTheSilenceCount() {
        val probabilities =
            listOf(0.9f) + List(19) { 0.1f } + listOf(0.8f) + List(25) { 0.1f }
        val decision = VadDecision(FakeVadDetector(probabilities))
        assertIs<VadDecision.Result.SpeechStarted>(decision.process(chunk()))
        repeat(19) { assertIs<VadDecision.Result.Send>(decision.process(chunk())) }
        assertIs<VadDecision.Result.Send>(decision.process(chunk())) // speech again
        repeat(19) { assertIs<VadDecision.Result.Send>(decision.process(chunk())) }
        assertIs<VadDecision.Result.Endpoint>(decision.process(chunk()))
    }

    @Test
    fun speechChunksAfterOnsetAreSendResults() {
        val decision = VadDecision(FakeVadDetector(List(5) { 0.9f }))
        assertIs<VadDecision.Result.SpeechStarted>(decision.process(chunk(0)))
        for (i in 1 until 5) {
            val result = decision.process(chunk(i))
            assertIs<VadDecision.Result.Send>(result)
            assertEquals(i, result.chunk[0].toInt())
        }
    }

    @Test
    fun pushToTalkModeDisablesEndpointAndNoSpeechTimeout() {
        // autoEndpointEnabled = false: neither the silence endpoint nor the
        // no-speech timeout fires; recording continues until external stop.
        val decision = VadDecision(FakeVadDetector(List(60) { 0.1f } + List(5) { 0.9f }))
        decision.autoEndpointEnabled = false

        // 60 chunks of silence (past the 5 s timeout): all Buffer, no NoSpeech.
        repeat(60) { assertIs<VadDecision.Result.Buffer>(decision.process(chunk())) }
        assertFalse(decision.speechStarted)

        // Speech after the long silence is still detected.
        assertIs<VadDecision.Result.SpeechStarted>(decision.process(chunk()))

        // 30 chunks of silence after speech (past the 2 s endpoint): all
        // Send, no Endpoint.
        repeat(30) { assertIs<VadDecision.Result.Send>(decision.process(chunk())) }
    }

    @Test
    fun pushToTalkModeCapsThePreSpeechBuffer() {
        // In push-to-talk mode the buffer is capped at the no-speech window;
        // further silent chunks are dropped, not buffered without bound.
        // chunksSeen is incremented before the window check, so with a 50-chunk
        // window (5 s), chunks 0-48 are buffered (49 chunks) and chunk 49
        // onward is dropped.
        val decision = VadDecision(FakeVadDetector(List(60) { 0.1f } + listOf(0.9f)))
        decision.autoEndpointEnabled = false
        repeat(60) { decision.process(chunk()) }
        val result = decision.process(chunk(60))
        assertIs<VadDecision.Result.SpeechStarted>(result)
        assertEquals(50, result.chunks.size, "49 buffered + the speech chunk")
    }

    @Test
    fun noPreSpeechBufferingWhenDisabled() {
        // The watch sets bufferPreSpeech = false: silent chunks before
        // speech are dropped, and SpeechStarted carries only the speech
        // chunk (RaiseAudioInput buffers the audio separately).
        val decision = VadDecision(
            FakeVadDetector(List(3) { 0.1f } + listOf(0.9f)),
            bufferPreSpeech = false,
        )
        repeat(3) { assertIs<VadDecision.Result.Buffer>(decision.process(chunk())) }
        val result = decision.process(chunk(3))
        assertIs<VadDecision.Result.SpeechStarted>(result)
        assertEquals(1, result.chunks.size, "only the speech chunk, nothing buffered")
    }
}
