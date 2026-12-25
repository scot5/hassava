package hassava.core

import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Ktor implementation of the HA socket, shared by the JVM and Android targets;
 * each target's factory supplies the engine (CIO on JVM, OkHttp on Android).
 */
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
