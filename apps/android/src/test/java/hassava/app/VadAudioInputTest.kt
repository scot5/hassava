@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import hassava.vad.VadDetector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
 * a fake emitting 100 ms chunks until stopped. Each chunk carries its index
 * in the first byte so tests can assert order and identity. Timing is
 * measured in chunks (100 ms each), so 2 s of silence is 20 chunks and 5 s
 * is 50 chunks.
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
        // chunks 0-4 are speech, chunks 5-23 are sent as trailing silence.
        // Chunk 24 crosses the 20-chunk silence threshold: the wrapper stops
        // the delegate and completes the flow without sending chunk 24.
        assertEquals(24, received.size, "flow completes after 2 s of silence")
        assertEquals((0 until 24).toList(), received.chunkIndices(), "chunks in order")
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
        // Chunks 20-38 are the second silence run; chunk 39 crosses the
        // 20-chunk threshold and is not sent.
        assertEquals(39, received.size, "silence counter resets on speech resume")
        assertEquals((0 until 39).toList(), received.chunkIndices(), "chunks in order")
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
        // 20-chunk threshold and is not sent) = 27 chunks, in order.
        assertEquals(27, received.size)
        assertEquals((0 until 27).toList(), received.chunkIndices(), "chunks in order")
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

    @Test
    fun externalStopWithoutSpeechSurfacesNoSpeechDetected() = runTest {
        // Push-to-talk release before any speech: the VAD caught no speech,
        // so the wrapper throws NoSpeechDetected instead of sending silence
        // to HA (issue #38).
        val detector = FakeVadDetector(List(100) { 0.1f })
        val delegate = DelayedChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val error = async {
            assertFailsWith<HaException> {
                input.start().collect { }
            }
        }
        // Let a few silent chunks through, then release the finger.
        advanceTimeBy(350)
        input.stop()

        val exception = error.await()
        assertEquals(HaError.NoSpeechDetected, exception.error)
        assertTrue(delegate.stopped)
    }

    @Test
    fun externalStopAfterSpeechCompletesNormally() = runTest {
        // Push-to-talk release after speech was detected: the flow completes
        // normally (the core sends the end-of-speech byte), no error.
        val detector = FakeVadDetector(List(5) { 0.9f } + List(100) { 0.1f })
        val delegate = DelayedChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        val collectJob = async {
            input.start().collect { received.add(it) }
        }
        // Let the speech chunks through (5 chunks at 100ms each = 500ms),
        // then release the finger.
        advanceTimeBy(550)
        input.stop()
        collectJob.await()

        assertTrue(received.isNotEmpty(), "speech chunks were sent")
        assertTrue(delegate.stopped)
    }

    @Test
    fun silenceStopIsTerminalQueuedSpeechIsNotForwarded() = runTest {
        // Speech (5), then silence reaching the 20-chunk threshold at chunk
        // 24, then more speech (chunks 25-29) already buffered by the
        // delegate. The done flag must prevent the buffered speech from
        // being forwarded even though the delegate keeps emitting after
        // stop() (simulating AndroidAudioInput's buffered channelFlow).
        val probabilities =
            List(5) { 0.9f } + List(20) { 0.1f } + List(5) { 0.9f }
        val detector = FakeVadDetector(probabilities)
        // Emits all 30 chunks regardless of stop(): chunks 25-29 are the
        // buffered audio that must not reach the core.
        val delegate = BufferedFakeChunkedAudioInput(totalChunks = 30)
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        input.start().collect { received.add(it) }

        // Only chunks 0-23 are sent; the stop at chunk 24 is terminal, so the
        // buffered speech at chunks 25-29 never reaches the core.
        assertEquals(24, received.size, "no audio after the VAD endpoint")
        assertEquals((0 until 24).toList(), received.chunkIndices(), "chunks in order")
        assertTrue(delegate.stopped)
    }

    @Test
    fun autoEndpointDisabledKeepsRecordingThroughSilence() = runTest {
        // Push-to-talk mode (issue #38 review): the gesture crossed the hold
        // threshold, so automatic silence endpointing is disabled. Speech
        // followed by silence must not end the run; recording continues
        // until stop() is called.
        val probabilities = List(5) { 0.9f } + List(30) { 0.1f }
        val detector = FakeVadDetector(probabilities)
        val delegate = DelayedChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)
        input.autoEndpointEnabled = false

        val received = mutableListOf<ByteArray>()
        val collectJob = async { input.start().collect { received.add(it) } }
        // Let speech (5 chunks) and 25 chunks of silence through: 30 chunks
        // at 100 ms each = 3 s, well past the 2 s silence window that would
        // normally end the run.
        advanceTimeBy(3_100)
        input.stop()
        collectJob.await()

        assertTrue(received.size >= 30, "silence does not end the run in push-to-talk mode")
        assertTrue(delegate.stopped)
        assertTrue(detector.closed, "detector is closed after stop")
    }

    @Test
    fun stopBeforeStartClosesDetector() = runTest {
        // Issue #38 review: the core calls stop() in runVoice's finally even
        // when cancellation arrived before stt-start, so start() never ran.
        // The detector must still be closed to avoid leaking the TFLite
        // interpreter.
        val detector = FakeVadDetector(List(10) { 0.1f })
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        input.stop()

        assertTrue(detector.closed, "detector is closed when stop precedes start")
        assertTrue(delegate.stopped)
    }

    @Test
    fun stopBeforeStartThenStartCompletesWithoutNoSpeechDetected() = runTest {
        // Issue #67: a voice run started while the connection is down waits
        // in the core's awaitConnected(). The user releases the hold button,
        // calling stop() before start(). When the connection recovers, the
        // core calls start(): the flow must complete silently (like the
        // pre-VAD AndroidAudioInput's pendingStops mechanism), not throw
        // NoSpeechDetected.
        val detector = FakeVadDetector(List(10) { 0.1f })
        val delegate = FakeChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)

        // User releases the button while the run waits for the connection.
        input.stop()

        // Connection recovers; the core calls start(). The delegate was
        // already stopped, so its flow completes immediately. The wrapper
        // must not surface NoSpeechDetected.
        val received = mutableListOf<ByteArray>()
        input.start().collect { received.add(it) }

        assertTrue(received.isEmpty(), "no audio is sent when stop precedes start")
        assertTrue(detector.closed, "detector is closed")
    }

    @Test
    fun stopInTheGapBeforeSessionRegistrationCompletesSilently() = runTest {
        // PR #68 review: the wrapper's flow has started (flowStarted = true)
        // but the delegate has not registered its recorder session yet (the
        // IO dispatcher hop in AndroidAudioInput). A stop in that gap is a
        // stop before recording (issue #67), not a release during capture:
        // the flow must complete silently, not throw NoSpeechDetected.
        val detector = FakeVadDetector(List(10) { 0.1f })
        val delegate = SessionFakeAudioInput()
        val input = VadAudioInput(delegate, detector)

        val received = mutableListOf<ByteArray>()
        val collectJob = async { input.start().collect { received.add(it) } }
        runCurrent() // the wrapper's flow starts; the delegate suspends pre-registration
        input.stop() // the finger is released in the gap
        delegate.registerSession()
        collectJob.await() // completes normally: no HaException

        assertTrue(received.isEmpty(), "no audio is sent")
        assertTrue(detector.closed, "detector is closed")
    }

    @Test
    fun stopAfterRegistrationBeforeFirstChunkSurfacesNoSpeechDetected() = runTest {
        // Issue #38 preservation case (PR #68 review): the session was
        // registered and stopped before its first read, which also yields
        // zero chunks. Chunk count cannot separate this from a stop before
        // registration, so the delegate's report decides: a stop that
        // reached a registered session is a release during capture and must
        // still surface NoSpeechDetected when no speech was detected.
        val detector = FakeVadDetector(List(10) { 0.1f })
        val delegate = SessionFakeAudioInput()
        val input = VadAudioInput(delegate, detector)

        val error = async {
            assertFailsWith<HaException> {
                input.start().collect { }
            }
        }
        runCurrent() // the wrapper's flow starts; the delegate suspends pre-registration
        delegate.registerSession() // the session is registered
        input.stop() // released before the producer read a single chunk
        runCurrent()

        val exception = error.await()
        assertEquals(HaError.NoSpeechDetected, exception.error)
        assertTrue(detector.closed, "detector is closed on error")
    }

    @Test
    fun externalStopFlagIsSetBeforeTheDelegateCanComplete() = runTest {
        // PR #68 review follow-up: the external-stop flag must be written
        // before delegate.stop(), so any completion the stop causes observes
        // it on the flow thread. The fake completes its flow the moment stop()
        // lands, with no chunk read; the check must still see the stop and
        // surface NoSpeechDetected (issue #38).
        val detector = FakeVadDetector(List(10) { 0.1f })
        val delegate = ImmediateStopFakeAudioInput()
        val input = VadAudioInput(delegate, detector)

        val error = async {
            assertFailsWith<HaException> {
                input.start().collect { }
            }
        }
        runCurrent() // the wrapper's flow starts; the delegate suspends
        input.stop() // the flag is written before the delegate completes
        runCurrent()

        val exception = error.await()
        assertEquals(HaError.NoSpeechDetected, exception.error)
        assertTrue(detector.closed, "detector is closed on error")
    }

    @Test
    fun completionCheckObservesStopWhileDelegateStopIsBlocked() = runBlocking {
        // PR #68 review follow-up: force the interleaving single-threaded
        // tests cannot express — the collector runs the completion check
        // while delegate.stop() is still blocked. The external-stop flag is
        // written before delegating, so the check must observe it and surface
        // NoSpeechDetected (issue #38). With the flag written after
        // delegate.stop() returns, the check would miss it and complete
        // silently. Latches force the ordering; timeouts only guard hangs.
        val flowStarted = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val delegate = object : AudioInput {
            private val stopped = CompletableDeferred<Unit>()

            override fun start(): Flow<ByteArray> = flow {
                flowStarted.countDown()
                stopped.await()
            }

            override fun stop() {
                stopped.complete(Unit) // the collector can now run the check
                stopEntered.countDown()
                // stop() stays blocked until the test releases it.
                check(releaseStop.await(5, TimeUnit.SECONDS)) { "stop() was not released in time" }
            }
        }
        val detector = FakeVadDetector(List(10) { 0.1f })
        val input = VadAudioInput(delegate, detector)
        val outcome = CompletableDeferred<Throwable?>()
        val collector = launch(Dispatchers.Default) {
            outcome.complete(runCatching { input.start().collect { } }.exceptionOrNull())
        }
        check(flowStarted.await(5, TimeUnit.SECONDS)) { "delegate flow did not start" }
        val stopper = launch(Dispatchers.Default) { input.stop() }
        check(stopEntered.await(5, TimeUnit.SECONDS)) { "stop() did not reach the delegate" }
        // The collector runs the completion check now, while stop() is still
        // blocked inside the delegate.
        val thrown = withTimeout(5_000) { outcome.await() }
        releaseStop.countDown()
        stopper.join()
        collector.join()
        assertTrue(
            thrown is HaException && thrown.error == HaError.NoSpeechDetected,
            "expected NoSpeechDetected while stop() is blocked, got $thrown",
        )
        assertTrue(detector.closed, "detector is closed on error")
    }

    @Test
    fun noSpeechTimeoutDoesNotFireInPushToTalkMode() = runTest {
        // Issue #38 review: in push-to-talk mode (autoEndpointEnabled =
        // false), the 5 s no-speech timeout must not end the run. The user
        // may hold the button silently for any length before speaking.
        // 60 chunks of silence (6 s > 5 s timeout) followed by speech must
        // not throw; the speech is sent when it arrives.
        val probabilities = List(60) { 0.1f } + List(5) { 0.9f }
        val detector = FakeVadDetector(probabilities)
        val delegate = DelayedChunkedAudioInput()
        val input = VadAudioInput(delegate, detector)
        input.autoEndpointEnabled = false

        val received = mutableListOf<ByteArray>()
        val collectJob = async { input.start().collect { received.add(it) } }
        // Let 6 s of silence through (past the 5 s timeout that would fire
        // in tap mode), then 0.5 s of speech.
        advanceTimeBy(6_600)
        input.stop()
        collectJob.await()

        // The timeout did not fire: speech after 6 s of silence was
        // detected and sent (the pre-speech buffer flushed + speech chunks).
        assertTrue(received.isNotEmpty(), "speech after long silence is sent in push-to-talk mode")
        assertTrue(delegate.stopped)
        assertTrue(detector.closed)
    }
}

