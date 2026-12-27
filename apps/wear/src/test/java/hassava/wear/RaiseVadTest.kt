package hassava.wear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 100 ms of 16 kHz, 16-bit, mono PCM, like [WearAudioInput] emits. */
private fun chunk() = ByteArray(3200)

/**
 * Tests of the raise-to-talk VAD state machine (issue #49): speech onset,
 * the no-speech window, the silence endpoint and detector reset.
 */
class RaiseVadTest {

    @Test
    fun speechStartsWhenProbabilityCrossesThreshold() {
        val vad = RaiseVad(FakeVadDetector(listOf(0.1f, 0.2f, 0.9f)))
        assertNull(vad.process(chunk()))
        assertNull(vad.process(chunk()))
        assertEquals(RaiseVad.Event.SPEECH_STARTED, vad.process(chunk()))
        assertTrue(vad.speechStarted)
    }

    @Test
    fun thresholdBoundaryCountsAsSpeech() {
        val vad = RaiseVad(FakeVadDetector(listOf(0.5f)), speechThreshold = 0.5f)
        assertEquals(RaiseVad.Event.SPEECH_STARTED, vad.process(chunk()))
    }

    @Test
    fun noSpeechAfterTheWindow() {
        // Default window: 2000 ms = 20 chunks of 100 ms.
        val vad = RaiseVad(FakeVadDetector(List(25) { 0.1f }))
        repeat(19) { assertNull(vad.process(chunk())) }
        assertEquals(RaiseVad.Event.NO_SPEECH, vad.process(chunk()))
    }

    @Test
    fun speechEndedAfterTheSilenceWindow() {
        // Default endpoint: 2000 ms of silence = 20 chunks.
        val vad = RaiseVad(FakeVadDetector(listOf(0.9f) + List(25) { 0.1f }))
        assertEquals(RaiseVad.Event.SPEECH_STARTED, vad.process(chunk()))
        repeat(19) { assertNull(vad.process(chunk())) }
        assertEquals(RaiseVad.Event.SPEECH_ENDED, vad.process(chunk()))
    }

    @Test
    fun speechAgainResetsTheSilenceCount() {
        val probabilities =
            listOf(0.9f) + List(19) { 0.1f } + listOf(0.8f) + List(25) { 0.1f }
        val vad = RaiseVad(FakeVadDetector(probabilities))
        assertEquals(RaiseVad.Event.SPEECH_STARTED, vad.process(chunk()))
        repeat(19) { assertNull(vad.process(chunk())) }
        assertNull(vad.process(chunk())) // speech again
        repeat(19) { assertNull(vad.process(chunk())) }
        assertEquals(RaiseVad.Event.SPEECH_ENDED, vad.process(chunk()))
    }

    @Test
    fun detectorIsResetOnCreation() {
        val detector = FakeVadDetector(listOf(0.9f))
        RaiseVad(detector)
        assertEquals(1, detector.resetCount)
    }
}
