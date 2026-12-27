@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.wear

import hassava.core.AudioInput
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Channel-based microphone fake that stays open until [stop]. */
private class ScriptedInput : AudioInput {
    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    var stopped = false

    override fun start(): Flow<ByteArray> = chunks.receiveAsFlow()

    override fun stop() {
        stopped = true
        chunks.close()
    }

    suspend fun emit(bytes: ByteArray) {
        chunks.send(bytes)
    }
}

/**
 * Tests of [RaiseAudioInput] (issue #49): audio captured at the raise is
 * buffered and replayed first when the core eventually collects [start],
 * a stop before that still delivers the buffered audio, every chunk reaches
 * the VAD listener, and a full buffer aborts the capture instead of growing
 * without bound.
 */
class RaiseAudioInputTest {

    @Test
    fun startReplaysBufferedChunksThenLiveOnes() = runTest {
        val delegate = ScriptedInput()
        val input = RaiseAudioInput(delegate, backgroundScope, { })
        input.open()
        delegate.emit(byteArrayOf(1))
        delegate.emit(byteArrayOf(2))
        runCurrent()

        // The core calls start() only once HA is ready for audio.
        val collected = mutableListOf<List<Byte>>()
        val job = launch { input.start().collect { collected.add(it.toList()) } }
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), collected)

        delegate.emit(byteArrayOf(3))
        runCurrent()
        assertEquals(
            listOf(listOf<Byte>(1), listOf<Byte>(2), listOf<Byte>(3)),
            collected,
        )

        input.stop()
        runCurrent()
        assertTrue(job.isCompleted)
    }

    @Test
    fun stopBeforeStartStillDeliversBufferedAudio() = runTest {
        val delegate = ScriptedInput()
        val input = RaiseAudioInput(delegate, backgroundScope, { })
        input.open()
        delegate.emit(byteArrayOf(1))
        runCurrent()

        // The user finished speaking before the connection was up (owner
        // decision 2026-12-27: the transmission stays pending).
        input.stop()
        runCurrent()

        val collected = mutableListOf<List<Byte>>()
        input.start().collect { collected.add(it.toList()) }
        assertEquals(listOf(listOf<Byte>(1)), collected)
    }

    @Test
    fun everyChunkGoesToTheChunkListener() = runTest {
        val delegate = ScriptedInput()
        val seen = mutableListOf<List<Byte>>()
        val input = RaiseAudioInput(delegate, backgroundScope, { seen.add(it.toList()) })
        input.open()
        delegate.emit(byteArrayOf(1))
        delegate.emit(byteArrayOf(2))
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), seen)
        input.stop()
        runCurrent()
    }

    @Test
    fun fullBufferAbortsCapture() = runTest {
        val delegate = ScriptedInput()
        val input = RaiseAudioInput(delegate, backgroundScope, {}, maxBufferedChunks = 2)
        input.open()
        delegate.emit(byteArrayOf(1))
        delegate.emit(byteArrayOf(2))
        delegate.emit(byteArrayOf(3)) // buffer full, no collector: abort
        runCurrent()

        assertTrue(delegate.stopped)
        val collected = mutableListOf<List<Byte>>()
        input.start().collect { collected.add(it.toList()) }
        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), collected)
    }

    @Test
    fun captureFailureReportsTheErrorAndClosesTheChannel() = runTest {
        val delegate = object : AudioInput {
            override fun start(): Flow<ByteArray> = flow { throw IllegalStateException("recorder failed") }
            override fun stop() {
                // No-op: the fake flow throws before any recording starts.
            }
        }
        val errors = mutableListOf<Throwable>()
        val input = RaiseAudioInput(delegate, backgroundScope, {}, onError = { errors.add(it) })
        input.open()
        runCurrent()

        assertEquals(1, errors.size)
        assertEquals("recorder failed", errors[0].message)
        // The closed channel completes any collector immediately.
        val collected = mutableListOf<List<Byte>>()
        input.start().collect { collected.add(it.toList()) }
        assertEquals(emptyList(), collected)
    }

    @Test
    fun chunkAcceptedBeforeAStopDuringTheCallbackIsStillBuffered() = runTest {
        val delegate = ScriptedInput()
        lateinit var input: RaiseAudioInput
        // A wrist drop inside the VAD callback closes the microphone
        // (closeMic calls stop) while the chunk is being processed.
        input = RaiseAudioInput(delegate, backgroundScope, { input.stop() })
        input.open()
        delegate.emit(byteArrayOf(1))
        runCurrent()

        // The chunk was accepted before the stop: it must still reach the
        // run instead of being discarded (CodeRabbit review, PR #56).
        val collected = mutableListOf<List<Byte>>()
        input.start().collect { collected.add(it.toList()) }
        assertEquals(listOf(listOf<Byte>(1)), collected)
    }
}
