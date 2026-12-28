@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.HaError
import hassava.core.HaException
import hassava.vad.VadDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
 * ViewModel tests for a run that waits for the connection to recover and for
 * the in-progress message bubbles (issue #30): Cancel retracts a waiting run
 * and removes its bubble, at most one run waits, a run that is not cancelled
 * dispatches when the connection recovers, and a voice placeholder fills in
 * with its transcript in place.
 */
class AppViewModelTest {

    @Test
    fun cancelRetractsTypedRunWaitingForConnection() = runVmTest { factory, vm ->
        connect(vm, factory)
        dropConnection(vm, factory)

        // A typed message is accepted while the connection is down and waits,
        // visible as a pending bubble with a cancel button.
        assertTrue(vm.sendTyped("Turn off the lights"))
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)
        assertEquals(
            listOf(ThreadItem.UserMessage(0, "Turn off the lights", typed = true, pending = true)),
            vm.uiState.value.thread,
        )

        // At most one run waits: further submissions are refused.
        assertFalse(vm.sendTyped("And the bedroom?"))
        assertFalse(vm.startTalking())

        // Cancel retracts the waiting run and removes its bubble.
        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)
        assertTrue(vm.uiState.value.thread.isEmpty())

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

        // A hold-to-talk press is accepted while the connection is down and
        // shows a pending placeholder bubble right away.
        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)
        assertEquals(
            listOf(ThreadItem.UserMessage(0, "", typed = false, pending = true)),
            vm.uiState.value.thread,
        )
        vm.stopTalking()

        // At most one run waits: typed and voice submissions are refused.
        assertFalse(vm.sendTyped("Turn off the lights"))
        assertFalse(vm.startTalking())

        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)
        assertTrue(vm.uiState.value.thread.isEmpty())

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

    /** Tracks whether the test VAD detector was closed (issue #38 review). */
    private var testDetectorClosed = false

    /** The input of the run under test, when the factory captures it. */
    private var testInput: HangingAudioInput? = null

    @Test
    fun cancelWaitingVoiceRunClosesDetector() = runVmTest(
        audioInputFactory = {
            testDetectorClosed = false
            VadAudioInput(HangingAudioInput(), object : VadDetector {
                override fun process(samples: ShortArray): Float = 0f
                override fun reset() {
                    // No-op: the fake detector carries no state to reset.
                }
                override fun close() { testDetectorClosed = true }
            })
        },
    ) { factory, vm ->
        // Issue #67 (capture while waiting): the run reaches the core at
        // once, so capture — and the detector — is active while the run
        // waits for the connection. Cancelling must stop the input and
        // close the detector, and the cancelled run must never dispatch.
        connect(vm, factory)
        dropConnection(vm, factory)

        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.waitingForConnection)
        assertFalse(testDetectorClosed, "detector open while capture waits")

        // Cancel WITHOUT calling stopTalking() first.
        vm.cancel()
        runCurrent()

        assertFalse(vm.uiState.value.waitingForConnection)
        assertTrue(testDetectorClosed, "detector closed when waiting run is cancelled")

        // Recover the connection so the reconnect loop stops and the test
        // scheduler can idle; the cancelled run must never dispatch.
        recoverConnection(factory)
        advanceTimeBy(5_000)
        runCurrent()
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

        // HA answers: the bubble loses its cancel button and the reply lands.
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
        assertEquals(
            listOf(
                ThreadItem.UserMessage(0, "Turn on the kitchen light", typed = true, pending = false, sent = true),
                ThreadItem.AssistantReply(1, "The kitchen light is on"),
            ),
            vm.uiState.value.thread,
        )
    }

    @Test
    fun connectedSendDoesNotWaitAndCancelRemovesBubble() = runVmTest { factory, vm ->
        val transport = connect(vm, factory)

        // A send on a healthy connection never shows the waiting state, but
        // the bubble is pending until the reply arrives.
        assertTrue(vm.sendTyped("Turn on the light"))
        runCurrent()
        assertFalse(vm.uiState.value.waitingForConnection)
        assertEquals(AssistStatus.PROCESSING, vm.uiState.value.status)
        assertEquals(
            listOf(ThreadItem.UserMessage(0, "Turn on the light", typed = true, pending = true)),
            vm.uiState.value.thread,
        )

        // Cancel retracts the active run through the core and removes the
        // bubble from the thread.
        vm.cancel()
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertTrue(vm.uiState.value.thread.isEmpty())
        assertEquals(
            1,
            transport.sentTexts().count { it.contains("unsubscribe_events") },
            "cancel must unsubscribe the run exactly once",
        )
    }

    @Test
    fun voicePlaceholderFillsWithTranscriptInPlace() = runVmTest { factory, vm ->
        val transport = connect(vm, factory)

        // The press shows a pending placeholder bubble with no text yet.
        assertTrue(vm.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        assertEquals(
            listOf(ThreadItem.UserMessage(0, "", typed = false, pending = true)),
            vm.uiState.value.thread,
        )
        val id = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject["id"]!!.jsonPrimitive.intOrNull!!

        // HA starts the pipeline; the fake microphone is already released, so
        // the end-of-speech byte goes out on its own.
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()

        // The transcript fills the placeholder in place, still pending.
        // The message is now sent: the busy animation stops (issue #38).
        // The assistant's loading indicator appears as a pending reply.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"Turn on the light"}},"timestamp":"t"}}""",
        )
        runCurrent()
        assertEquals(
            listOf(
                ThreadItem.UserMessage(0, "Turn on the light", typed = false, pending = true, sent = true),
                ThreadItem.AssistantReply(1, "", pending = true),
            ),
            vm.uiState.value.thread,
        )

        // The reply fills in the pending bubble: the loading indicator stops
        // and the reply text shows.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"The light is on"}}},"conversation_id":"conv-1","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertEquals(
            listOf(
                ThreadItem.UserMessage(0, "Turn on the light", typed = false, pending = false, sent = true),
                ThreadItem.AssistantReply(1, "The light is on"),
            ),
            vm.uiState.value.thread,
        )
    }

    @Test
    fun tapModeActiveAfterStartTalkingClearedByStopTalking() = runVmTest(
        audioInputFactory = { HangingAudioInput() },
    ) { factory, vm ->
        connect(vm, factory)

        // Finger down starts a run; tap mode is active until stopTalking.
        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.tapModeActive, "tap mode active after start")

        // Push-to-talk release: stopTalking clears tap mode.
        vm.stopTalking()
        runCurrent()
        assertFalse(vm.uiState.value.tapModeActive, "tap mode cleared by stopTalking")
    }

    @Test
    fun tapModeActiveClearedByCancel() = runVmTest(
        audioInputFactory = { HangingAudioInput() },
    ) { factory, vm ->
        connect(vm, factory)

        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.tapModeActive)

        // Second tap in tap mode cancels the run (issue #38: toggle off).
        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.tapModeActive, "tap mode cleared by cancel")
        assertTrue(vm.uiState.value.thread.isEmpty())
    }

    @Test
    fun tapModeActiveClearedWhenRunCompletes() = runVmTest(
        audioInputFactory = { HangingAudioInput() },
    ) { factory, vm ->
        val transport = connect(vm, factory)

        // Tap mode: startTalking without stopTalking (finger released early).
        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.tapModeActive)
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject["id"]!!.jsonPrimitive.intOrNull!!

        // The VAD ends the run (silence detected): the run completes and
        // tap mode clears when the collector ends.
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"Turn on the light"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"The light is on"}}},"conversation_id":"conv-1","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
        assertFalse(vm.uiState.value.tapModeActive, "tap mode cleared when run completes")
    }

    @Test
    fun tapModeEndsWhenAudioFlowCompletesWhileRunWaits() = runVmTest(
        audioInputFactory = { HangingAudioInput().also { testInput = it } },
    ) { factory, vm ->
        // Issue #67: offline, the VAD endpoint closes the audio flow while
        // the run still waits for the connection. Tap mode must end there —
        // the button reverts to its default label like after a push-to-talk
        // release — while the run stays pending with cancel on the bubble.
        connect(vm, factory)
        dropConnection(vm, factory)

        assertTrue(vm.startTalking())
        runCurrent()
        assertTrue(vm.uiState.value.tapModeActive)
        assertTrue(vm.uiState.value.waitingForConnection)

        // The VAD endpoints: the audio flow completes (the wrapper stops the
        // delegate), while the run keeps waiting for the connection.
        testInput!!.stop()
        runCurrent()

        assertFalse(vm.uiState.value.tapModeActive, "tap mode ends when the audio flow completes")
        assertTrue(vm.uiState.value.waitingForConnection, "run still waits for the connection")
        assertEquals(
            "Hold to talk",
            statusText(
                vm.uiState.value.status,
                "Hold to talk",
                vm.uiState.value.tapModeActive,
                vm.uiState.value.waitingForConnection,
            ),
            "button reverts to its default label",
        )

        // Clean up: cancel the pending run and recover so the reconnect
        // loop idles and the test scheduler can finish.
        vm.cancel()
        recoverConnection(factory)
        runCurrent()
    }

    @Test
    fun tapModeActiveNotSetByTypedRun() = runVmTest { factory, vm ->
        connect(vm, factory)

        // Typed runs never activate tap mode (issue #38: voice only).
        assertTrue(vm.sendTyped("Turn on the light"))
        runCurrent()
        assertFalse(vm.uiState.value.tapModeActive)
    }

    @Test
    fun pendingReplyRemovedWhenRunFailsAfterTranscript() = runVmTest { factory, vm ->
        val transport = connect(vm, factory)

        // Voice run: transcript arrives, pending reply appears.
        assertTrue(vm.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"Turn on the light"}},"timestamp":"t"}}""",
        )
        runCurrent()

        // The pending reply is in the thread.
        assertTrue(
            vm.uiState.value.thread.any {
                it is ThreadItem.AssistantReply && it.pending
            },
            "pending reply shows while processing",
        )

        // The pipeline fails: the pending reply is removed, the error stays.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""",
        )
        runCurrent()

        assertTrue(
            vm.uiState.value.thread.none {
                it is ThreadItem.AssistantReply && it.pending
            },
            "pending reply removed when run ends without a reply",
        )
    }

    @Test
    fun noSpeechErrorAutoDismissesAfterFiveSeconds() = runVmTest(
        audioInputFactory = { FakeNoSpeechAudioInput() },
    ) { factory, vm ->
        val transport = connect(vm, factory)

        // Start a voice run; the audio input throws NoSpeechDetected once
        // the core starts collecting audio (after stt-start).
        assertTrue(vm.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()

        // The NoSpeechDetected error appears in the thread.
        awaitUntil {
            vm.uiState.value.thread.any {
                it is ThreadItem.ErrorMessage && it.text == "No speech detected"
            }
        }

        // After 5 seconds, the error dismisses itself (issue #38).
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(
            vm.uiState.value.thread.none { it is ThreadItem.ErrorMessage },
            "No speech detected error auto-dismisses after 5 s",
        )
    }

    /** Runs [block] with the Main dispatcher on the test scheduler. */
    private fun runVmTest(
        audioInputFactory: () -> AudioInput = { FakeAudioInput() },
        block: suspend TestScope.(factory: FakeTransportFactory, vm: AppViewModel) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val factory = FakeTransportFactory()
            val store = FakeStore()
            // An independent scope on the test scheduler, like viewModelScope
            // is independent of the test scope: runTest must not wait for the
            // connection loop (issue #33).
            val connectionScope = CoroutineScope(
                SupervisorJob() + StandardTestDispatcher(testScheduler),
            )
            val connection = HaConnection(
                store = store,
                transportFactory = { factory },
                clientInfoProvider = { null },
                deviceController = null,
                scope = connectionScope,
            )
            val vm = AppViewModel(
                store = store,
                connection = connection,
                audioInputFactory = audioInputFactory,
                audioOutputFactory = { FakeAudioOutput() },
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

/**
 * Microphone fake that throws [HaError.NoSpeechDetected] when collected,
 * simulating the on-device VAD catching no speech (issue #38). Used to
 * test the auto-dismiss of the "No speech detected" error.
 */
private class FakeNoSpeechAudioInput : AudioInput {
    override fun start(): Flow<ByteArray> = flow {
        throw HaException(HaError.NoSpeechDetected)
    }

    override fun stop() {
        // No-op: nothing is recording.
    }
}
