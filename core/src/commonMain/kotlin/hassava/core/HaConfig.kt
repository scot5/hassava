package hassava.core

private const val WS = "ws://"
private const val WSS = "wss://"
private const val HTTP = "http://"
private const val HTTPS = "https://"
private const val WS_PATH = "/api/websocket"

/**
 * HA connection settings. The URL is normalized to the WebSocket endpoint.
 * Per spec 01, ws:// is allowed only for local addresses, and then with a
 * warning; anything remote must use https:// (wss://).
 */
class HaConfig(url: String, val token: String) {

    val webSocketUrl: String
    val insecureWarning: String?

    init {
        val trimmed = url.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "HA URL is empty" }
        val ws = when {
            trimmed.startsWith(WSS) -> trimmed
            trimmed.startsWith(WS) -> trimmed
            trimmed.startsWith(HTTPS) -> WSS + trimmed.removePrefix(HTTPS)
            trimmed.startsWith(HTTP) -> WS + trimmed.removePrefix(HTTP)
            else -> WS + trimmed
        }
        val endpoint = ws.trimEnd('/') + WS_PATH
        val host = endpoint
            .removePrefix(WSS)
            .removePrefix(WS)
            .substringBefore('/')
            .let { authority ->
                if (authority.startsWith("[")) authority.substringBefore(']') + "]"
                else authority.substringBefore(':')
            }
            .removeSurrounding("[", "]")
        require(host.isNotEmpty()) { "HA URL has no host: $url" }
        if (endpoint.startsWith(WS)) {
            if (isLocalHost(host)) {
                insecureWarning = "Unencrypted ws:// to $host: the access token goes in clear text. " +
                    "Acceptable for local testing; use https:// (wss://) everywhere else."
            } else {
                throw IllegalArgumentException(
                    "ws:// is only allowed for local addresses ($host is not local). " +
                        "Use an https:// URL so the connection runs over wss://.",
                )
            }
        } else {
            insecureWarning = null
        }
        webSocketUrl = endpoint
    }
}

private fun isLocalHost(host: String): Boolean {
    val h = host.lowercase()
    return h == "localhost" || h == "::1" || h.endsWith(".local") ||
        h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.") ||
        PRIVATE_172.matches(h)
}

private val PRIVATE_172 = Regex("^172\\.(1[6-9]|2[0-9]|3[01])\\..*")
