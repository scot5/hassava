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

    /** The http(s) origin of the HA instance, used to resolve relative URLs
     * such as the tts-end audio URL (spec 01). */
    val httpBaseUrl: String

    init {
        val trimmed = url.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "HA URL is empty" }
        // Schemes are case-insensitive; normalize only the scheme and keep the
        // case of the rest of the URL.
        val lower = trimmed.lowercase()
        val ws = when {
            lower.startsWith(WSS) -> WSS + trimmed.substring(WSS.length)
            lower.startsWith(WS) -> WS + trimmed.substring(WS.length)
            lower.startsWith(HTTPS) -> WSS + trimmed.substring(HTTPS.length)
            lower.startsWith(HTTP) -> WS + trimmed.substring(HTTP.length)
            else -> WS + trimmed
        }
        val endpoint = ws.trimEnd('/') + WS_PATH
        val authority = endpoint
            .removePrefix(WSS)
            .removePrefix(WS)
            .substringBefore('/')
        // Userinfo (user:password@host) would hide the real destination host
        // from the local-only check below, so it is rejected outright.
        require(!authority.contains('@')) { "HA URL must not contain userinfo (user:password@): $url" }
        val host = (if (authority.startsWith("[")) authority.substringBefore(']') + "]"
            else authority.substringBefore(':'))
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
        val scheme = if (endpoint.startsWith(WSS)) HTTPS else HTTP
        httpBaseUrl = scheme + endpoint
            .removePrefix(WSS)
            .removePrefix(WS)
            .substringBefore('/')
    }

    /**
     * Resolves a possibly relative URL from HA (for example the tts-end audio
     * URL) against this instance. Relative URLs inherit this origin. Absolute
     * URLs are accepted only on this instance's own origin — otherwise null,
     * so a reply URL cannot send audio or data to a different host.
     */
    fun resolveUrl(url: String): String? {
        if (url.startsWith(HTTP) || url.startsWith(HTTPS)) {
            return if (url == httpBaseUrl || url.startsWith("$httpBaseUrl/")) url else null
        }
        return httpBaseUrl + if (url.startsWith("/")) url else "/$url"
    }
}

private fun isLocalHost(host: String): Boolean {
    val h = host.lowercase()
    if (h == "localhost" || h == "::1" || h.endsWith(".local")) return true
    // The private-range checks below apply only to complete, valid IPv4
    // literals; a DNS name that merely starts with a range prefix (for example
    // 127.attacker.example) is not a local address.
    val octets = h.split('.')
    if (octets.size != 4 || octets.any { !it.isIpv4Octet() }) return false
    val first = octets[0].toInt()
    val second = octets[1].toInt()
    return first == 127 || first == 10 ||
        (first == 192 && second == 168) ||
        (first == 172 && second in 16..31)
}

private fun String.isIpv4Octet(): Boolean =
    isNotEmpty() && length <= 3 && all { it in '0'..'9' } &&
        (length == 1 || this[0] != '0') && toInt() <= 255
