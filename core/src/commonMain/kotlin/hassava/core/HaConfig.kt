package hassava.core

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
            trimmed.startsWith("wss://") -> trimmed
            trimmed.startsWith("ws://") -> trimmed
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            else -> "ws://$trimmed"
        }
        val endpoint = ws.trimEnd('/') + "/api/websocket"
        val host = endpoint
            .removePrefix("wss://")
            .removePrefix("ws://")
            .substringBefore('/')
            .let { authority ->
                if (authority.startsWith("[")) authority.substringBefore(']') + "]"
                else authority.substringBefore(':')
            }
            .removeSurrounding("[", "]")
        require(host.isNotEmpty()) { "HA URL has no host: $url" }
        if (endpoint.startsWith("ws://")) {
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
