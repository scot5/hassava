@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.app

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
 * Tests for the assistant sheet (issue #33): the sheet and the main app share
 * one HA connection but keep fully separate session threads and conversation
 * ids, and the sheet reports when hassava is not configured.
 */
class AssistantViewModelTest {

    @Test
    fun notConfiguredShowsWarning() = runSheetTest { _, sheet, _ ->
        // No stored profile: the sheet says so and offers to open the main app.
        assertFalse(sheet.uiState.value.configured)
    }

    @Test
    fun configuredSheetSeesTheSharedConnection() = runSheetTest { factory, sheet, main ->
        connect(main, factory)
        assertTrue(sheet.uiState.value.configured)
        assertEquals(AssistStatus.IDLE, sheet.uiState.value.status)
        // One connection for both screens (issue #33, owner decision).
        assertEquals(1, factory.transports.size)
    }

    @Test
    fun mainRunLandsOnlyInTheMainThread() = runSheetTest { factory, sheet, main ->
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
                ThreadItem.UserMessage(0, "Turn on the light", typed = true, pending = false),
                ThreadItem.AssistantReply(1, "The light is on"),
            ),
            main.uiState.value.thread,
        )
        assertTrue(sheet.uiState.value.thread.isEmpty())
    }

    @Test
    fun sheetRunLandsOnlyInTheSheetThread() = runSheetTest { factory, sheet, main ->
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
                ThreadItem.UserMessage(0, "What time is it", typed = false, pending = false),
                ThreadItem.AssistantReply(1, "It is noon"),
            ),
            sheet.uiState.value.thread,
        )
        assertTrue(main.uiState.value.thread.isEmpty())
        // Still one connection for both screens.
        assertEquals(1, factory.transports.size)
    }

    @Test
    fun followUpKeepsEachScreensOwnConversationId() = runSheetTest { factory, sheet, main ->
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

    /** Runs [block] with both screens on one shared connection (issue #33). */
    private fun runSheetTest(
        block: suspend TestScope.(factory: FakeTransportFactory, sheet: AssistantViewModel, main: AppViewModel) -> Unit,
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
                audioInputFactory = { FakeAudioInput() },
                audioOutputFactory = { FakeAudioOutput() },
            )
            val sheet = AssistantViewModel(
                connection = connection,
                audioInputFactory = { FakeAudioInput() },
                audioOutputFactory = { FakeAudioOutput() },
            )
            block(factory, sheet, main)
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
