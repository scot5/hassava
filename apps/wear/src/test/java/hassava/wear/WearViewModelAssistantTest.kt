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
 * Tests for the watch app's assistant invocation (issue #48): the ASSIST
 * intent opens the main activity, which starts listening immediately through
 * [WearViewModel.onAssistantInvocation]. Auto-listen is skipped without a
 * profile, microphone permission or the device-assistant role, waits for a
 * cold connection (visibly and cancellably), refuses during an active run or
 * playing reply, and is cancelled when the screen stops.
 */
class WearViewModelAssistantTest {

    @Test
    fun invocationStartsListeningImmediately() = runWearTest { factory, vm, store ->
        val transport = connect(store, vm, factory)

        // The system assistant gesture invokes the app (issue #48): a voice
        // run starts right away, without a press on the hold-to-talk button.
        vm.onAssistantInvocation()
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { vm.uiState.value.status == AssistStatus.LISTENING }
    }

    @Test
    fun invocationWithoutProfileDoesNotListen() = runWearTest { factory, vm, _ ->
        // No stored profile: no connection can come up, so auto-listen must
        // not wait for one.
        vm.onAssistantInvocation()
        runCurrent()
        assertFalse(vm.uiState.value.hasConfig)
        assertEquals(AssistStatus.DISCONNECTED, vm.uiState.value.status)
        assertTrue(factory.transports.isEmpty())
    }

    @Test
    fun invocationWithoutMicPermissionDoesNotListen() =
        runWearTest(micPermission = { false }) { factory, vm, store ->
            val transport = connect(store, vm, factory)

            vm.onAssistantInvocation()
            runCurrent()
            assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
            assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
        }

    @Test
    fun coldInvocationWaitsForTheConnection() = runWearTest { factory, vm, store ->
        // Cold start: a profile is stored but the connection is still being
        // established (no auth_ok yet, status DISCONNECTED).
        store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
        vm.onScreenStart()
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.DISCONNECTED, vm.uiState.value.status)

        // The invocation waits for the connection instead of starting a run
        // that admission would refuse, and the wait shows in the UI state.
        vm.onAssistantInvocation()
        runCurrent()
        assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
        assertTrue(vm.uiState.value.autoListenPending)

