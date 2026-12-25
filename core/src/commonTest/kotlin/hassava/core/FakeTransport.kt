package hassava.core

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** Scriptable fake of the HA socket for protocol unit tests. */
internal class FakeTransport : HaTransport {
    val sent = mutableListOf<HaFrame>()
    private val incoming = Channel<HaFrame>(Channel.UNLIMITED)
    override val frames: Flow<HaFrame> = incoming.receiveAsFlow()

    /** Optional hook run before each send; tests use it to gate a frame. */
    var beforeSend: (suspend (HaFrame) -> Unit)? = null

    override suspend fun send(frame: HaFrame) {
        beforeSend?.invoke(frame)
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

internal class FakeTransportFactory : HaTransportFactory {
    val transports = mutableListOf<FakeTransport>()
    var failuresBeforeSuccess = 0
    var connectCount = 0

    override suspend fun connect(url: String): HaTransport {
        connectCount++
        if (failuresBeforeSuccess > 0) {
            failuresBeforeSuccess--
            throw IllegalStateException("connection refused")
        }
        return FakeTransport().also { transports.add(it) }
    }
}
