package hassava.wear

import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaFrame
import hassava.core.HaTransport
import hassava.core.HaTransportFactory
import hassava.core.SecureStore
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow

/** In-memory SecureStore for ViewModel unit tests. */
class FakeStore : SecureStore {
    val map = mutableMapOf<String, String>()

    override suspend fun get(key: String): String? = map[key]

    override suspend fun put(key: String, value: String) {
        map[key] = value
    }

    override suspend fun putAll(values: Map<String, String>) {
        map.putAll(values)
    }

    override suspend fun delete(key: String) {
        map.remove(key)
    }
}

/** Scriptable fake of the HA socket, after the core's own test fake. */
class FakeTransport : HaTransport {
    val sent = mutableListOf<HaFrame>()
    private val incoming = Channel<HaFrame>(Channel.UNLIMITED)
    override val frames: Flow<HaFrame> = incoming.receiveAsFlow()

    override suspend fun send(frame: HaFrame) {
        sent.add(frame)
    }

    override suspend fun close() {
        incoming.close()
    }

    suspend fun serverSends(text: String) {
        incoming.send(HaFrame.Text(text))
    }

    fun sentTexts(): List<String> = sent.mapNotNull { (it as? HaFrame.Text)?.text }
}

/** Factory whose connection can be taken down and brought back mid-test. */
class FakeTransportFactory : HaTransportFactory {
    val transports = mutableListOf<FakeTransport>()
    var online = true

    override suspend fun connect(url: String): HaTransport {
        check(online) { "connection refused" }
        return FakeTransport().also { transports.add(it) }
    }
}

/** Microphone fake: records nothing, like a released hold gesture. */
class FakeAudioInput : AudioInput {
    var stopped = false

    override fun start(): Flow<ByteArray> = emptyFlow()

    override fun stop() {
        stopped = true
    }
}

/**
 * Channel-based microphone fake that stays open until [stop] is called.
 * Used by tests that need the LISTENING state to persist (for example the
 * tap-to-toggle tests, where the second tap must find the status still
 * LISTENING).
 */
class OpenAudioInput : AudioInput {
    private val chunks = kotlinx.coroutines.channels.Channel<ByteArray>(
        kotlinx.coroutines.channels.Channel.UNLIMITED,
    )
    var stopped = false

    override fun start(): Flow<ByteArray> =
        kotlinx.coroutines.flow.flow {
            for (chunk in chunks) emit(chunk)
        }

    override fun stop() {
        stopped = true
        chunks.close()
    }
}

class FakeAudioOutput : AudioOutput {
    override suspend fun play(url: String) {
        // No-op: tests assert on the state, not on audio playback.
    }

    override fun stop() {
        // No-op: nothing is playing in the fake.
    }
}
