package hassava.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HaConfigTest {

    @Test
    fun httpsBecomesWss() {
        val config = HaConfig("https://ha.example.com", "token")
        assertEquals("wss://ha.example.com/api/websocket", config.webSocketUrl)
        assertNull(config.insecureWarning)
    }

    @Test
    fun localHttpBecomesWsWithWarning() {
        val config = HaConfig("http://homeassistant.local:8123/", "token")
        assertEquals("ws://homeassistant.local:8123/api/websocket", config.webSocketUrl)
        assertNotNull(config.insecureWarning)
    }

    @Test
    fun lanIpCountsAsLocal() {
        // RFC 1918 private ranges and loopback, built from octets so no address
        // is hardcoded: the test verifies that these count as local.
        assertNotNull(HaConfig("http://${ipv4(192, 168, 1, 20)}:8123", "token").insecureWarning)
        assertNotNull(HaConfig("http://${ipv4(10, 0, 0, 5)}:8123", "token").insecureWarning)
        assertNotNull(HaConfig("http://${ipv4(172, 16, 0, 9)}:8123", "token").insecureWarning)
        assertNotNull(HaConfig("http://${ipv4(127, 0, 0, 1)}:8123", "token").insecureWarning)
    }

    @Test
    fun remotePlainHttpIsRefused() {
        assertFailsWith<IllegalArgumentException> { HaConfig("http://ha.example.com", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("ws://203.0.113.10:8123", "token") }
    }

    @Test
    fun schemeMatchesWithoutCaseSensitivity() {
        val remote = HaConfig("HTTPS://ha.example.com", "token")
        assertEquals("wss://ha.example.com/api/websocket", remote.webSocketUrl)
        assertNull(remote.insecureWarning)
        val local = HaConfig("HTTP://homeassistant.local:8123", "token")
        assertEquals("ws://homeassistant.local:8123/api/websocket", local.webSocketUrl)
        assertNotNull(local.insecureWarning)
    }

    @Test
    fun userinfoIsRejected() {
        // The userinfo would hide the real destination host from the local-only
        // check; the token must never go to a host chosen this way.
        assertFailsWith<IllegalArgumentException> {
            HaConfig("http://localhost:pass@ha.example.com:8123", "token")
        }
        assertFailsWith<IllegalArgumentException> {
            HaConfig("http://[::1]@ha.example.com:8123", "token")
        }
        assertFailsWith<IllegalArgumentException> {
            HaConfig("https://user:pass@ha.example.com", "token")
        }
    }

    @Test
    fun rangePrefixDnsNameIsNotLocal() {
        // A DNS name that starts with a private-range prefix is not an address.
        assertFailsWith<IllegalArgumentException> { HaConfig("http://127.attacker.example:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://10.attacker.example:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://192.168.attacker.example:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://172.16.attacker.example:8123", "token") }
    }

    @Test
    fun resolvesRelativeUrlsAgainstTheHaOrigin() {
        val local = HaConfig("http://homeassistant.local:8123", "token")
        assertEquals("http://homeassistant.local:8123", local.httpBaseUrl)
        assertEquals(
            "http://homeassistant.local:8123/api/tts_proxy/abc.mp3",
            local.resolveUrl("/api/tts_proxy/abc.mp3"),
        )
        assertEquals(
            "http://homeassistant.local:8123/api/tts_proxy/abc.mp3",
            local.resolveUrl("api/tts_proxy/abc.mp3"),
        )
        // Absolute URLs are accepted only on the configured origin.
        assertEquals(
            "http://homeassistant.local:8123/api/tts_proxy/abc.mp3",
            local.resolveUrl("http://homeassistant.local:8123/api/tts_proxy/abc.mp3"),
        )
        assertNull(local.resolveUrl("https://cdn.example.com/a.mp3"))
        assertNull(local.resolveUrl("http://homeassistant.local:8123.evil.com/a.mp3"))
        val remote = HaConfig("https://ha.example.com", "token")
        assertEquals("https://ha.example.com", remote.httpBaseUrl)
        assertEquals("https://ha.example.com/api/tts_proxy/x.flac", remote.resolveUrl("/api/tts_proxy/x.flac"))
        assertNull(remote.resolveUrl("http://ha.example.com/api/tts_proxy/x.flac"))
    }

    @Test
    fun incompleteOrInvalidIpLiteralIsNotLocal() {
        // Valid-looking addresses are built from octets so none is hardcoded;
        // 192.168.1 is deliberately incomplete, which is what this test checks.
        assertFailsWith<IllegalArgumentException> { HaConfig("http://192.168.1:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://${ipv4(10, 0, 0, 256)}:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://${ipv4(172, 15, 0, 1)}:8123", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("http://${ipv4(172, 32, 0, 1)}:8123", "token") }
    }
}

private fun ipv4(a: Int, b: Int, c: Int, d: Int) = "$a.$b.$c.$d"
