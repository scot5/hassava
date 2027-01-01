@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class HaClientTest {

    @Test
    fun connectsAndAuthenticates() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        assertEquals(AssistStatus.IDLE, client.state.value.status)
        assertTrue(transport.sentTexts().any { it.contains("\"access_token\":\"TOKEN\"") })
    }

    @Test
    fun invalidTokenRaisesLoginExpiredAndStopsRetrying() = runTest {
        val factory = FakeTransportFactory()
        val client = HaClient(
            HaConfig("http://ha.local:8123", "BAD"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_invalid","message":"Invalid access token"}""")
        awaitUntil { client.state.value.error is HaError.LoginExpired }
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, factory.connectCount)
        assertEquals(AssistStatus.ERROR, client.state.value.status)
    }

    @Test
    fun typedQuestionReturnsReply() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)

        val events = mutableListOf<PipelineEvent>()
        val collectJob = launch { client.runTyped("Turn on the kitchen light").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val command = lastRunCommand(transport)
        assertEquals("intent", command["start_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals("intent", command["end_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            "Turn on the kitchen light",
            command["input"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull,
        )
        val id = command["id"]!!.jsonPrimitive.intOrNull!!

        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":null,"timeout":60}},"timestamp":"2026-01-01T00:00:00Z"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-start","data":{"engine":"conversation.home_assistant","language":"en","intent_input":"Turn on the kitchen light"},"timestamp":"2026-01-01T00:00:01Z"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"processed_locally":false,"intent_output":{"response":{"speech":{"plain":{"speech":"The kitchen light is on"}},"language":"en","response_type":"action_done"},"conversation_id":"conv-1","continue_conversation":false}},"timestamp":"2026-01-01T00:00:02Z"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"2026-01-01T00:00:03Z"}}""",
        )
        collectJob.join()

        assertTrue(events.contains(PipelineEvent.RunStarted("conv-1", "pid-1", "en")))
        assertTrue(events.contains(PipelineEvent.ReplyReceived("The kitchen light is on", "conv-1", false)))
        assertTrue(events.contains(PipelineEvent.RunFinished))
        assertEquals(AssistStatus.IDLE, client.state.value.status)
        assertEquals("The kitchen light is on", client.state.value.replyText)
        assertEquals("Turn on the kitchen light", client.state.value.transcript)
    }

    @Test
    fun followUpPassesConversationId() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)

        val first = launch { client.runTyped("Turn on the light").collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id1 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(transport, id1, "conv-1", "The light is on")
        first.join()

        val second = launch { client.runTyped("And the bedroom?", "conv-1").collect {} }
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        val command2 = lastRunCommand(transport)
        assertEquals("conv-1", command2["conversation_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            "And the bedroom?",
            command2["input"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull,
        )
        val id2 = command2["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(transport, id2, "conv-1", "The bedroom light is on")
        second.join()
    }

    @Test
    fun pipelineErrorEventSurfacesHaMessage() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Do something").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"error","data":{"code":"intent-failed","message":"Intent recognition failed"},"timestamp":"t"}}""",
        )
        job.join()
        assertTrue(events.contains(PipelineEvent.Failed("intent-failed", "Intent recognition failed")))
        val error = client.state.value.error
        assertTrue(error is HaError.PipelineFailure)
        assertEquals("intent-failed", error.code)
        assertEquals(AssistStatus.ERROR, client.state.value.status)
    }

    @Test
    fun failedResultSurfacesHaMessage() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Do something").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends(
            """{"id":$id,"type":"result","success":false,"error":{"code":"pipeline-not-found","message":"Pipeline not found: id=xyz"}}""",
        )
        job.join()
        assertTrue(events.contains(PipelineEvent.Failed("pipeline-not-found", "Pipeline not found: id=xyz")))
        assertTrue(client.state.value.error is HaError.PipelineFailure)
    }

    @Test
    fun answersPingWithPong() = runTest {
        val factory = FakeTransportFactory()
        val (_, transport) = connectClient(factory)
        transport.serverSends("""{"type":"ping"}""")
        awaitUntil { transport.sentTexts().contains("""{"type":"pong"}""") }
    }

    @Test
    fun reconnectsAfterConnectionLoss() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        transport.close()
        awaitUntil { factory.connectCount >= 2 }
        val second = factory.transports.last()
        second.serverSends("""{"type":"auth_required"}""")
        awaitUntil { second.sentTexts().isNotEmpty() }
        second.serverSends("""{"type":"auth_ok"}""")
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
        assertEquals(2, factory.connectCount)
    }

    @Test
    fun retriesInitialConnectionWithBackoff() = runTest {
        val factory = FakeTransportFactory().apply { failuresBeforeSuccess = 2 }
        val client = HaClient(
            HaConfig("http://ha.local:8123", "TOKEN"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_ok"}""")
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
        assertEquals(3, factory.connectCount)
    }

    @Test
    fun activeRunEndsWhenConnectionDrops() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Hello").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        transport.close()
        job.join()
        assertTrue(events.contains(PipelineEvent.ConnectionLost))
        assertEquals(AssistStatus.ERROR, client.state.value.status)
        assertTrue(client.state.value.error is HaError.Unreachable)
    }

    @Test
    fun cancelUnsubscribesActiveRun() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Long command").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        client.cancelActiveRun()
        job.join()
        awaitUntil { transport.sentTexts().any { it.contains("unsubscribe_events") } }
        val unsubscribe = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("unsubscribe_events") },
        ).jsonObject
        // HA requires a fresh command id and the run id as "subscription".
        assertEquals("unsubscribe_events", unsubscribe["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals(id, unsubscribe["subscription"]?.jsonPrimitive?.intOrNull)
        val commandId = unsubscribe["id"]!!.jsonPrimitive.intOrNull!!
        assertTrue(commandId != id)
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
    }

    @Test
    fun cancelWithOwnerRetiresOnlyThatOwnersRun() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val ownerA = Any()
        val ownerB = Any()
        val jobA = launch { client.runTyped("First command", owner = ownerA).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        // A second run from another owner retires the first (one run at a
        // time, spec 01); its collector ends on the closed channel.
        val jobB = launch { client.runTyped("Second command", owner = ownerB).collect {} }
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        val idB = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        jobA.join()
        awaitUntil { client.state.value.status == AssistStatus.PROCESSING }

        fun unsubscribedRunIds(): List<Int> = transport.sentTexts()
            .filter { it.contains("unsubscribe_events") }
            .map {
                Json.parseToJsonElement(it).jsonObject["subscription"]!!.jsonPrimitive.intOrNull!!
            }

        // Cancelling with the first owner's token retires nothing: the
        // current run belongs to the second owner (issue #33).
        client.cancelActiveRun(ownerA)
        runCurrent()
        assertEquals(AssistStatus.PROCESSING, client.state.value.status)
        assertTrue(idB !in unsubscribedRunIds())

        // Cancelling with the second owner's token retires its run.
        client.cancelActiveRun(ownerB)
        jobB.join()
        awaitUntil { idB in unsubscribedRunIds() }
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
    }

    @Test
    fun stopFinishesActiveRunCollectors() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Long command").toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        client.stop()
        // The collector must finish instead of waiting on a dead connection.
        withTimeout(5_000) { job.join() }
        assertTrue(events.none { it == PipelineEvent.RunFinished })
    }

    @Test
    fun questionDuringReconnectSurvivesFailedAttempt() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        factory.failuresBeforeSuccess = 1
        transport.close()
        runCurrent() // the drop is processed; the loop is in its backoff delay
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runTyped("Hello").toList(events) }
        runCurrent() // the question captures the pending connect signal and waits
        advanceTimeBy(15) // first backoff (10 ms): this attempt fails once
        runCurrent()
        advanceTimeBy(25) // second backoff (20 ms): the next attempt connects
        runCurrent()
        assertEquals(2, factory.transports.size)
        val second = factory.transports.last()
        second.serverSends("""{"type":"auth_required"}""")
        awaitUntil { second.sentTexts().isNotEmpty() }
        second.serverSends("""{"type":"auth_ok"}""")
        // The waiter held the signal across the failed attempt, so the
        // authentication releases it and the question is sent.
        awaitUntil { second.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(second)["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(second, id, "conv-1", "Hi")
        job.join()
        assertTrue(events.contains(PipelineEvent.ReplyReceived("Hi", "conv-1", false)))
    }

    @Test
    fun voiceRunBuffersAudioWhileConnectionWaitsAndSendsOnRecovery() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        transport.close()
        runCurrent() // the drop is processed; the loop is in its backoff delay
        val input = FakeAudioInput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(input, FakeAudioOutput()).toList(events) }
        // Capture starts at run start, before the connection wait (issue #67).
        awaitUntil { input.startCount == 1 }

        // Speech during the wait is captured, but nothing reaches HA: no run
        // command and no audio on any transport.
        input.send(byteArrayOf(1, 2))
        input.send(byteArrayOf(3, 4))
        runCurrent()
        assertTrue(factory.transports.all { t -> t.sentTexts().none { it.contains("assist_pipeline/run") } })
        assertTrue(factory.transports.all { t -> t.sent.none { it is HaFrame.Binary } })

        // The user releases while still offline: the capture flow completes
        // and the buffered chunks wait for the connection.
        input.stop()

        // The connection recovers; the run registers on the new transport.
        awaitUntil { factory.connectCount >= 2 }
        val second = factory.transports.last()
        second.serverSends("""{"type":"auth_required"}""")
        awaitUntil { second.sentTexts().isNotEmpty() }
        second.serverSends("""{"type":"auth_ok"}""")
        awaitUntil { second.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(second)["id"]!!.jsonPrimitive.intOrNull!!
        second.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        second.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        second.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )

        // The buffered chunks flush in capture order, each prefixed with the
        // handler id byte, then the handler byte alone marks the end of speech.
        awaitUntil { second.sent.filterIsInstance<HaFrame.Binary>().size >= 3 }
        val binaries = second.sent.filterIsInstance<HaFrame.Binary>()
        assertEquals(listOf<Byte>(3, 1, 2), binaries[0].data.toList())
        assertEquals(listOf<Byte>(3, 3, 4), binaries[1].data.toList())
        assertEquals(listOf<Byte>(3), binaries[2].data.toList())

        second.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        job.join()
    }

    @Test
    fun audioFailureWhileConnectionWaitsSurfacesErrorWithoutRegistering() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        transport.close()
        runCurrent() // the drop is processed; the loop is in its backoff delay
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(DeniedAudioInput(), FakeAudioOutput()).toList(events) }
        job.join()
        // The microphone failed while the run waited for the connection: the
        // error surfaces immediately, and no run is registered (issue #67).
        assertTrue(events.any { it is PipelineEvent.Failed && it.code == "mic-permission-missing" })
        assertTrue(factory.transports.all { t -> t.sentTexts().none { it.contains("assist_pipeline/run") } })
    }

    @Test
    fun ordinaryCaptureFailureWhileConnectionWaitsSurfacesErrorWithoutRegistering() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        transport.close()
        runCurrent() // the drop is processed; the loop is in its backoff delay
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(FailingAudioInput(), FakeAudioOutput()).toList(events) }
        job.join()
        // An ordinary recorder exception (not an HaException) while the run
        // waits for the connection also fails the run fast, without
        // registering (issue #67 review): the waiter must not stay pending
        // for a capture that already failed.
        assertTrue(events.any { it is PipelineEvent.Failed && it.code == "audio-input" })
        assertTrue(factory.transports.all { t -> t.sentTexts().none { it.contains("assist_pipeline/run") } })
    }

    @Test
    fun audioFailureTiedWithConnectionRecoveryStillFailsWithoutRegistering() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        transport.close()
        runCurrent() // the drop is processed; the loop is in its backoff delay
        val input = FailOnCommandAudioInput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(input, FakeAudioOutput()).toList(events) }
        runCurrent() // capture starts; the run waits for the connection
        // The connection recovers and the microphone fails in the same
        // scheduler batch, the recovery first: the failure still wins the tie
        // and the run fails without registering (issue #67, PR #68 review).
        advanceTimeBy(15) // first backoff (10 ms): the retry connects
        val second = factory.transports.last()
        second.serverSends("""{"type":"auth_required"}""")
        awaitUntil { second.sentTexts().isNotEmpty() }
        second.serverSends("""{"type":"auth_ok"}""")
        input.fail(IllegalStateException("AudioRecord.read failed: -3"))
        runCurrent()
        job.join()
        assertTrue(events.any { it is PipelineEvent.Failed && it.code == "audio-input" })
        assertTrue(factory.transports.all { t -> t.sentTexts().none { it.contains("assist_pipeline/run") } })
    }

    @Test
    fun eventForCancelledRunIsIgnored() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val job = launch { client.runTyped("Long command").collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        client.cancelActiveRun()
        // The cancel coroutine closes the run channel; an event that arrives
        // before the collector's cleanup must not reach the closed channel and
        // must not disturb the connection.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-end","data":null},"timestamp":"t"}""",
        )
        runCurrent()
        job.join()
        assertEquals(1, factory.connectCount)
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun voiceRunStreamsAudioAndPlaysReply() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val input = FakeAudioInput()
        val output = FakeAudioOutput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(input, output).toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val command = lastRunCommand(transport)
        assertEquals("stt", command["start_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals("tts", command["end_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals(16000, command["input"]?.jsonObject?.get("sample_rate")?.jsonPrimitive?.intOrNull)
        val id = command["id"]!!.jsonPrimitive.intOrNull!!

        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3,"timeout":60}},"timestamp":"t"}}""",
        )
        // No audio may flow before stt-start (spec 01).
        input.send(byteArrayOf(1, 2))
        runCurrent()
        assertTrue(transport.sent.none { it is HaFrame.Binary })

        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}}""",
        )
        awaitUntil { transport.sent.any { it is HaFrame.Binary } }
        val chunk = transport.sent.filterIsInstance<HaFrame.Binary>().first()
        // Every binary chunk is prefixed with the handler id byte.
        assertEquals(3, chunk.data[0].toInt())
        assertEquals(1, chunk.data[1].toInt())
        assertEquals(2, chunk.data[2].toInt())
        assertEquals(AssistStatus.LISTENING, client.state.value.status)

        // Releasing the button completes the input flow; the handler byte
        // alone marks the end of speech.
        input.stop()
        awaitUntil { transport.sent.filterIsInstance<HaFrame.Binary>().any { it.data.size == 1 } }
        val endByte = transport.sent.filterIsInstance<HaFrame.Binary>().last()
        assertEquals(1, endByte.data.size)
        assertEquals(3, endByte.data[0].toInt())
        awaitUntil { client.state.value.status == AssistStatus.PROCESSING }

        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-end","data":{"stt_output":{"text":"Turn on the light"}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"The light is on"}}},"conversation_id":"conv-1","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}}""",
        )
        awaitUntil { output.played.isNotEmpty() }
        // The relative tts-end URL is resolved against the HA URL (spec 01).
        assertEquals(listOf("http://ha.local:8123/api/tts_proxy/abc.mp3"), output.played)
        assertEquals(AssistStatus.SPEAKING, client.state.value.status)

        output.finishPlayback()
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        job.join()
        assertEquals(AssistStatus.IDLE, client.state.value.status)
        assertEquals("Turn on the light", client.state.value.transcript)
        assertEquals("The light is on", client.state.value.replyText)
        assertTrue(events.contains(PipelineEvent.TranscriptReceived("Turn on the light")))
        assertTrue(
            events.any {
                it is PipelineEvent.TtsAudioReady && it.url == "http://ha.local:8123/api/tts_proxy/abc.mp3"
            },
        )
    }

    @Test
    fun cancelStopsRecordingAndPlayback() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val input = FakeAudioInput()
        val output = FakeAudioOutput()
        val job = launch { client.runVoice(input, output).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { input.startCount == 1 }
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3"}},"timestamp":"t"}}""",
        )
        awaitUntil { output.played.isNotEmpty() }
        assertEquals(AssistStatus.SPEAKING, client.state.value.status)

        client.cancelActiveRun()
        job.join()
        // Cancelling stops both recording and playback (spec 01).
        assertTrue(input.stopCount >= 1)
        assertEquals(1, output.stopCount)
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
        awaitUntil { transport.sentTexts().any { it.contains("unsubscribe_events") } }
    }

    @Test
    fun noSpeechMapsToNoSpeechDetected() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val input = FakeAudioInput()
        val output = FakeAudioOutput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(input, output).toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { input.startCount == 1 }
        input.stop()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"error","data":{"code":"stt-no-text-recognized","message":"No text recognized"},"timestamp":"t"}}""",
        )
        job.join()
        assertTrue(client.state.value.error is HaError.NoSpeechDetected)
        assertEquals(AssistStatus.ERROR, client.state.value.status)
        assertTrue(events.contains(PipelineEvent.Failed("stt-no-text-recognized", "No text recognized")))
    }

    @Test
    fun micPermissionMissingSurfacesError() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val output = FakeAudioOutput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(DeniedAudioInput(), output).toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        job.join()
        assertTrue(client.state.value.error is HaError.MicPermissionMissing)
        assertEquals(AssistStatus.ERROR, client.state.value.status)
        assertTrue(events.any { it is PipelineEvent.Failed && it.code == "mic-permission-missing" })
    }

    @Test
    fun talkingOverAReplyStopsPlayback() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val firstInput = FakeAudioInput()
        val firstOutput = FakeAudioOutput()
        val first = launch { client.runVoice(firstInput, firstOutput).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id1 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id1,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { firstInput.startCount == 1 }
        firstInput.stop()
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3"}},"timestamp":"t"}}""",
        )
        awaitUntil { firstOutput.played.isNotEmpty() }

        // Starting to talk while a reply is playing stops playback (spec 01).
        val second = launch { client.runVoice(FakeAudioInput(), FakeAudioOutput()).collect {} }
        awaitUntil { firstOutput.stopCount == 1 }
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        val id2 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id2,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id2,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-2","runner_data":{"stt_binary_handler_id":4}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id2,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id2,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        second.join()
        transport.serverSends("""{"id":$id1,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        first.join()
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun interruptDuringPlaybackSendsIncreasingIds() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val firstOutput = FakeAudioOutput()
        val first = launch { client.runVoice(FakeAudioInput(), firstOutput).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id1 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id1,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3"}},"timestamp":"t"}}""",
        )
        awaitUntil { firstOutput.played.isNotEmpty() }

        // Pressing hold-to-talk during the reply retires the first run: its
        // unsubscribe goes out before the new run command. HA requires message
        // ids to increase on the wire (id_reuse), so the sent ids must too.
        val second = launch { client.runVoice(FakeAudioInput(), FakeAudioOutput()).collect {} }
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        val ids = transport.sentTexts().mapNotNull { text ->
            Json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.intOrNull
        }
        assertEquals(ids.distinct().sorted(), ids, "message ids must increase on the wire")

        val id2 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id2,"type":"result","success":true,"result":null}""")
        transport.serverSends("""{"id":$id2,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
        second.join()
        first.join()
    }

    @Test
    fun retiredRunCannotUpdateState() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val firstInput = FakeAudioInput()
        val first = launch { client.runVoice(firstInput, FakeAudioOutput()).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id1 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id1,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { firstInput.startCount == 1 }
        assertEquals(AssistStatus.LISTENING, client.state.value.status)

        // A second run retires the first: HA is unsubscribed for it.
        val second = launch { client.runVoice(FakeAudioInput(), FakeAudioOutput()).collect {} }
        awaitUntil { transport.sentTexts().count { it.contains("assist_pipeline/run") } >= 2 }
        val id2 = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        awaitUntil {
            transport.sentTexts().any {
                it.contains("unsubscribe_events") && it.contains("\"subscription\":$id1")
            }
        }
        first.join()
        assertEquals(AssistStatus.LISTENING, client.state.value.status)

        // A late run-end from the retired run must not touch the state.
        transport.serverSends(
            """{"id":$id1,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""",
        )
        runCurrent()
        assertEquals(AssistStatus.LISTENING, client.state.value.status)

        transport.serverSends("""{"id":$id2,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id2,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""",
        )
        second.join()
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun cancelDiscardsQueuedPlayback() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val input = FakeAudioInput()
        val output = FakeAudioOutput()
        val job = launch { client.runVoice(input, output).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { input.startCount == 1 }
        input.stop()
        // The first reply is playing; a second tts-end queues behind it while
        // the loop is suspended in playback.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/a.mp3"}},"timestamp":"t"}}""",
        )
        awaitUntil { output.played.size == 1 }
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/b.mp3"}},"timestamp":"t"}}""",
        )
        runCurrent()
        client.cancelActiveRun()
        job.join()
        // The queued tts-end must not start playback after the cancel returned.
        assertEquals(1, output.played.size)
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun micFailureUnsubscribesRun() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val job = launch { client.runVoice(DeniedAudioInput(), FakeAudioOutput()).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        job.join()
        assertTrue(client.state.value.error is HaError.MicPermissionMissing)
        // HA is told to stop the run instead of waiting for audio until its
        // pipeline timeout.
        awaitUntil {
            transport.sentTexts().any {
                it.contains("unsubscribe_events") && it.contains("\"subscription\":$id")
            }
        }
    }

    @Test
    fun collectorCancellationStillUnsubscribes() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        // Gate the unsubscribe send: the collector is cancelled while the
        // cleanup tries to send, and the send must still reach HA.
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        transport.beforeSend = { frame ->
            if ((frame as? HaFrame.Text)?.text?.contains("unsubscribe_events") == true) {
                entered.complete(Unit)
                gate.await()
            }
        }
        val job = launch { client.runVoice(FakeAudioInput(), FakeAudioOutput()).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { client.state.value.status == AssistStatus.LISTENING }
        job.cancel()
        // The cleanup runs in the cancelled coroutine and reaches the gated
        // send; only NonCancellable cleanup lets it through.
        entered.await()
        gate.complete(Unit)
        awaitUntil {
            transport.sentTexts().any {
                it.contains("unsubscribe_events") && it.contains("\"subscription\":$id")
            }
        }
    }

    @Test
    fun disconnectDiscardsQueuedPlayback() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val input = FakeAudioInput()
        val output = FakeAudioOutput()
        val events = mutableListOf<PipelineEvent>()
        val job = launch { client.runVoice(input, output).toList(events) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        awaitUntil { input.startCount == 1 }
        input.stop()
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/a.mp3"}},"timestamp":"t"}}""",
        )
        awaitUntil { output.played.size == 1 }
        // A second tts-end queues behind the suspended playback, then the
        // connection drops.
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/b.mp3"}},"timestamp":"t"}}""",
        )
        runCurrent()
        transport.close()
        job.join()
        // The queued tts-end must not start playback on the dead connection,
        // and the collector still learns the connection dropped.
        assertEquals(1, output.played.size)
        assertTrue(events.contains(PipelineEvent.ConnectionLost))
        assertTrue(client.state.value.error is HaError.Unreachable)
    }

    @Test
    fun cancelDuringPlaybackStartupPlaysNothing() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val output = FakeAudioOutput()
        // Pause the run loop at playback startup, after its currency check.
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        output.beforePlay = {
            entered.complete(Unit)
            gate.await()
        }
        val job = launch { client.runVoice(FakeAudioInput(), output).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/a.mp3"}},"timestamp":"t"}}""",
        )
        entered.await()
        // Cancel retires the run and stops the audio while the loop is
        // between its currency check and the playback start.
        client.cancelActiveRun()
        awaitUntil { output.stopCount > 0 }
        gate.complete(Unit)
        job.join()
        // The latched stop refuses the playback that was already on its way.
        assertTrue(output.played.isEmpty())
    }

    @Test
    fun stopDuringPlaybackStartupPlaysNothing() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport) = connectClient(factory)
        val output = FakeAudioOutput()
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        output.beforePlay = {
            entered.complete(Unit)
            gate.await()
        }
        val job = launch { client.runVoice(FakeAudioInput(), output).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val id = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":3}},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"stt-start","data":{},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/a.mp3"}},"timestamp":"t"}}""",
        )
        entered.await()
        // stop() retires the runs before stopping the audio.
        client.stop()
        awaitUntil { output.stopCount > 0 }
        gate.complete(Unit)
        job.join()
        assertTrue(output.played.isEmpty())
    }

    @Test
    fun registersThenRunsPassDeviceId() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        val register = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/register") },
        ).jsonObject
        assertEquals("cid-1", register["client_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Test phone", register["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("android", register["platform"]?.jsonPrimitive?.contentOrNull)
        assertEquals("0.3", register["app_version"]?.jsonPrimitive?.contentOrNull)
        assertEquals("volume", register["capabilities"]?.jsonArray?.get(0)?.jsonPrimitive?.contentOrNull)

        val job = launch { client.runTyped("Hi").collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val run = lastRunCommand(transport)
        assertEquals("dev-123", run["device_id"]?.jsonPrimitive?.contentOrNull)
        finishRun(transport, run["id"]!!.jsonPrimitive.intOrNull!!, "conv-1", "Hello")
        job.join()
    }

    @Test
    fun registrationFailureKeepsTheVoiceLoopWorking() = runTest {
        val factory = FakeTransportFactory()
        val client = HaClient(
            HaConfig("http://ha.local:8123", "TOKEN"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
            clientInfo = ClientInfo("cid-1", "Test phone", "android", "0.3"),
            deviceController = FakeDeviceController(),
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.12.3"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.12.3"}""")
        awaitUntil { transport.sentTexts().any { it.contains("hassava/register") } }
        val register = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/register") },
        ).jsonObject
        val registerId = register["id"]!!.jsonPrimitive.intOrNull!!
        // The integration is not installed: HA answers unknown_command.
        transport.serverSends(
            """{"id":$registerId,"type":"result","success":false,"error":{"code":"unknown_command","message":"Unknown command."}}""",
        )
        advanceTimeBy(100)
        runCurrent()
        assertTrue(transport.sentTexts().none { it.contains("hassava/subscribe_commands") })

        // The voice loop still works, without a device id.
        val job = launch { client.runTyped("Hi").collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val run = lastRunCommand(transport)
        assertNull(run["device_id"])
        finishRun(transport, run["id"]!!.jsonPrimitive.intOrNull!!, "conv-1", "Hello")
        job.join()
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun executesPushedCommandAndReportsTheResult() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, subscriptionId) = connectRegisteredClient(factory, controller)
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-1", "volume.set", """{"volume":0.3}""", "2026-12-25T12:05:00Z"),
        )
        awaitUntil { controller.executed.isNotEmpty() }
        assertEquals("cmd-1", controller.executed[0].id)
        assertEquals("volume.set", controller.executed[0].name)
        awaitUntil { transport.sentTexts().any { it.contains("hassava/command_result") } }
        val result = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/command_result") },
        ).jsonObject
        assertEquals("cmd-1", result["command_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("success", result["result"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun failedCommandReportsTheReason() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController(result = CommandResult.Failed("stream busy"))
        val (_, transport, subscriptionId) = connectRegisteredClient(factory, controller)
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        awaitUntil { transport.sentTexts().any { it.contains("hassava/command_result") } }
        val result = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/command_result") },
        ).jsonObject
        assertEquals("failed", result["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals("stream busy", result["error"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun dropsExpiredAndDuplicateCommands() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, subscriptionId) = connectRegisteredClient(factory, controller)
        // Expired before the fake clock's now (12:00): dropped unexecuted.
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-old", "volume.set", "{}", "2026-12-25T11:00:00Z"),
        )
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        // Duplicate id: ignored (spec 02).
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        awaitUntil { controller.executed.size == 1 }
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, controller.executed.size)
        assertEquals("cmd-1", controller.executed[0].id)
        assertEquals(1, transport.sentTexts().count { it.contains("hassava/command_result") })
    }

    @Test
    fun reconnectRegistersAgain() = runTest {
        val factory = FakeTransportFactory()
        val (_, transport, _) = connectRegisteredClient(factory)
        transport.close()
        awaitUntil { factory.transports.size >= 2 }
        val transport2 = factory.transports.last()
        transport2.serverSends("""{"type":"auth_required","ha_version":"2026.12.3"}""")
        awaitUntil { transport2.sentTexts().isNotEmpty() }
        transport2.serverSends("""{"type":"auth_ok","ha_version":"2026.12.3"}""")
        awaitUntil { transport2.sentTexts().any { it.contains("hassava/register") } }
    }

    @Test
    fun subscribeAckTimeoutRetriesWithFreshId() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, firstSubscriptionId) = connectRegisteredClient(
            factory, controller, answerSubscribe = false,
        )
        // The subscribe acknowledgement is lost. After the session timeout
        // the client retries with a fresh, higher message id: HA records the
        // subscription before it answers, so giving up would lose command
        // delivery until the next reconnect (spec 02).
        advanceTimeBy(11_000)
        runCurrent()
        awaitUntil {
            transport.sentTexts().count { it.contains("hassava/subscribe_commands") } >= 2
        }
        val subscribes = transport.sentTexts()
            .filter { it.contains("hassava/subscribe_commands") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val firstId = subscribes[0]["id"]!!.jsonPrimitive.intOrNull!!
        val secondId = subscribes[1]["id"]!!.jsonPrimitive.intOrNull!!
        assertEquals(firstSubscriptionId, firstId)
        assertTrue(secondId > firstId)
        // Answer the retry: command delivery works again on the new id.
        transport.serverSends("""{"id":$secondId,"type":"result","success":true}""")
        transport.serverSends(
            commandEvent(secondId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        awaitUntil { controller.executed.isNotEmpty() }
        assertEquals("cmd-1", controller.executed[0].id)
    }

    @Test
    fun registerAckTimeoutRetriesWithFreshId() = runTest {
        val factory = FakeTransportFactory()
        val client = HaClient(
            HaConfig("http://ha.local:8123", "TOKEN"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
            clientInfo = ClientInfo("cid-1", "Test phone", "android", "0.3"),
            deviceController = FakeDeviceController(),
            clock = FakeClock(Instant.parse("2026-12-25T12:00:00Z")),
            reRegisterInterval = 1.hours,
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.12.3"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.12.3"}""")
        awaitUntil { transport.sentTexts().any { it.contains("hassava/register") } }
        // The register acknowledgement is lost: retry with a fresh id.
        advanceTimeBy(11_000)
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("hassava/register") } >= 2 }
        val registers = transport.sentTexts()
            .filter { it.contains("hassava/register") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val firstId = registers[0]["id"]!!.jsonPrimitive.intOrNull!!
        val secondId = registers[1]["id"]!!.jsonPrimitive.intOrNull!!
        assertTrue(secondId > firstId)
        // Answer the retry: registration completes and the client subscribes.
        transport.serverSends(
            """{"id":$secondId,"type":"result","success":true,"result":{"device_id":"dev-123"}}""",
        )
        awaitUntil { transport.sentTexts().any { it.contains("hassava/subscribe_commands") } }
    }

    @Test
    fun duplicateCommandIdIsIgnoredUntilItExpires() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, subscriptionId) = connectRegisteredClient(factory, controller)
        // More commands than the old fixed-size dedup window held: every id
        // stays remembered until its command expires (spec 02), so a replay
        // inside the expiry window is still dropped.
        repeat(70) { round ->
            transport.serverSends(
                commandEvent(subscriptionId, "cmd-$round", "volume.set", "{}", "2026-12-25T12:05:00Z"),
            )
        }
        awaitUntil { controller.executed.size == 70 }
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-0", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        advanceTimeBy(100)
        runCurrent()
        assertEquals(70, controller.executed.size)
        assertEquals(70, transport.sentTexts().count { it.contains("hassava/command_result") })
    }

    @Test
    fun registersAgainWhileConnected() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, _) = connectRegisteredClient(
            factory, controller, reRegisterInterval = 200.milliseconds,
        )
        assertEquals(1, transport.sentTexts().count { it.contains("hassava/register") })
        // The re-register interval elapses while the socket stays open: the
        // client registers again, so an integration reload that dropped the
        // sessions cannot starve it of command delivery (spec 02).
        advanceTimeBy(300)
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("hassava/register") } >= 2 }
        val registers = transport.sentTexts()
            .filter { it.contains("hassava/register") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val secondId = registers[1]["id"]!!.jsonPrimitive.intOrNull!!
        // Answer the re-register: the client subscribes again.
        transport.serverSends(
            """{"id":$secondId,"type":"result","success":true,"result":{"device_id":"dev-123"}}""",
        )
        awaitUntil { transport.sentTexts().count { it.contains("hassava/subscribe_commands") } >= 2 }
    }

    @Test
    fun duplicateCommandIdSurvivesReregistration() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, subscriptionId) = connectRegisteredClient(
            factory, controller, reRegisterInterval = 200.milliseconds,
        )
        transport.serverSends(
            commandEvent(subscriptionId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        awaitUntil { controller.executed.size == 1 }
        // The re-register interval elapses: answer the new register and
        // subscribe so command collection restarts on a new subscription.
        advanceTimeBy(300)
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("hassava/register") } >= 2 }
        val registers = transport.sentTexts()
            .filter { it.contains("hassava/register") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val secondRegisterId = registers[1]["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends(
            """{"id":$secondRegisterId,"type":"result","success":true,"result":{"device_id":"dev-123"}}""",
        )
        awaitUntil { transport.sentTexts().count { it.contains("hassava/subscribe_commands") } >= 2 }
        val subscribes = transport.sentTexts()
            .filter { it.contains("hassava/subscribe_commands") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val secondSubscriptionId = subscribes[1]["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends("""{"id":$secondSubscriptionId,"type":"result","success":true}""")
        // Replay the same command id on the new subscription, still inside
        // its expiry window: the dedup state survives re-registration, so
        // the replay is dropped (spec 02).
        transport.serverSends(
            commandEvent(secondSubscriptionId, "cmd-1", "volume.set", "{}", "2026-12-25T12:05:00Z"),
        )
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, controller.executed.size)
    }

    @Test
    fun failedReregisterRetriesAtNextInterval() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (_, transport, _) = connectRegisteredClient(
            factory, controller, reRegisterInterval = 200.milliseconds,
        )
        // The periodic re-register lands while the integration is unloaded.
        advanceTimeBy(300)
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("hassava/register") } >= 2 }
        val registers = transport.sentTexts()
            .filter { it.contains("hassava/register") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val secondRegisterId = registers[1]["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends(
            """{"id":$secondRegisterId,"type":"result","success":false,"error":{"code":"not_loaded","message":"hassava is not set up"}}""",
        )
        // The client must not give up: at the next interval it registers
        // again, and once the integration is back, command delivery resumes.
        advanceTimeBy(300)
        runCurrent()
        awaitUntil { transport.sentTexts().count { it.contains("hassava/register") } >= 3 }
        val allRegisters = transport.sentTexts()
            .filter { it.contains("hassava/register") }
            .map { Json.parseToJsonElement(it).jsonObject }
        val thirdRegisterId = allRegisters[2]["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends(
            """{"id":$thirdRegisterId,"type":"result","success":true,"result":{"device_id":"dev-123"}}""",
        )
        awaitUntil { transport.sentTexts().count { it.contains("hassava/subscribe_commands") } >= 2 }
    }

    @Test
    fun sessionMessagesAndRunsKeepIncreasingIds() = runTest {
        val factory = FakeTransportFactory()
        val controller = FakeDeviceController()
        val (client, transport, subscriptionId) = connectRegisteredClient(factory, controller)
        // Widen every race window: each send yields once, so a command
        // result and a run start interleave differently every round.
        transport.beforeSend = { frame ->
            if (frame is HaFrame.Text) delay(1)
        }
        repeat(20) { round ->
            transport.serverSends(
                commandEvent(subscriptionId, "cmd-$round", "volume.set", "{}", "2026-12-25T12:05:00Z"),
            )
            val job = launch { client.runTyped("Hi $round").collect {} }
            awaitUntil {
                transport.sentTexts().count { it.contains("assist_pipeline/run") } > round
            }
            val run = lastRunCommand(transport)
            finishRun(transport, run["id"]!!.jsonPrimitive.intOrNull!!, "conv-1", "Hello")
            job.join()
        }
        // Spec 01: ids strictly increase on the wire across one connection,
        // whatever senders interleave.
        val ids = transport.sentTexts().mapNotNull { text ->
            Json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.intOrNull
        }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids.sorted(), ids)
    }

    @Test
    fun backgroundPendingAndAnswerReachTheFlowWithTheAskingScreen() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, subscriptionId) = connectRegisteredClient(factory)
        val events = mutableListOf<BackgroundEvent>()
        val collectJob = launch { client.backgroundEvents.collect { events.add(it) } }
        runCurrent()

        val sheet = Any()
        val runJob = launch { client.runTyped("Do I have any new email?", owner = sheet).collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }

        transport.serverSends(backgroundPendingEvent(subscriptionId, "req-1"))
        awaitUntil { events.isNotEmpty() }
        val pending = events[0] as BackgroundEvent.Pending
        assertEquals("req-1", pending.requestId)
        assertEquals("do I have any new email?", pending.query)
        assertEquals("Hermes", pending.agentName)
        assertSame(sheet, pending.owner)

        // The answer carries the same owner while the asking run is active.
        transport.serverSends(backgroundAnswerEvent(subscriptionId, "req-1"))
        awaitUntil { events.size == 2 }
        assertSame(sheet, (events[1] as BackgroundEvent.Answer).owner)

        val runId = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(transport, runId, "conv-1", "I'm asking Hermes")
        runJob.join()
        collectJob.cancel()
    }

    @Test
    fun backgroundAnswerWithoutARunHasNoOwner() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, subscriptionId) = connectRegisteredClient(factory)
        val events = mutableListOf<BackgroundEvent>()
        val collectJob = launch { client.backgroundEvents.collect { events.add(it) } }
        runCurrent()

        transport.serverSends(
            backgroundAnswerEvent(
                subscriptionId,
                "req-1",
                status = "failed",
                text = "The background agent did not answer in time",
                ageSeconds = 90,
                ttsUrl = "/api/tts_proxy/a.mp3",
            ),
        )
        awaitUntil { events.isNotEmpty() }
        val answer = events[0] as BackgroundEvent.Answer
        // No run is current, so no screen owns it: the app decides where it
        // goes (spec 07: the main thread after the sheet was closed).
        assertNull(answer.owner)
        assertEquals(BackgroundOutcome.FAILED, answer.outcome)
        assertEquals("The background agent did not answer in time", answer.text)
        assertEquals(90, answer.ageSeconds)
        assertEquals("/api/tts_proxy/a.mp3", answer.ttsUrl)
        collectJob.cancel()
    }

    @Test
    fun backgroundEventsArriveWithoutADeviceController() = runTest {
        val factory = FakeTransportFactory()
        // The watch registers without a device controller (spec 02, 07).
        val (client, transport, subscriptionId) = connectRegisteredClient(factory, controller = null)
        val events = mutableListOf<BackgroundEvent>()
        val collectJob = launch { client.backgroundEvents.collect { events.add(it) } }
        runCurrent()

        transport.serverSends(backgroundPendingEvent(subscriptionId, "req-1"))
        transport.serverSends(backgroundAnswerEvent(subscriptionId, "req-1"))
        awaitUntil { events.size == 2 }
        assertTrue(events[0] is BackgroundEvent.Pending)
        assertEquals("Two new messages", (events[1] as BackgroundEvent.Answer).text)
        collectJob.cancel()
    }

    @Test
    fun backgroundEventOnARunIdNeverReachesTheRun() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        val runEvents = mutableListOf<PipelineEvent>()
        val runJob = launch { client.runTyped("Hi").toList(runEvents) }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }
        val runId = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!

        val events = mutableListOf<BackgroundEvent>()
        val collectJob = launch { client.backgroundEvents.collect { events.add(it) } }
        runCurrent()
        // Routed before the run's channel lookup: an answer on the run's own
        // id is still a background event, not a pipeline event.
        transport.serverSends(
            """{"id":$runId,"type":"event","event":{"type":"background_answer","request_id":"req-7",""" +
                """"query":"q","agent_name":"Hermes","status":"success","text":"forty-two","age_seconds":0}}""",
        )
        awaitUntil { events.size == 1 }
        assertEquals("req-7", events[0].requestId)
        assertTrue(runEvents.isEmpty())

        // The run keeps collecting its own pipeline events afterwards.
        transport.serverSends(
            """{"id":$runId,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1"},"timestamp":"t"}}""",
        )
        awaitUntil { runEvents.isNotEmpty() }
        finishRun(transport, runId, "conv-1", "Hello")
        runJob.join()
        collectJob.cancel()
    }

    @Test
    fun acknowledgeBackgroundSendsTheRequestId() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        client.acknowledgeBackground("req-9")
        awaitUntil { backgroundAcks(transport) == 1 }
        val ack = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/background_ack") },
        ).jsonObject
        assertEquals("hassava/background_ack", ack["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-9", ack["request_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun repeatedAnswerIsDroppedAndAcknowledgedAgain() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, subscriptionId) = connectRegisteredClient(factory)
        val events = mutableListOf<BackgroundEvent>()
        val collectJob = launch { client.backgroundEvents.collect { events.add(it) } }
        runCurrent()

        transport.serverSends(backgroundAnswerEvent(subscriptionId, "req-1"))
        awaitUntil { events.size == 1 }
        client.acknowledgeBackground("req-1")
        awaitUntil { backgroundAcks(transport) == 1 }

        // The integration re-sends it because the acknowledgement was lost:
        // the app is not shown it twice, and the client acknowledges it again
        // (spec 02).
        transport.serverSends(backgroundAnswerEvent(subscriptionId, "req-1"))
        awaitUntil { backgroundAcks(transport) == 2 }
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, events.size)
        collectJob.cancel()
    }

    @Test
    fun playBackgroundAnswerRegistersTheActiveAudio() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        val output = FakeAudioOutput()
        var result: BackgroundSpeech? = null
        val playJob = launch { result = client.playBackgroundAnswer("/api/tts_proxy/a.mp3", output) }
        awaitUntil { client.state.value.status == AssistStatus.SPEAKING }
        assertEquals(listOf("http://ha.local:8123/api/tts_proxy/a.mp3"), output.played)

        // A new run stops the speech like it stops a reply (spec 01, 07).
        val runJob = launch { client.runTyped("Hi").collect {} }
        awaitUntil { output.stopCount > 0 }
        playJob.join()
        assertEquals(BackgroundSpeech.Played, result)

        val runId = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(transport, runId, "conv-1", "Hello")
        runJob.join()
    }

    @Test
    fun playBackgroundAnswerIsRefusedWhileARunIsActive() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        val runJob = launch { client.runTyped("Hi").collect {} }
        awaitUntil { transport.sentTexts().any { it.contains("assist_pipeline/run") } }

        val output = FakeAudioOutput()
        assertEquals(BackgroundSpeech.Busy, client.playBackgroundAnswer("/a.mp3", output))
        assertTrue(output.played.isEmpty())

        val runId = lastRunCommand(transport)["id"]!!.jsonPrimitive.intOrNull!!
        finishRun(transport, runId, "conv-1", "Hello")
        runJob.join()
    }

    @Test
    fun playBackgroundAnswerRefusesAForeignUrl() = runTest {
        val factory = FakeTransportFactory()
        val (client, _, _) = connectRegisteredClient(factory)
        val output = FakeAudioOutput()
        // Absolute URL outside the HA origin: never played, like a reply's.
        assertEquals(
            BackgroundSpeech.Refused,
            client.playBackgroundAnswer("https://evil.example/a.mp3", output),
        )
        assertTrue(output.played.isEmpty())
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun playBackgroundAnswerReturnsToIdle() = runTest {
        val factory = FakeTransportFactory()
        val (client, _, _) = connectRegisteredClient(factory)
        val output = FakeAudioOutput()
        val playJob = launch { client.playBackgroundAnswer("/a.mp3", output) }
        awaitUntil { client.state.value.status == AssistStatus.SPEAKING }
        output.finishPlayback()
        playJob.join()
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun playBackgroundAnswerReportsAPlaybackFailure() = runTest {
        val factory = FakeTransportFactory()
        val (client, _, _) = connectRegisteredClient(factory)
        val result = client.playBackgroundAnswer("/a.mp3", FailingAudioOutput())
        assertEquals(BackgroundSpeech.Failed("no audio device"), result)
        assertEquals(AssistStatus.IDLE, client.state.value.status)
    }

    @Test
    fun cancelStopsOnlyItsOwnBackgroundSpeech() = runTest {
        val factory = FakeTransportFactory()
        val (client, _, _) = connectRegisteredClient(factory)
        val sheet = Any()
        val output = FakeAudioOutput()
        val playJob = launch { client.playBackgroundAnswer("/a.mp3", output, owner = sheet) }
        awaitUntil { client.state.value.status == AssistStatus.SPEAKING }

        // The other screen's Cancel leaves this screen's answer playing.
        client.cancelActiveRun(Any())
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, output.stopCount)
        assertEquals(AssistStatus.SPEAKING, client.state.value.status)

        // Its own Cancel stops it and returns the shared state to idle.
        client.cancelActiveRun(sheet)
        awaitUntil { output.stopCount > 0 }
        playJob.join()
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
    }

    @Test
    fun droppedConnectionStopsBackgroundSpeech() = runTest {
        val factory = FakeTransportFactory()
        val (client, transport, _) = connectRegisteredClient(factory)
        val output = FakeAudioOutput()
        val playJob = launch { client.playBackgroundAnswer("/a.mp3", output) }
        awaitUntil { client.state.value.status == AssistStatus.SPEAKING }

        transport.close()
        awaitUntil { output.stopCount > 0 }
        playJob.join()
        awaitUntil { client.state.value.status == AssistStatus.ERROR }
    }

    /**
     * Connects a client that registers with the integration, answers the
     * register and subscribe commands, and returns the client, the transport
     * and the subscription id commands arrive on.
     */
    private suspend fun TestScope.connectRegisteredClient(
        factory: FakeTransportFactory,
        controller: DeviceController? = FakeDeviceController(),
        clock: Clock = FakeClock(Instant.parse("2026-12-25T12:00:00Z")),
        reRegisterInterval: Duration = 1.hours,
        answerSubscribe: Boolean = true,
    ): Triple<HaClient, FakeTransport, Int> {
        val client = HaClient(
            HaConfig("http://ha.local:8123", "TOKEN"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
            clientInfo = ClientInfo("cid-1", "Test phone", "android", "0.3"),
            deviceController = controller,
            clock = clock,
            reRegisterInterval = reRegisterInterval,
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.12.3"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.12.3"}""")
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
        awaitUntil { transport.sentTexts().any { it.contains("hassava/register") } }
        val register = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/register") },
        ).jsonObject
        val registerId = register["id"]!!.jsonPrimitive.intOrNull!!
        transport.serverSends(
            """{"id":$registerId,"type":"result","success":true,"result":{"device_id":"dev-123"}}""",
        )
        awaitUntil { transport.sentTexts().any { it.contains("hassava/subscribe_commands") } }
        val subscribe = Json.parseToJsonElement(
            transport.sentTexts().last { it.contains("hassava/subscribe_commands") },
        ).jsonObject
        val subscriptionId = subscribe["id"]!!.jsonPrimitive.intOrNull!!
        if (answerSubscribe) {
            transport.serverSends("""{"id":$subscriptionId,"type":"result","success":true}""")
        }
        return Triple(client, transport, subscriptionId)
    }

    private fun commandEvent(
        subscriptionId: Int,
        commandId: String,
        name: String,
        arguments: String,
        expiresAt: String,
    ): String =
        """{"id":$subscriptionId,"type":"event","event":{"type":"command","command":{"id":"$commandId","command":"$name","arguments":$arguments,"expires_at":"$expiresAt"}}}"""

    private fun backgroundPendingEvent(
        subscriptionId: Int,
        requestId: String,
        query: String = "do I have any new email?",
    ): String =
        """{"id":$subscriptionId,"type":"event","event":{"type":"background_pending","request_id":"$requestId","query":"$query","agent_name":"Hermes"}}"""

    private fun backgroundAnswerEvent(
        subscriptionId: Int,
        requestId: String,
        text: String = "Two new messages",
        status: String = "success",
        ageSeconds: Int = 1,
        ttsUrl: String? = null,
    ): String {
        val ttsField = if (ttsUrl == null) "" else ",\"tts_url\":\"$ttsUrl\""
        return """{"id":$subscriptionId,"type":"event","event":{"type":"background_answer","request_id":"$requestId","query":"do I have any new email?","agent_name":"Hermes","status":"$status","text":"$text","age_seconds":$ageSeconds$ttsField}}"""
    }

    private fun backgroundAcks(transport: FakeTransport): Int =
        transport.sentTexts().count { it.contains("hassava/background_ack") }

    private suspend fun TestScope.connectClient(factory: FakeTransportFactory): Pair<HaClient, FakeTransport> {
        val client = HaClient(
            HaConfig("http://ha.local:8123", "TOKEN"),
            factory,
            backgroundScope,
            reconnectInitialDelay = 10.milliseconds,
            reconnectMaxDelay = 40.milliseconds,
        )
        client.start()
        awaitUntil { factory.transports.isNotEmpty() }
        val transport = factory.transports.last()
        transport.serverSends("""{"type":"auth_required","ha_version":"2026.1.0"}""")
        awaitUntil { transport.sentTexts().isNotEmpty() }
        transport.serverSends("""{"type":"auth_ok","ha_version":"2026.1.0"}""")
        awaitUntil { client.state.value.status == AssistStatus.IDLE }
        return client to transport
    }

    private suspend fun finishRun(transport: FakeTransport, id: Int, conversationId: String, reply: String) {
        transport.serverSends("""{"id":$id,"type":"result","success":true,"result":null}""")
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"$conversationId"},"timestamp":"t"}}""",
        )
        transport.serverSends(
            """{"id":$id,"type":"event","event":{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"$reply"}}},"conversation_id":"$conversationId","continue_conversation":false}},"timestamp":"t"}}""",
        )
        transport.serverSends("""{"id":$id,"type":"event","event":{"type":"run-end","data":null,"timestamp":"t"}}""")
    }

    private fun lastRunCommand(transport: FakeTransport): JsonObject =
        Json.parseToJsonElement(transport.sentTexts().last { it.contains("assist_pipeline/run") }).jsonObject
}

private suspend fun awaitUntil(condition: () -> Boolean) {
    withTimeout(5_000) {
        while (!condition()) delay(1)
    }
}
