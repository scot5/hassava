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

/** Scriptable fake speaker: [play] suspends until [finishPlayback] or [stop]. */
internal class FakeAudioOutput : AudioOutput {
    val played = mutableListOf<String>()
    var stopCount = 0
    private var release = CompletableDeferred<Unit>()

    override suspend fun play(url: String) {
        played.add(url)
        release.await()
    }

    override fun stop() {
        stopCount++
        release.complete(Unit)
    }

    fun finishPlayback() {
        release.complete(Unit)
    }
}
