package hassava.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession

/** Ktor/CIO implementation of the HA socket factory, JVM desktop target. */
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