/** Extracts the chunk index (first byte) from each received chunk. */
private fun List<ByteArray>.chunkIndices(): List<Int> = map { it[0].toInt() }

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
 * Fake microphone emitting 100 ms chunks (3200 bytes) until [stop] is
 * called, then completing the flow. The first byte of each chunk is the
 * chunk index, so tests can assert order and identity.
 */
private class FakeChunkedAudioInput : AudioInput {
    var stopped = false

    override fun start(): Flow<ByteArray> = flow {
        var index = 0
        while (!stopped) {
            emit(ByteArray(3200) { if (it == 0) index.toByte() else 0 })
            index++
        }
    }

    override fun stop() {
        stopped = true
    }
}

/**
 * Fake microphone that delays 100 ms between chunks, so tests can call
 * [stop] from outside while the flow is actively collecting (issue #38:
 * external stop during push-to-talk). The first byte of each chunk is the
 * chunk index.
 */
private class DelayedChunkedAudioInput : AudioInput {
    var stopped = false

    override fun start(): Flow<ByteArray> = flow {
        var index = 0
        while (!stopped) {
            emit(ByteArray(3200) { if (it == 0) index.toByte() else 0 })
            index++
            delay(100)
        }
    }

    override fun stop() {
        stopped = true
    }
}

/**
 * Fake microphone that emits a fixed number of chunks regardless of
 * [stop], simulating the buffered channelFlow of [AndroidAudioInput]:
 * chunks already read from the recorder can still be delivered after
 * stop() sets the recording flag. Used to verify that VadAudioInput's
 * done flag makes the silence stop terminal.
 */
