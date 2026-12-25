@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AssistStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
 * ViewModel tests for a run that waits for the connection to recover
 * (issue #30): Cancel must retract it, at most one run waits, and a run
 * that is not cancelled dispatches when the connection recovers.
 */
class AppViewModelTest {

    @Test
    fun cancelRetractsTypedRunWaitingForConnection() = runVmTest { factory, vm ->
        connect(vm, factory)
        dropConnection(vm, factory)

        // A typed message is accepted while the connection is down and waits.
        assertTrue(vm.sendTyped("Turn off the lights"))
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)
        assertEquals(
            listOf(ThreadItem.UserMessage("Turn off the lights", typed = true)),
            vm.uiState.value.thread,
        )

        // At most one run waits: further submissions are refused.
        assertFalse(vm.sendTyped("And the bedroom?"))
        assertFalse(vm.startTalking())

        // Cancel retracts the waiting run.
        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)

        // The connection recovers: the cancelled run never dispatches.
        recoverConnection(factory)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertTrue(
            factory.transports.all { t ->
                t.sentTexts().none { it.contains("assist_pipeline/run") }
            },
            "a cancelled waiting run must never reach HA",
        )
        assertTrue(vm.uiState.value.thread.none { it is ThreadItem.AssistantReply })
    }

    @Test
    fun cancelRetractsVoiceRunWaitingForConnection() = runVmTest { factory, vm ->
        connect(vm, factory)
        dropConnection(vm, factory)

        // A hold-to-talk press is accepted while the connection is down.
        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)
        vm.stopTalking()

        // At most one run waits: typed and voice submissions are refused.
        assertFalse(vm.sendTyped("Turn off the lights"))
        assertFalse(vm.startTalking())

        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)

        recoverConnection(factory)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertTrue(
            factory.transports.all { t ->
                t.sentTexts().none { it.contains("assist_pipeline/run") }
            },
            "a cancelled waiting voice run must never reach HA",
        )
    }

    @Test
    fun waitingTypedRunDispatchesWhenConnectionRecovers() = runVmTest { factory, vm ->
        connect(vm, factory)
        dropConnection(vm, factory)

        assertTrue(vm.sendTyped("Turn on the kitchen light"))
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)

        // The connection recovers: the waiting run registers and dispatches.
        val transport = recoverConnection(factory)
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)
        assertEquals(AssistStatus.PROCESSING, vm.uiState.value.status)
        val runCommand = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject
        assertEquals(
            "Turn on the kitchen light",
            runCommand["input"]?.jsonObject?.get("text")?.jsonPrimitive?.content,
        )
        val id = runCommand["id"]!!.jsonPrimitive.intOrNull!!

        // HA answers: the reply lands in the thread and the run ends.
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"The kitchen light is on"}}},"conversation_id":"conv-1","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertTrue(
            vm.uiState.value.thread.contains(
                ThreadItem.AssistantReply("The kitchen light is on"),
            ),
        )
    }

    @Test
    fun connectedSendDoesNotWaitAndCancelStillRetiresActiveRun() = runVmTest { factory, vm ->
        val transport = connect(vm, factory)

        // A send on a healthy connection never shows the waiting state.
        assertTrue(vm.sendTyped("Turn on the light"))
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)
        assertEquals(AssistStatus.PROCESSING, vm.uiState.value.status)

        // Cancel during the active run retires it through the core.
        vm.cancel()
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertEquals(
            1,
            transport.sentTexts().count { it.contains("unsubscribe_events") },
            "cancel must unsubscribe the run exactly once",
        )
    }

    /** Runs [block] with the Main dispatcher on the test scheduler. */
    private fun runVmTest(
        block: suspend TestScope.(factory: FakeTransportFactory, vm: AppViewModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val factory = FakeTransportFactory()
            val vm = AppViewModel(
                store = FakeStore(),
                transportFactory = { factory },
                audioInputFactory = { FakeAudioInput() },
                audioOutputFactory = { FakeAudioOutput() },
                deviceController = null,
                clientInfoProvider = { null },
            )
            block(factory, vm)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Saves settings and drives the fake server through authentication. */
    private suspend fun TestScope.connect(
        vm: AppViewModel,
        factory: FakeTransportFactory,
    ): FakeTransport {
        vm.saveSettings("http://ha.local:8123", "TOKEN")
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        return transport
    }

    /** Drops the socket; reconnect attempts fail while the factory is offline. */
    private suspend fun TestScope.dropConnection(
        vm: AppViewModel,
        factory: FakeTransportFactory,
    ) {
        factory.online = false
        factory.transports.last().close()
        runCurrent()
        assertEquals(AssistStatus.ERROR, vm.uiState.value.status)
    }

    /** Brings the connection back and drives the new socket through auth. */
    private suspend fun TestScope.recoverConnection(
        factory: FakeTransportFactory,
    ): FakeTransport {
        factory.online = true
        val count = factory.transports.size
        // The reconnect backoff starts at 1s and doubles to at most 30s.
        awaitUntil { factory.transports.size > count }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        return transport
    }
}

private suspend fun awaitUntil(condition: () -> Boolean) {
    withTimeout(60_000) {
        while (!condition()) delay(1)
    }
}
