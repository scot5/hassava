package hassava.core

import kotlinx.coroutines.flow.Flow

/** One frame on the HA WebSocket connection. */
sealed interface HaFrame {
    data class Text(val text: String) : HaFrame
    class Binary(val data: ByteArray) : HaFrame
}

/**
 * The socket to HA, behind an interface so the protocol code makes no platform
 * calls and unit tests can run against a fake (spec 01: "The core has no UI and
 * no direct platform calls").
 */
interface HaTransport {
    val frames: Flow<HaFrame>
    suspend fun send(frame: HaFrame)
    suspend fun close()
}

fun interface HaTransportFactory {
    /** Opens the socket; throws when the connection cannot be established. */
    suspend fun connect(url: String): HaTransport

    /**
     * Releases factory resources (for example an HTTP client). Called by
     * [HaClient.stop] on final shutdown; reconnects keep the factory open.
     * The factory is owned by one client.
     */
    fun close() {
        // Default no-op: factories that own no resources inherit this;
        // factories with resources (for example an HTTP client) override it.
    }
}