private class BufferedFakeChunkedAudioInput(private val totalChunks: Int) : AudioInput {
    var stopped = false

    override fun start(): Flow<ByteArray> = flow {
        for (index in 0 until totalChunks) {
            emit(ByteArray(3200) { if (it == 0) index.toByte() else 0 })
        }
    }

    override fun stop() {
        stopped = true
    }
}

/**
 * Fake microphone that mimics [AndroidAudioInput]'s session registration
 * (PR #68 review): [start] suspends before the session exists — the IO
 * dispatcher hop — and a [stop] that arrives before registration makes the
 * flow complete with [StopBeforeStartSignal], like the pendingStops path.
 * Tests use it to time a stop against the registration.
 */
private class SessionFakeAudioInput : AudioInput {
    private val sessionRegistered = CompletableDeferred<Unit>()
    private var stopped = false
    private var pendingStop = false

    /** Registers the session, letting a suspended [start] proceed. */
    fun registerSession() {
        sessionRegistered.complete(Unit)
    }

    override fun start(): Flow<ByteArray> = flow {
        sessionRegistered.await()
        // A stop that arrived before registration signals it, like
        // AndroidAudioInput consuming a pending stop.
        if (pendingStop) throw StopBeforeStartSignal()
        while (!stopped) {
            emit(ByteArray(3200))
            delay(100)
        }
    }

    override fun stop() {
        if (sessionRegistered.isCompleted) {
            stopped = true
        } else {
            pendingStop = true
        }
    }
}

/**
 * Fake microphone whose flow completes as soon as [stop] lands, without
 * emitting any chunk. Used to pin the ordering of the external-stop flag
 * against the completion check (PR #68 review follow-up).
 */
private class ImmediateStopFakeAudioInput : AudioInput {
    private val stopped = CompletableDeferred<Unit>()

    override fun start(): Flow<ByteArray> = flow {
        stopped.await()
    }

    override fun stop() {
        stopped.complete(Unit)
    }
}
