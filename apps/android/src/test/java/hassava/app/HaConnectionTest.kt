@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AssistStatus
import hassava.core.HaConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/**
 * Tests for the shared connection (issue #33): reference counting starts the
 * connection with the first screen and stops it with the last, a settings
 * change replaces the client, and a missing profile creates no client.
 */
class HaConnectionTest {

    @Test
    fun firstAcquireStartsAndLastReleaseStops() = runConnectionTest { connection, _ ->
        assertNull(connection.currentClient())
        connection.acquire()
        runCurrent()
        val first = assertNotNull(connection.currentClient())

        // A second screen shares the same client.
        connection.acquire()
        runCurrent()
        assertSame(first, connection.currentClient())

        // One screen closing keeps the connection for the other.
        connection.release()
        runCurrent()
        assertSame(first, connection.currentClient())

        // The last screen closing stops it.
        connection.release()
        runCurrent()
        assertNull(connection.currentClient())
        assertEquals(AssistStatus.DISCONNECTED, connection.state.value.status)
    }

    @Test
    fun reconfigureReplacesTheClient() = runConnectionTest { connection, _ ->
        connection.acquire()
        runCurrent()
        val first = assertNotNull(connection.currentClient())

        connection.reconfigure(HaConfig("http://ha.local:8123", "TOKEN"))
        runCurrent()
        val second = assertNotNull(connection.currentClient())
        assertNotSame(first, second)
        assertSame(second, connection.client.value)
    }

    @Test
    fun missingProfileCreatesNoClient() = runConnectionTest({ emptyStore() }) { connection, _ ->
        connection.acquire()
        runCurrent()
        assertNull(connection.currentClient())
        // A later settings change still starts the connection.
        connection.reconfigure(HaConfig("http://ha.local:8123", "TOKEN"))
        runCurrent()
        assertNotNull(connection.currentClient())
    }

    /** Runs [block] with a connection on the test scheduler and a stored profile. */
    private fun runConnectionTest(
        store: () -> FakeStore = { storedProfile() },
        block: suspend TestScope.(connection: HaConnection, factory: FakeTransportFactory) -> Unit,
    ) = runTest {
        val factory = FakeTransportFactory()
        val connectionScope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler),
        )
        val connection = HaConnection(
            store = store(),
            transportFactory = { factory },
            clientInfoProvider = { null },
            deviceController = null,
            scope = connectionScope,
        )
        block(connection, factory)
    }

    private fun storedProfile() = FakeStore().apply {
        map[ProfileKeys.URL] = "http://ha.local:8123"
        map[ProfileKeys.TOKEN] = "TOKEN"
    }

    private fun emptyStore() = FakeStore()
}
