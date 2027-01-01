package hassava.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Scriptable fake microphone for voice-run unit tests. */
internal class FakeAudioInput : AudioInput {
    private val chunks = Channel<ByteArray>(Channel.UNLIMITED)
    var startCount = 0
    var stopCount = 0

    override fun start(): Flow<ByteArray> = flow {
        startCount++
        for (chunk in chunks) emit(chunk)
    }

    override fun stop() {
        stopCount++
        chunks.close()
    }

    suspend fun send(chunk: ByteArray) {
        chunks.send(chunk)
    }
}

/** Fake microphone that fails like a platform input without permission. */
internal class DeniedAudioInput : AudioInput {
    override fun start(): Flow<ByteArray> = flow {
        throw HaException(HaError.MicPermissionMissing)
    }

    override fun stop() {
        // Nothing to stop: start() always fails before any recording begins.
    }
}

/** Fake microphone whose recorder fails with an ordinary exception, like
 * AndroidAudioInput does when AudioRecord.read returns a negative value. */
internal class FailingAudioInput : AudioInput {
    override fun start(): Flow<ByteArray> = flow {
        throw IllegalStateException("AudioRecord.read failed: -3")
    }

    override fun stop() {
        // Nothing to stop: start() always fails before any recording begins.
    }
}

/** Fake microphone that fails on demand with an ordinary exception, so a
 * test can time the failure against the connection recovery. */
internal class FailOnCommandAudioInput : AudioInput {
    private val failSignal = CompletableDeferred<Throwable>()

    override fun start(): Flow<ByteArray> = flow {
        throw failSignal.await()
    }

    fun fail(error: Throwable) {
        failSignal.complete(error)
    }

    override fun stop() {
        // Nothing to stop: the flow ends by failing or by cancellation.
    }
}

/** Scriptable fake speaker: [play] suspends until [finishPlayback] or [stop]. */
internal class FakeAudioOutput : AudioOutput {
    val played = mutableListOf<String>()
    var stopCount = 0
    private var release = CompletableDeferred<Unit>()
    private var stopped = false

    /**
     * Optional hook at [play] entry, before the latched-stop check; tests use
     * it to interleave a retirement (cancel, stop, disconnect) with playback
     * startup.
     */
    var beforePlay: (suspend () -> Unit)? = null

    override suspend fun play(url: String) {
        beforePlay?.invoke()
        // Latched stop (spec 01): a retired run's queued reply never plays.
        if (stopped) return
        played.add(url)
        release.await()
    }

    override fun stop() {
        stopCount++
        stopped = true
        release.complete(Unit)
    }

    fun finishPlayback() {
        release.complete(Unit)
    }
}

/** Fake speaker that fails at [play], like a platform player without an output device. */
internal class FailingAudioOutput : AudioOutput {
    var stopCount = 0

    override suspend fun play(url: String) {
        throw IllegalStateException("no audio device")
    }

    override fun stop() {
        stopCount++
    }
}
