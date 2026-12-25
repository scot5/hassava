package hassava.core

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession

/** Ktor/OkHttp implementation of the HA socket factory, Android target. */
class OkHttpHaTransportFactory : HaTransportFactory {

    private val client = HttpClient(OkHttp) {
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
