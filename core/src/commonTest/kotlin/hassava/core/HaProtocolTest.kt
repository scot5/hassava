package hassava.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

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

    @Test
    fun parsesResultPayload() {
        val message = parseServerMessage(
            """{"id":9,"type":"result","success":true,"result":{"device_id":"dev-1"}}""",
        ) as ServerMessage.Result
        assertEquals("dev-1", message.result?.get("device_id")?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun buildsRegisterMessage() {
        val json = Json.parseToJsonElement(
            registerMessage(5, ClientInfo("cid-1", "Test phone", "android", "0.3"), setOf(Capability.VOLUME)),
        ).jsonObject
        assertEquals(5, json["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("hassava/register", json["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("cid-1", json["client_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Test phone", json["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("android", json["platform"]?.jsonPrimitive?.contentOrNull)
        assertEquals("0.3", json["app_version"]?.jsonPrimitive?.contentOrNull)
        assertEquals("volume", json["capabilities"]?.jsonArray?.get(0)?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun buildsSubscribeAndCommandResultMessages() {
        val subscribe = Json.parseToJsonElement(subscribeCommandsMessage(6)).jsonObject
        assertEquals(6, subscribe["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("hassava/subscribe_commands", subscribe["type"]?.jsonPrimitive?.contentOrNull)

        fun resultMessage(result: CommandResult) =
            Json.parseToJsonElement(commandResultMessage(7, "cmd-1", result)).jsonObject

        val success = resultMessage(CommandResult.Success)
        assertEquals("hassava/command_result", success["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("cmd-1", success["command_id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("success", success["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals("needs_user_action", resultMessage(CommandResult.NeedsUserAction)["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals("unsupported", resultMessage(CommandResult.Unsupported)["result"]?.jsonPrimitive?.contentOrNull)
        val failed = resultMessage(CommandResult.Failed("stream busy"))
        assertEquals("failed", failed["result"]?.jsonPrimitive?.contentOrNull)
        assertEquals("stream busy", failed["error"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun parsesCommandEvent() {
        val now = Instant.parse("2026-12-25T12:00:00Z")
        val event = Json.parseToJsonElement(
            """{"type":"command","command":{"id":"cmd-1","command":"volume.set","arguments":{"volume":0.3},"expires_at":"2026-12-25T12:05:00Z"}}""",
        ).jsonObject
        val command = parseCommandEvent(event, now)
        assertEquals("cmd-1", command?.id)
        assertEquals("volume.set", command?.name)
        assertEquals(0.3, command?.arguments?.get("volume")?.jsonPrimitive?.doubleOrNull)
        assertEquals(Instant.parse("2026-12-25T12:05:00Z"), command?.expiresAt)
        // The integration sends Python isoformat() output, which carries
        // microseconds; the parser must accept that or every command drops.
        val fractional = Json.parseToJsonElement(
            """{"type":"command","command":{"id":"cmd-2","command":"volume.set","arguments":{},"expires_at":"2026-12-25T12:05:00.123456Z"}}""",
        ).jsonObject
        assertEquals("cmd-2", parseCommandEvent(fractional, now)?.id)
    }

    @Test
    fun dropsExpiredMalformedAndForeignCommandEvents() {
        val now = Instant.parse("2026-12-25T12:00:00Z")
        fun event(text: String) = Json.parseToJsonElement(text).jsonObject
        // Expired: a command never fires late (spec 02).
        assertNull(parseCommandEvent(event("""{"type":"command","command":{"id":"c1","command":"volume.set","arguments":{},"expires_at":"2026-12-25T11:59:00Z"}}"""), now))
        // Missing expiry.
        assertNull(parseCommandEvent(event("""{"type":"command","command":{"id":"c2","command":"volume.set","arguments":{}}}"""), now))
        // Unparseable expiry.
        assertNull(parseCommandEvent(event("""{"type":"command","command":{"id":"c3","command":"volume.set","arguments":{},"expires_at":"soon"}}"""), now))
        // Missing id.
        assertNull(parseCommandEvent(event("""{"type":"command","command":{"command":"volume.set","arguments":{},"expires_at":"2026-12-25T12:05:00Z"}}"""), now))
        // Another event type.
        assertNull(parseCommandEvent(event("""{"type":"something-else"}"""), now))
        // Command payload is not an object.
        assertNull(parseCommandEvent(event("""{"type":"command","command":"volume.set"}"""), now))
    }

    @Test
    fun buildsBackgroundAckMessage() {
        val ack = Json.parseToJsonElement(backgroundAckMessage(9, "req-1")).jsonObject
        assertEquals(9, ack["id"]?.jsonPrimitive?.intOrNull)
        assertEquals("hassava/background_ack", ack["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("req-1", ack["request_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun parsesBackgroundPendingAndAnswer() {
        fun event(text: String) = Json.parseToJsonElement(text).jsonObject
        val owner = Any()
        assertEquals(
            BackgroundEvent.Pending("req-1", "do I have any new email?", "Hermes", owner),
            parseBackgroundEvent(
                event(
                    """{"type":"background_pending","request_id":"req-1",""" +
                        """"query":"do I have any new email?","agent_name":"Hermes"}""",
                ),
                owner,
            ),
        )
        assertEquals(
            BackgroundEvent.Answer(
                requestId = "req-1",
                query = "do I have any new email?",
                agentName = "Hermes",
                outcome = BackgroundOutcome.SUCCESS,
                text = "Two new messages, one from the dentist",
                ageSeconds = 12,
                ttsUrl = "/api/tts_proxy/answer.mp3",
                owner = owner,
            ),
            parseBackgroundEvent(
                event(
                    """{"type":"background_answer","request_id":"req-1","query":"do I have any new email?",""" +
                        """"agent_name":"Hermes","status":"success","text":"Two new messages, one from the dentist",""" +
                        """"tts_url":"/api/tts_proxy/answer.mp3","age_seconds":12}""",
                ),
                owner,
            ),
        )
    }

    @Test
    fun parsesFailedAndBareBackgroundAnswers() {
        fun event(text: String) = Json.parseToJsonElement(text).jsonObject
        // A failure carries a short reason; no tts_url and no age read as
        // fresh, and the missing query and name are empty rather than null.
        val failed = parseBackgroundEvent(
            event(
                """{"type":"background_answer","request_id":"req-2","status":"failed",""" +
                    """"text":"The background agent did not answer in time"}""",
            ),
            null,
        )
        assertEquals(
            BackgroundEvent.Answer(
                requestId = "req-2",
                query = "",
                agentName = "",
                outcome = BackgroundOutcome.FAILED,
                text = "The background agent did not answer in time",
                ageSeconds = 0,
                ttsUrl = null,
                owner = null,
            ),
            failed,
        )
    }

    @Test
    fun dropsMalformedAndForeignBackgroundEvents() {
        fun event(text: String) = Json.parseToJsonElement(text).jsonObject
        // Another event type on the same subscription.
        assertNull(parseBackgroundEvent(event("""{"type":"command","request_id":"r1"}"""), null))
        // No request id, so no answer can be acknowledged.
        assertNull(parseBackgroundEvent(event("""{"type":"background_pending","query":"hi"}"""), null))
        assertNull(
            parseBackgroundEvent(event("""{"type":"background_answer","request_id":"","text":"hi"}"""), null),
        )
        // An answer without text has nothing to show.
        assertNull(parseBackgroundEvent(event("""{"type":"background_answer","request_id":"r2"}"""), null))
    }
}
