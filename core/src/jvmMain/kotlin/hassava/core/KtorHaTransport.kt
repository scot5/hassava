package hassava.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Ktor/CIO implementation of the HA socket, JVM desktop target. */
class KtorHaTransportFactory : HaTransportFactory {

    private val client = HttpClient(CIO) {
        install(WebSockets)
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
        }
    }

    override suspend fun connect(url: String): HaTransport {
        val session = client.webSocketSession(url)
        return KtorHaTransport(session)
    }

    override fun close() {
        client.close()
    }
}

class KtorHaTransport(private val session: ClientWebSocketSession) : HaTransport {

    override val frames: Flow<HaFrame> = flow {
        for (frame in session.incoming) {
            when (frame) {
                is Frame.Text -> emit(HaFrame.Text(frame.data.decodeToString()))
                is Frame.Binary -> emit(HaFrame.Binary(frame.data))
                else -> Unit
            }
        }
    }

    override suspend fun send(frame: HaFrame) {
        when (frame) {
            is HaFrame.Text -> session.send(Frame.Text(frame.text))
            is HaFrame.Binary -> session.send(Frame.Binary(true, frame.data))
        }
    }

    override suspend fun close() {
        session.close()
    }
}
