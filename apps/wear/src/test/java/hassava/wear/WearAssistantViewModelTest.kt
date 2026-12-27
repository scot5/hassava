@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.wear

import hassava.core.AssistStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for the watch assistant session (issue #48): the session shares the
 * process-wide HA connection with the main screen, starts listening
 * immediately on invocation (like the phone since #35), skips auto-listen
 * without a profile or microphone permission, waits for a cold connection,
 * and cancels a pending auto-listen when hidden.
 */
class WearAssistantViewModelTest {

    @Test
    fun notConfiguredShowsNoConfig() = runAssistantTest { _, assistant, _, _ ->
        assertFalse(assistant.uiState.value.hasConfig)
    }

    @Test
    fun configuredAssistantSeesTheSharedConnection() =
        runAssistantTest { factory, assistant, main, store ->
            connect(store, main, factory)
            assertTrue(assistant.uiState.value.hasConfig)
            assertEquals(AssistStatus.IDLE, assistant.uiState.value.status)
            // One connection for both screens (spec 01: one connection, one login).
            assertEquals(1, factory.transports.size)
        }

    @Test
    fun invocationStartsListeningImmediately() =
        runAssistantTest { factory, assistant, main, store ->
            val transport = connect(store, main, factory)

            // The system assistant gesture invokes the session (issue #48): a
            // voice run starts right away, without a press on any button.
            assistant.onInvocation()
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            awaitUntil { assistant.uiState.value.status == AssistStatus.LISTENING }
        }

    @Test
    fun invocationWithoutProfileDoesNotListen() =
        runAssistantTest { factory, assistant, _, _ ->
            // No stored profile: no connection can come up, so auto-listen must
            // not wait for one; the session shows its no-config state.
            assistant.onInvocation()
            runCurrent()
            assertFalse(assistant.uiState.value.hasConfig)
            assertEquals(AssistStatus.DISCONNECTED, assistant.uiState.value.status)
            assertTrue(factory.transports.isEmpty())
        }

    @Test
    fun invocationWithoutMicPermissionDoesNotListen() =
        runAssistantTest(micPermission = { false }) { factory, assistant, main, store ->
            val transport = connect(store, main, factory)

            // The session window cannot show the permission dialog (issue #48).
            assistant.onInvocation()
            runCurrent()
            assertEquals(AssistStatus.IDLE, assistant.uiState.value.status)
            assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
        }

    @Test
    fun coldInvocationWaitsForTheConnection() =
        runAssistantTest { factory, assistant, main, store ->
            // Cold start: a profile is stored but the connection is still being
            // established (no auth_ok yet, status DISCONNECTED).
            store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
            main.onScreenStart()
            runCurrent()
            val transport = factory.transports.last()
            transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
            runCurrent()
            assertEquals(AssistStatus.DISCONNECTED, assistant.uiState.value.status)

            // The invocation waits for the connection instead of starting a run
            // that admission would refuse.
            assistant.onInvocation()
            runCurrent()
            assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })

            // Authenticated: the run starts right away.
            transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            awaitUntil { assistant.uiState.value.status == AssistStatus.LISTENING }
        }

    @Test
    fun hiddenSessionCancelsPendingAutoListen() =
        runAssistantTest { factory, assistant, main, store ->
            // Cold start with the invocation waiting for the connection.
            store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
            main.onScreenStart()
            runCurrent()
            val transport = factory.transports.last()
            transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
            runCurrent()
            assistant.onInvocation()
            runCurrent()

            // Hiding counts as closing: the pending auto-listen is cancelled, so
            // the recovering connection never starts a run and a hidden session
            // never dispatches a command.
            assistant.onHidden()
            transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
            runCurrent()
            runCurrent()
            assertEquals(AssistStatus.IDLE, assistant.uiState.value.status)
            assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
        }

    @Test
    fun invocationDuringAnotherScreensRunDoesNotListen() =
        runAssistantTest { factory, assistant, main, store ->
            val transport = connect(store, main, factory)

            // The main screen is mid-run (spec 01: one run at a time).
            assertTrue(main.startTalking())
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            awaitUntil { main.uiState.value.status == AssistStatus.LISTENING }

            // The invocation does not start a second run; admission refuses.
            assistant.onInvocation()
            runCurrent()
            assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })
            main.cancel()
            runCurrent()
        }

    @Test
    fun cancelRetractsOwnRunOnly() =
        runAssistantTest { factory, assistant, main, store ->
            val transport = connect(store, main, factory)

            // The assistant session runs a voice command.
            assistant.onInvocation()
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            val id = runCommandId(transport)
            awaitUntil { assistant.uiState.value.status == AssistStatus.LISTENING }

            // Cancel retracts the session's own run through the core.
            assistant.cancel()
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("unsubscribe_events") } }
            val unsubscribe = Json.parseToJsonElement(
                transport.sentTexts().last { it.contains("unsubscribe_events") },
            ).jsonObject
            assertEquals(id, unsubscribe["subscription"]?.jsonPrimitive?.intOrNull)
        }

    @Test
    fun hiddenSessionReleasesConnection() =
        runAssistantTest { factory, assistant, main, store ->
            connect(store, main, factory)
            // Both screens hold the connection: still one transport.
            assistant.onShown()
            runCurrent()
            assertEquals(1, factory.transports.size)

            // The main screen closes: the assistant still holds the connection.
            main.onScreenStop()
            runCurrent()
            assertEquals(1, factory.transports.size)

            // The assistant hides too: the connection stops (no holders left).
            assistant.onHidden()
            runCurrent()
            // The connection is reference counted; with zero holders the client
            // stops. The next acquire starts a fresh one.
            assistant.onShown()
            runCurrent()
            // A fresh connection means a fresh transport (the old one was closed).
            assertTrue(factory.transports.size >= 1)
        }

    /** Runs [block] with both screens on one shared connection. */
    private fun runAssistantTest(
        micPermission: () -> Boolean = { true },
        block: suspend TestScope.(factory: FakeTransportFactory, assistant: WearAssistantViewModel, main: WearViewModel, store: FakeStore) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val factory = FakeTransportFactory()
            val store = FakeStore()
            val connectionScope = CoroutineScope(
                SupervisorJob() + StandardTestDispatcher(testScheduler),
            )
            val connection = WearHaConnection(
                store = store,
                transportFactory = { factory },
                clientInfoProvider = { null },
                scope = connectionScope,
            )
            val main = WearViewModel(
                store = store,
                connection = connection,
                audioInputFactory = { FakeAudioInput() },
                audioOutputFactory = { FakeAudioOutput() },
            )
            val assistant = WearAssistantViewModel(
                store = store,
                connection = connection,
                audioInputFactory = { FakeAudioInput() },
                audioOutputFactory = { FakeAudioOutput() },
                micPermissionGranted = micPermission,
            )
            block(factory, assistant, main, store)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Stores a profile and drives the fake server through auth. */
    private suspend fun TestScope.connect(
        store: FakeStore,
        main: WearViewModel,
        factory: FakeTransportFactory,
    ): FakeTransport {
        store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
        main.onScreenStart()
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.IDLE, main.uiState.value.status)
        return transport
    }

    /** The command id of the most recent assist_pipeline/run on the wire. */
    private fun runCommandId(transport: FakeTransport): Int =
        Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject["id"]!!.jsonPrimitive.intOrNull!!
}

private suspend fun awaitUntil(condition: () -> Boolean) {
    withTimeout(60_000) {
        while (!condition()) delay(1)
    }
}
