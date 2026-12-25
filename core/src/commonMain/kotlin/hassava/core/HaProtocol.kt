package hassava.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Messages the HA WebSocket API sends, parsed defensively. */
internal sealed interface ServerMessage {
    data object AuthRequired : ServerMessage
    data object AuthOk : ServerMessage
    data class AuthInvalid(val message: String) : ServerMessage
    data object Ping : ServerMessage
    data class Result(
        val id: Int,
        val success: Boolean,
        val errorCode: String?,
        val errorMessage: String?,
    ) : ServerMessage
    data class Event(val id: Int, val event: JsonObject) : ServerMessage
    data class ConnectionLost(val error: HaError) : ServerMessage
    data object Unknown : ServerMessage
}

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
internal fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull

internal fun parseServerMessage(text: String): ServerMessage {
    val json = try {
        Json.parseToJsonElement(text).obj()
    } catch (_: Exception) {
        null
    } ?: return ServerMessage.Unknown
    return when (json["type"].str()) {
        "auth_required" -> ServerMessage.AuthRequired
        "auth_ok" -> ServerMessage.AuthOk
        "auth_invalid" -> ServerMessage.AuthInvalid(json["message"].str() ?: "Authentication failed")
        "ping" -> ServerMessage.Ping
        "result" -> {
            val id = json["id"].int() ?: return ServerMessage.Unknown
            val error = json["error"].obj()
            ServerMessage.Result(
                id = id,
                success = json["success"].bool() ?: false,
                errorCode = error?.get("code").str(),
                errorMessage = error?.get("message").str(),
            )
        }
        "event" -> {
            val id = json["id"].int() ?: return ServerMessage.Unknown
            val event = json["event"].obj() ?: return ServerMessage.Unknown
            ServerMessage.Event(id, event)
        }
        else -> ServerMessage.Unknown
    }
}

/**
 * Parses one pipeline event of an assist_pipeline/run subscription. Returns null
 * for event types the client does not use (intent-progress, tts-start,
 * wake_word-*).
 */
internal fun parsePipelineEvent(event: JsonObject, currentConversationId: String? = null): PipelineEvent? {
    val data = event["data"].obj()
    return when (event["type"].str()) {
        "run-start" -> PipelineEvent.RunStarted(
            conversationId = data?.get("conversation_id").str() ?: currentConversationId ?: "",
            pipelineId = data?.get("pipeline").str() ?: "",
            language = data?.get("language").str() ?: "",
            // Current HA puts the handler id in runner_data; older versions put
            // it directly in the event data or in stt-start.
            sttBinaryHandlerId = data.sttBinaryHandlerId(),
        )
        "stt-start" -> PipelineEvent.SttStarted(sttBinaryHandlerId = data.sttBinaryHandlerId())
        "stt-end" -> PipelineEvent.TranscriptReceived(
            text = data?.get("stt_output")?.obj()?.get("text").str() ?: "",
        )
        "tts-end" -> {
            val output = data?.get("tts_output")?.obj()
            PipelineEvent.TtsAudioReady(
                url = output?.get("url").str() ?: "",
                mimeType = output?.get("mime_type").str(),
            )
        }
        "intent-start" -> PipelineEvent.IntentStarted(
            engine = data?.get("engine").str() ?: "",
            language = data?.get("language").str() ?: "",
            input = data?.get("intent_input").str() ?: "",
        )
        "intent-end" -> {
            // Current HA nests the result under intent_output; older versions used "intent".
            val output = data?.get("intent_output").obj() ?: data?.get("intent").obj() ?: data
            PipelineEvent.ReplyReceived(
                text = findSpeechText(output) ?: "",
                conversationId = output?.get("conversation_id").str()
                    ?: data?.get("conversation_id").str()
                    ?: currentConversationId
                    ?: "",
                continueConversation = output?.get("continue_conversation").bool() ?: false,
            )
        }
        "run-end" -> PipelineEvent.RunFinished
        "error" -> PipelineEvent.Failed(
            code = data?.get("code").str() ?: "unknown",
            message = data?.get("message").str() ?: "Unknown pipeline error",
        )
        else -> null
    }
}

private fun findSpeechText(output: JsonObject?): String? {
    val speech = output?.get("response")?.obj()?.get("speech")?.obj() ?: return null
    return speech["plain"]?.obj()?.get("speech").str()
        ?: speech["ssml"]?.obj()?.get("speech").str()
}

/** The stt binary handler id, from runner_data (current HA) or the event data (older HA). */
internal fun JsonObject?.sttBinaryHandlerId(): Int? =
    this?.get("runner_data")?.obj()?.get("stt_binary_handler_id")?.int()
        ?: this?.get("stt_binary_handler_id")?.int()

internal fun authMessage(token: String): String = buildJsonObject {
    put("type", "auth")
    put("access_token", token)
}.toString()

internal fun pongMessage(): String = buildJsonObject {
    put("type", "pong")
}.toString()

internal fun runMessage(
    id: Int,
    text: String,
    conversationId: String?,
    pipelineId: String?,
    deviceId: String?,
): String = buildJsonObject {
    put("id", id)
    put("type", "assist_pipeline/run")
    put("start_stage", "intent")
    put("end_stage", "intent")
    putJsonObject("input") { put("text", text) }
    if (conversationId != null) put("conversation_id", conversationId)
    if (pipelineId != null) put("pipeline", pipelineId)
    if (deviceId != null) put("device_id", deviceId)
}.toString()

/**
 * Starts a voice run: audio streams from the microphone (start_stage "stt")
 * and the reply comes back as synthesized speech (end_stage "tts"), spec 01.
 */
internal fun voiceRunMessage(
    id: Int,
    sampleRate: Int,
    conversationId: String?,
    pipelineId: String?,
    deviceId: String?,
): String = buildJsonObject {
    put("id", id)
    put("type", "assist_pipeline/run")
    put("start_stage", "stt")
    put("end_stage", "tts")
    putJsonObject("input") { put("sample_rate", sampleRate) }
    if (conversationId != null) put("conversation_id", conversationId)
    if (pipelineId != null) put("pipeline", pipelineId)
    if (deviceId != null) put("device_id", deviceId)
}.toString()

/**
 * Cancels a subscription. HA requires a fresh command id, type
 * "unsubscribe_events" and the id of the run being cancelled as "subscription".
 */
internal fun unsubscribeMessage(commandId: Int, subscriptionId: Int): String = buildJsonObject {
    put("id", commandId)
    put("type", "unsubscribe_events")
    put("subscription", subscriptionId)
}.toString()