        // Authenticated: the run starts right away and the wait clears.
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { vm.uiState.value.status == AssistStatus.LISTENING }
        assertFalse(vm.uiState.value.autoListenPending)
    }

    @Test
    fun screenStopCancelsPendingAutoListen() = runWearTest { factory, vm, store ->
        // Cold start with the invocation waiting for the connection.
        store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
        vm.onScreenStart()
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        vm.onAssistantInvocation()
        runCurrent()

        // The screen stops: the pending auto-listen is cancelled, so the
        // recovering connection never starts a run and a hidden app never
        // dispatches a command.
        vm.onScreenStop()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        runCurrent()
        assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
    }

    @Test
    fun invocationDuringActiveRunDoesNotListen() = runWearTest { factory, vm, store ->
        val transport = connect(store, vm, factory)

        // The app is mid-run (spec 01: one run at a time).
        assertTrue(vm.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { vm.uiState.value.status == AssistStatus.LISTENING }

        // The invocation does not start a second run; admission refuses.
        vm.onAssistantInvocation()
        runCurrent()
        assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })
        vm.cancel()
        runCurrent()
    }

    @Test
    fun invocationDuringPlayingReplyDoesNotListen() = runWearTest { factory, vm, store ->
        val transport = connect(store, vm, factory)

        // The app's run reached the spoken reply (SPEAKING).
        assertTrue(vm.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"What time is it"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"It is noon"}}},"conversation_id":"conv","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/reply.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}}""",
        )
        awaitUntil { vm.uiState.value.status == AssistStatus.SPEAKING }

        // The invocation must not cut off the reply: auto-listen refuses at
        // SPEAKING (issue #48, mirrors the phone's CodeRabbit review of
        // PR #44).
        vm.onAssistantInvocation()
        runCurrent()
        assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })
        assertEquals(AssistStatus.SPEAKING, vm.uiState.value.status)

        // An explicit button press still interrupts (spec 01).
        assertTrue(vm.startTalking())
        runCurrent()
        vm.cancel()
        runCurrent()
    }

    @Test
    fun invocationWithoutAssistantRoleDoesNotListen() =
        runWearTest(assistantRoleHeld = { false }) { factory, vm, store ->
            connect(store, vm, factory)

            // Any app can fire an explicit ASSIST intent at the exported
            // activity; the invocation is only honoured while the user
            // picked hassava as the device assistant (CodeRabbit review,
            // PR #52).
            vm.onAssistantInvocation()
            runCurrent()
            assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
            assertTrue(factory.transports.last().sentTexts().none { it.contains("assist_pipeline/run") })
            assertFalse(vm.uiState.value.autoListenPending)
        }

    @Test
    fun cancelWithdrawsPendingAutoListen() = runWearTest { factory, vm, store ->
        // Cold start with the invocation waiting for the connection.
        store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
        vm.onScreenStart()
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        vm.onAssistantInvocation()
        runCurrent()

        // The wait is visible in the UI state (CodeRabbit review, PR #52).
        assertTrue(vm.uiState.value.autoListenPending)

        // Cancel withdraws the queued invocation: the recovering connection
        // never starts a run.
        vm.cancel()
        runCurrent()
        assertFalse(vm.uiState.value.autoListenPending)
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        runCurrent()
        assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
    }

    @Test
    fun startThenStopTalking() = runTest {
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
            // Keep a reference to the audio input so the test can verify
            // that the second toggle called stop() on it.
            val audioInput = OpenAudioInput()
            val vm = WearViewModel(
                store = store,
                connection = connection,
                audioInputFactory = { audioInput },
                audioOutputFactory = { FakeAudioOutput() },
                micPermissionGranted = { true },
            )
            store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
            vm.onScreenStart()
            runCurrent()
            val transport = factory.transports.last()
            transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
            runCurrent()
            transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
            runCurrent()
            assertEquals(AssistStatus.IDLE, vm.uiState.value.status)

            // First tap: starts listening (issue #48, tap-to-toggle; the
            // button sends an explicit start or stop from the rendered
            // state — CodeRabbit review, PR #52).
            assertTrue(vm.startTalking())
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            awaitUntil { vm.uiState.value.status == AssistStatus.LISTENING }
            assertFalse(audioInput.stopped)

            // Second tap: stops the audio input, sending the speech.
            vm.stopTalking()
            runCurrent()
            assertTrue(audioInput.stopped)
            vm.cancel()
            runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun startWhileSpeakingInterruptsReply() =
        runWearTest(audioInputFactory = { OpenAudioInput() }) { factory, vm, store ->
            val transport = connect(store, vm, factory)

            // Get to SPEAKING state.
            assertTrue(vm.startTalking())
            runCurrent()
            awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
            val id = runCommandId(transport)
            transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
            transport.serverSends(
                """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv"},"timestamp":"t"}}""",
            )
            transport.serverSends(
                """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
            )
            runCurrent()
            // Stop the audio input so the run can proceed to the reply.
            vm.stopTalking()
            runCurrent()
            transport.serverSends(
                """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"What time is it"}},"timestamp":"t"}}""",
            )
            transport.serverSends(
                """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"It is noon"}}},"conversation_id":"conv","continue_conversation":false}},"timestamp":"t"}}""",
            )
            transport.serverSends(
                """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/reply.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}}""",
            )
            awaitUntil { vm.uiState.value.status == AssistStatus.SPEAKING }

            // A tap while speaking interrupts the reply and starts a new run
            // (spec 01: starting to talk stops playback).
            assertTrue(vm.startTalking())
            runCurrent()
            awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
            vm.cancel()
            runCurrent()
        }

    /** Runs [block] with the ViewModel on a shared test connection. */
    private fun runWearTest(
        micPermission: () -> Boolean = { true },
        assistantRoleHeld: () -> Boolean = { true },
        audioInputFactory: () -> hassava.core.AudioInput = { FakeAudioInput() },
        block: suspend TestScope.(factory: FakeTransportFactory, vm: WearViewModel, store: FakeStore) -> Unit,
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
            val vm = WearViewModel(
                store = store,
                connection = connection,
                audioInputFactory = audioInputFactory,
                audioOutputFactory = { FakeAudioOutput() },
                micPermissionGranted = micPermission,
                assistantRoleHeld = assistantRoleHeld,
            )
            block(factory, vm, store)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Stores a profile and drives the fake server through auth. */
    private suspend fun TestScope.connect(
        store: FakeStore,
        vm: WearViewModel,
        factory: FakeTransportFactory,
    ): FakeTransport {
        store.putAll(mapOf(ProfileKeys.URL to "http://ha.local:8123", ProfileKeys.TOKEN to "TOKEN"))
        vm.onScreenStart()
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.IDLE, vm.uiState.value.status)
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
