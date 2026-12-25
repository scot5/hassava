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
    @Suppress("S1313") // RFC 1918 private addresses on purpose: the test verifies they count as local.
    fun lanIpCountsAsLocal() {
        assertNotNull(HaConfig("http://192.168.1.20:8123", "token").insecureWarning)
        assertNotNull(HaConfig("http://10.0.0.5:8123", "token").insecureWarning)
        assertNotNull(HaConfig("http://172.16.0.9:8123", "token").insecureWarning)
    }

    @Test
    fun remotePlainHttpIsRefused() {
        assertFailsWith<IllegalArgumentException> { HaConfig("http://ha.example.com", "token") }
        assertFailsWith<IllegalArgumentException> { HaConfig("ws://203.0.113.10:8123", "token") }
    }
}
