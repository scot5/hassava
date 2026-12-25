package hassava.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HaProtocolTest {

    @Test
    fun parsesAuthMessages() {
        assertEquals(ServerMessage.AuthRequired, parseServerMessage("""{"type":"auth_required","ha_version":"2026.1.0"}"""))
        assertEquals(ServerMessage.AuthOk, parseServerMessage("""{"type":"auth_ok","ha_version":"2026.1.0"}"""))
        assertEquals(
            ServerMessage.AuthInvalid("Invalid access token"),
            parseServerMessage("""{"type":"auth_invalid","message":"Invalid access token"}"""),
        )
        assertEquals(ServerMessage.Ping, parseServerMessage("""{"type":"ping"}"""))
    }

    @Test
    fun parsesResultAndError() {
        assertEquals(
            ServerMessage.Result(7, true, null, null),
            parseServerMessage("""{"id":7,"type":"result","success":true,"result":null}"""),
        )
        assertEquals(
            ServerMessage.Result(8, false, "pipeline-not-found", "Pipeline not found: id=xyz"),
            parseServerMessage(
                """{"id":8,"type":"result","success":false,"error":{"code":"pipeline-not-found","message":"Pipeline not found: id=xyz"}}""",
            ),
        )
    }

    @Test
    fun parsesIntentEndReply() {
        val event = Json.parseToJsonElement(
            """{"type":"intent-end","data":{"processed_locally":false,"intent_output":{"response":{"speech":{"plain":{"speech":"The kitchen light is on"}},"language":"en","response_type":"action_done"},"conversation_id":"conv-1","continue_conversation":true}},"timestamp":"2026-01-01T00:00:00Z"}""",
        ).jsonObject
        assertEquals(
            PipelineEvent.ReplyReceived("The kitchen light is on", "conv-1", true),
            parsePipelineEvent(event),
        )
    }

    @Test
    fun fallsBackToRunStartConversationId() {
        val event = Json.parseToJsonElement(
            """{"type":"intent-end","data":{"intent_output":{"response":{"speech":{"plain":{"speech":"Done"}}}}},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(
            PipelineEvent.ReplyReceived("Done", "conv-9", false),
            parsePipelineEvent(event, currentConversationId = "conv-9"),
        )
    }

    @Test
    fun parsesErrorEvent() {
        val event = Json.parseToJsonElement(
            """{"type":"error","data":{"code":"timeout","message":"Timeout running pipeline"},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(PipelineEvent.Failed("timeout", "Timeout running pipeline"), parsePipelineEvent(event))
    }

    @Test
    fun ignoresEventTypesNotUsedYet() {
        val event = Json.parseToJsonElement("""{"type":"intent-progress","data":{},"timestamp":"t"}""").jsonObject
        assertNull(parsePipelineEvent(event))
    }

    @Test
    fun buildsRunMessage() {
        val json = Json.parseToJsonElement(runMessage(3, "Hello", "conv-1", null, null)).jsonObject
        assertEquals(3, json["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("assist_pipeline/run", json["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("intent", json["start_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals("intent", json["end_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Hello", json["input"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull)
        assertEquals("conv-1", json["conversation_id"]?.jsonPrimitive?.contentOrNull)
        assertNull(json["pipeline"])
        assertNull(json["device_id"])
    }

    @Test
    fun parsesVoiceEvents() {
        val runStart = Json.parseToJsonElement(
            """{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","runner_data":{"stt_binary_handler_id":7,"timeout":60}},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(
            PipelineEvent.RunStarted("conv-1", "pid-1", "en", sttBinaryHandlerId = 7),
            parsePipelineEvent(runStart),
        )
        // Older HA puts the handler id directly in the event data.
        val oldRunStart = Json.parseToJsonElement(
            """{"type":"run-start","data":{"pipeline":"pid-1","language":"en","conversation_id":"conv-1","stt_binary_handler_id":5},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(5, (parsePipelineEvent(oldRunStart) as PipelineEvent.RunStarted).sttBinaryHandlerId)

        val sttStart = Json.parseToJsonElement("""{"type":"stt-start","data":{"engine":"stt.x"},"timestamp":"t"}""").jsonObject
        assertEquals(PipelineEvent.SttStarted(null), parsePipelineEvent(sttStart))

        val sttEnd = Json.parseToJsonElement(
            """{"type":"stt-end","data":{"stt_output":{"text":"Turn on the light"}},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(PipelineEvent.TranscriptReceived("Turn on the light"), parsePipelineEvent(sttEnd))

        val ttsEnd = Json.parseToJsonElement(
            """{"type":"tts-end","data":{"tts_output":{"url":"/api/tts_proxy/abc.mp3","mime_type":"audio/mpeg"}},"timestamp":"t"}""",
        ).jsonObject
        assertEquals(
            PipelineEvent.TtsAudioReady("/api/tts_proxy/abc.mp3", "audio/mpeg"),
            parsePipelineEvent(ttsEnd),
        )
    }

    @Test
    fun buildsVoiceRunMessage() {
        val json = Json.parseToJsonElement(voiceRunMessage(4, 16000, "conv-1", null, "device-1")).jsonObject
        assertEquals(4, json["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("assist_pipeline/run", json["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("stt", json["start_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals("tts", json["end_stage"]?.jsonPrimitive?.contentOrNull)
        assertEquals(16000, json["input"]?.jsonObject?.get("sample_rate")?.jsonPrimitive?.intOrNull)
        assertEquals("conv-1", json["conversation_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("device-1", json["device_id"]?.jsonPrimitive?.contentOrNull)
        assertNull(json["pipeline"])
    }

    @Test
    fun unknownInputIsUnknown() {
        assertEquals(ServerMessage.Unknown, parseServerMessage("not json"))
        assertEquals(ServerMessage.Unknown, parseServerMessage("""{"type":"something-else"}"""))
    }
}
