@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

import hassava.core.AssistStatus
import hassava.core.AudioInput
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
 * Tests for the assistant sheet (issue #33): the sheet and the main app share
 * one HA connection but keep fully separate session threads and conversation
 * ids, the sheet reports when hassava is not configured, the waiting slot and
 * cancellation are scoped across the two screens (CodeRabbit review of PR
 * #36), and hiding the sheet counts as closing (owner decision 2026-12-25).
 * Issue #35: the system gesture invocation starts listening immediately,
 * waits for a cold connection, and stays silent without a profile, without
 * the microphone permission, during another screen's run or reply, or once
 * hidden.
 */
class AssistantViewModelTest {

    @Test
    fun notConfiguredShowsWarning() = runSheetTest { _, sheet, _, _ ->
        // No stored profile: the sheet says so and offers to open the main app.
        assertFalse(sheet.uiState.value.configured)
    }

    @Test
    fun configuredSheetSeesTheSharedConnection() = runSheetTest { factory, sheet, main, _ ->
        connect(main, factory)
        assertTrue(sheet.uiState.value.configured)
        assertEquals(AssistStatus.IDLE, sheet.uiState.value.status)
        // One connection for both screens (issue #33, owner decision).
        assertEquals(1, factory.transports.size)
    }

    @Test
    fun mainRunLandsOnlyInTheMainThread() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        assertTrue(main.sendTyped("Turn on the light"))
        runCurrent()
        val id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-main"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"The light is on"}}},"conversation_id":"conv-main","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        // The main thread has the exchange; the sheet thread stays empty.
        assertEquals(
            listOf(
                ThreadItem.UserMessage(0, "Turn on the light", typed = true, pending = false, sent = true),
                ThreadItem.AssistantReply(1, "The light is on"),
            ),
            main.uiState.value.thread,
        )
        assertTrue(sheet.uiState.value.thread.isEmpty())
    }

    @Test
    fun sheetRunLandsOnlyInTheSheetThread() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // A voice run from the sheet: press, transcript, reply (issue #30 flow).
        assertTrue(sheet.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-sheet","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"What time is it"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"It is noon"}}},"conversation_id":"conv-sheet","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        // The sheet thread has the exchange; the main thread stays empty.
        assertEquals(
            listOf(
                ThreadItem.UserMessage(0, "What time is it", typed = false, pending = false, sent = true),
                ThreadItem.AssistantReply(1, "It is noon"),
            ),
            sheet.uiState.value.thread,
        )
        assertTrue(main.uiState.value.thread.isEmpty())
        // Still one connection for both screens.
        assertEquals(1, factory.transports.size)
    }

    @Test
    fun followUpKeepsEachScreensOwnConversationId() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // One typed exchange on each screen, then a follow-up on each: the
        // conversation ids never cross (issue #33, owner decision).
        assertTrue(main.sendTyped("First main question"))
        runCurrent()
        var id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-main"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"Main answer"}}},"conversation_id":"conv-main","continue_conversation":true}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        assertTrue(sheet.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-sheet","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"First sheet question"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"Sheet answer"}}},"conversation_id":"conv-sheet","continue_conversation":true}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        runCurrent()

        // Follow-up on the main app continues conv-main, not conv-sheet.
        assertTrue(main.sendTyped("Second main question"))
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 3 }
        val followUp = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("assist_pipeline/run") },
        ).jsonObject
        assertEquals(
            "conv-main",
            followUp["conversation_id"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun sheetShowsCleartextWarningForLocalWsProfile() = runSheetTest { factory, sheet, main, _ ->
        // http://ha.local normalizes to ws://ha.local: local, so spec 01
        // allows it only with a warning — the sheet must show it too.
        connect(main, factory)
        assertTrue(sheet.uiState.value.configured)
        assertTrue(sheet.uiState.value.warning?.contains("clear text") == true)
    }

    @Test
    fun sheetShowsNoWarningForWssProfile() = runSheetTest { factory, sheet, main, _ ->
        main.saveSettings("https://ha.example.com", "TOKEN")
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        assertTrue(sheet.uiState.value.configured)
        assertEquals(null, sheet.uiState.value.warning)
    }

    @Test
    fun hiddenSheetRetractsItsRunAndStartsFreshNextTime() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // The sheet runs a voice command.
        assertTrue(sheet.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = runCommandId(transport)
        assertEquals(AssistStatus.LISTENING, sheet.uiState.value.status)

        // Hiding counts as closing (spec 06, owner decision 2026-12-25): the
        // run is retracted through the core and the thread is deleted.
        sheet.onHidden()
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("unsubscribe_events") } }
        val unsubscribe = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("unsubscribe_events") },
        ).jsonObject
        assertEquals(id, unsubscribe["subscription"]?.jsonPrimitive?.intOrNull)
        assertEquals(AssistStatus.IDLE, sheet.uiState.value.status)
        assertTrue(sheet.uiState.value.thread.isEmpty())
        // The main app still holds the connection: it stays up.
        assertEquals(1, factory.transports.size)

        // The next showing starts a fresh thread on the same connection.
        sheet.onShown()
        runCurrent()
        assertTrue(sheet.uiState.value.configured)
        assertTrue(sheet.uiState.value.thread.isEmpty())
        assertEquals(1, factory.transports.size)
    }

    @Test
    fun mainClearDoesNotCancelTheSheetsRun() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        assertTrue(sheet.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = runCommandId(transport)

        // Clear on the main app retracts only the main app's own run
        // (spec 06): the sheet's run keeps going.
        main.clearThread()
        runCurrent()
        assertEquals(AssistStatus.LISTENING, sheet.uiState.value.status)
        assertTrue(transport.sentTexts().none { it.contains("unsubscribe_events") })

        // Cancel on the sheet retracts the sheet's own run.
        sheet.cancel()
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("unsubscribe_events") } }
        val unsubscribe = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("unsubscribe_events") },
        ).jsonObject
        assertEquals(id, unsubscribe["subscription"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun waitingSlotIsSharedAcrossScreens() = runSheetTest { factory, sheet, main, _ ->
        connect(main, factory)
        factory.online = false
        factory.transports.last().close()
        runCurrent()
        assertEquals(AssistStatus.ERROR, main.uiState.value.status)

        // The main app's typed run waits for the connection...
        assertTrue(main.sendTyped("Turn off the lights"))
        runCurrent()
        assertTrue(main.uiState.value.waitingForConnection)

        // ...so the sheet's submissions are refused (spec 06: at most one
        // run waits at a time, across both screens).
        assertFalse(sheet.startTalking())

        // Once the main app retracts its waiting run, the sheet can submit.
        main.cancel()
        runCurrent()
        assertTrue(sheet.startTalking())
        runCurrent()
        assertTrue(sheet.uiState.value.waitingForConnection)

        // The connection recovers: the sheet's run dispatches, the main
        // app's cancelled run never does. Recovering also lets the test
        // end: a down connection retries forever and runTest would wait
        // for the reconnect loop.
        val transport = recoverConnection(factory)
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        runCurrent()
        assertFalse(sheet.uiState.value.waitingForConnection)
        assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })

        // While the sheet's run is active the main app is refused (one run
        // at a time, spec 01).
        awaitUntil { sheet.uiState.value.status == AssistStatus.LISTENING }
        assertFalse(main.sendTyped("And the bedroom?"))

        // The reply plays. The waiting slot cleared when the sheet's run
        // registered, so the main app can interrupt the playback (spec 01:
        // starting to talk stops playback) — a held slot would refuse even
        // at SPEAKING now that the slot is checked at every status.
        val id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-sheet","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"What time is it"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"It is noon"}}},"conversation_id":"conv-sheet","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/reply.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}}""",
        )
        awaitUntil { sheet.uiState.value.status == AssistStatus.SPEAKING }
        assertTrue(main.sendTyped("Turn off the lights"))
    }

    @Test
    fun heldSlotRefusesSubmissionsAtIdleStatus() = runSheetTest { factory, sheet, main, connection ->
        connect(main, factory)
        assertEquals(AssistStatus.IDLE, main.uiState.value.status)

        // Simulate the recovery window (CodeRabbit review of PR #36): the
        // core publishes Idle on auth_ok before the waiting run registers,
        // so the shared slot is held while the status reads Idle. Reserve
        // the slot directly and check that both screens are refused at this
        // status — the admission rule, without the scheduler interleaving.
        val token = Any()
        assertTrue(connection.reserveWaitingRun(token))
        assertFalse(main.sendTyped("Turn off the lights"))
        assertFalse(sheet.startTalking())

        // Once the slot is released, submissions are admitted again.
        connection.releaseWaitingRun(token)
        assertTrue(main.sendTyped("Turn off the lights"))
        runCurrent()
    }

    @Test
    fun invocationStartsListeningImmediately() = runSheetTest(
        // A realistic mic whose flow stays open: tap mode must still be
        // active once the run listens (issue #67 — an instantly completing
        // flow would end tap mode at once).
        audioInputFactory = { HangingAudioInput() },
    ) { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // The system assistant gesture invokes the sheet (issue #35): a
        // voice run starts right away, without a press on the talk button.
        sheet.onInvocation()
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { sheet.uiState.value.status == AssistStatus.LISTENING }
        // Tap-mode semantics (issue #38): the VAD ends speech on silence and
        // a second tap on the button cancels the run.
        assertTrue(sheet.uiState.value.tapModeActive)
        assertEquals(1, sheet.uiState.value.thread.size)
        // The main app's thread stays untouched (issue #33).
        assertTrue(main.uiState.value.thread.isEmpty())
    }

    @Test
    fun invocationWithoutProfileDoesNotListen() = runSheetTest { factory, sheet, _, _ ->
        // No stored profile: no connection can come up, so auto-listen must
        // not wait for one (issue #35); the sheet shows its warning.
        sheet.onInvocation()
        runCurrent()
        assertFalse(sheet.uiState.value.configured)
        assertEquals(AssistStatus.DISCONNECTED, sheet.uiState.value.status)
        assertTrue(sheet.uiState.value.thread.isEmpty())
        assertTrue(factory.transports.isEmpty())
    }

    @Test
    fun invocationWithoutMicPermissionDoesNotListen() =
        runSheetTest(micPermission = { false }) { factory, sheet, main, _ ->
            val transport = connect(main, factory)

            // The session window cannot show the permission dialog; the
            // button keeps its hint (issue #35).
            sheet.onInvocation()
            runCurrent()
            assertEquals(AssistStatus.IDLE, sheet.uiState.value.status)
            assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
            assertTrue(sheet.uiState.value.thread.isEmpty())
        }

    @Test
    fun coldInvocationWaitsForTheConnection() = runSheetTest { factory, sheet, main, _ ->
        // Cold start: a profile is stored but the connection is still being
        // established (no auth_ok yet, status DISCONNECTED).
        main.saveSettings("http://ha.local:8123", "TOKEN")
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.DISCONNECTED, sheet.uiState.value.status)

        // The invocation waits for the connection instead of starting a run
        // that admission would refuse (issue #35).
        sheet.onInvocation()
        runCurrent()
        assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })

        // Authenticated: the run starts right away.
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { sheet.uiState.value.status == AssistStatus.LISTENING }
    }

    @Test
    fun hiddenSheetCancelsPendingAutoListen() = runSheetTest { factory, sheet, main, _ ->
        // Cold start with the invocation waiting for the connection.
        main.saveSettings("http://ha.local:8123", "TOKEN")
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        sheet.onInvocation()
        runCurrent()

        // Hiding counts as closing (spec 06): the pending auto-listen is
        // cancelled, so the recovering connection never starts a run and a
        // hidden session never dispatches a command (issue #35).
        sheet.onHidden()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        runCurrent()
        assertEquals(AssistStatus.IDLE, sheet.uiState.value.status)
        assertTrue(transport.sentTexts().none { it.contains("assist_pipeline/run") })
        assertTrue(sheet.uiState.value.thread.isEmpty())
    }

    @Test
    fun invocationDuringAnotherScreensRunDoesNotListen() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // The main app is mid-run (spec 01: one run at a time).
        assertTrue(main.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        awaitUntil { main.uiState.value.status == AssistStatus.LISTENING }

        // The invocation does not start a second run; admission refuses and
        // the user talks via the button (issue #35).
        sheet.onInvocation()
        runCurrent()
        assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })
        assertTrue(sheet.uiState.value.thread.isEmpty())
        main.cancel()
        runCurrent()
    }

    @Test
    fun invocationDuringAnotherScreensReplyDoesNotListen() = runSheetTest { factory, sheet, main, _ ->
        val transport = connect(main, factory)

        // The main app's run reached the spoken reply (SPEAKING).
        assertTrue(main.startTalking())
        runCurrent()
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = runCommandId(transport)
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-main"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"What time is it"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"It is noon"}}},"conversation_id":"conv-main","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/reply.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}}""",
        )
        awaitUntil { main.uiState.value.status == AssistStatus.SPEAKING }

        // The invocation must not cut off the main screen's reply: admission
        // refuses at SPEAKING for auto-listen, so no second run goes out and
        // the reply keeps playing (issue #35, CodeRabbit review of PR #44).
        sheet.onInvocation()
        runCurrent()
        assertEquals(1, transport.sentTexts().count { it.contains("assist_pipeline/run") })
        assertTrue(sheet.uiState.value.thread.isEmpty())
        assertEquals(AssistStatus.SPEAKING, main.uiState.value.status)

        // The button keeps the interrupt (spec 01): an explicit press still
        // stops the reply and starts a new run.
        assertTrue(main.startTalking())
        runCurrent()
        main.cancel()
        runCurrent()
    }

    /** Runs [block] with both screens on one shared connection (issue #33). */
    private fun runSheetTest(
        micPermission: () -> Boolean = { true },
        audioInputFactory: () -> AudioInput = { FakeAudioInput() },
        block: suspend TestScope.(factory: FakeTransportFactory, sheet: AssistantViewModel, main: AppViewModel, connection: HaConnection) -> Unit,
    ) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val factory = FakeTransportFactory()
            val store = FakeStore()
            // An independent scope on the test scheduler, like viewModelScope
            // is independent of the test scope: runTest must not wait for the
            // connection loop.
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
            val main = AppViewModel(
                store = store,
                connection = connection,
                audioInputFactory = audioInputFactory,
                audioOutputFactory = { FakeAudioOutput() },
            )
            val sheet = AssistantViewModel(
                store = store,
                connection = connection,
                audioInputFactory = audioInputFactory,
                audioOutputFactory = { FakeAudioOutput() },
                micPermissionGranted = micPermission,
            )
            block(factory, sheet, main, connection)
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** Saves settings on the main app and drives the fake server through auth. */
    private suspend fun TestScope.connect(
        main: AppViewModel,
        factory: FakeTransportFactory,
    ): FakeTransport {
        main.saveSettings("http://ha.local:8123", "TOKEN")
        runCurrent()
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        runCurrent()
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        runCurrent()
        assertEquals(AssistStatus.IDLE, main.uiState.value.status)
        return transport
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
