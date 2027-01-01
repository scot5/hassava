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
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.Instant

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
        /** The "result" payload of a success message, when it is an object. */
        val result: JsonObject? = null,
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
                result = json["result"].obj(),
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

/** Registration with the companion integration, once per connection (spec 02). */
internal fun registerMessage(id: Int, info: ClientInfo, capabilities: Set<Capability>): String = buildJsonObject {
    put("id", id)
    put("type", "hassava/register")
    put("client_id", info.clientId)
    put("name", info.name)
    put("platform", info.platform)
    put("app_version", info.appVersion)
    putJsonArray("capabilities") {
        for (capability in capabilities) {
            add(JsonPrimitive(capability.name.lowercase()))
        }
    }
}.toString()

/** Subscribes to the commands the integration pushes for this client (spec 02). */
internal fun subscribeCommandsMessage(id: Int): String = buildJsonObject {
    put("id", id)
    put("type", "hassava/subscribe_commands")
}.toString()

/** Acknowledges a delivered background answer, so the integration deletes it (spec 02, 07). */
internal fun backgroundAckMessage(id: Int, requestId: String): String = buildJsonObject {
    put("id", id)
    put("type", "hassava/background_ack")
    put("request_id", requestId)
}.toString()

/** The result of an executed command, sent back to the integration (spec 02). */
internal fun commandResultMessage(id: Int, commandId: String, result: CommandResult): String = buildJsonObject {
    put("id", id)
    put("type", "hassava/command_result")
    put("command_id", commandId)
    when (result) {
        CommandResult.Success -> put("result", "success")
        CommandResult.NeedsUserAction -> put("result", "needs_user_action")
        CommandResult.Unsupported -> put("result", "unsupported")
        is CommandResult.Failed -> {
            put("result", "failed")
            put("error", result.reason)
        }
    }
}.toString()

/**
 * Parses one command event of a hassava/subscribe_commands subscription
 * (spec 02). Returns null for everything the client must drop: another event
 * type, a malformed command, a missing or unparseable expiry, or an already
 * expired command. A command without a trustworthy expiry never executes.
 */
internal fun parseCommandEvent(event: JsonObject, now: Instant): DeviceCommand? {
    if (event["type"].str() != "command") return null
    val command = event["command"].obj() ?: return null
    val id = command["id"].str() ?: return null
    val name = command["command"].str() ?: return null
    if (id.isEmpty() || name.isEmpty()) return null
    val expiresAt = command["expires_at"].str()?.let { parseInstantOrNull(it) } ?: return null
    if (expiresAt <= now) return null
    return DeviceCommand(
        id = id,
        name = name,
        arguments = command["arguments"].obj() ?: JsonObject(emptyMap()),
        expiresAt = expiresAt,
    )
}

private fun parseInstantOrNull(text: String): Instant? = try {
    Instant.parse(text)
} catch (_: Exception) {
    null
}

/** The event types of the background agent on the command subscription (spec 02). */
internal const val BACKGROUND_EVENT_PENDING = "background_pending"
internal const val BACKGROUND_EVENT_ANSWER = "background_answer"

/** The answer status the integration sends for a request that did not succeed. */
private const val BACKGROUND_STATUS_FAILED = "failed"

/**
 * Parses one background agent event of a hassava/subscribe_commands
 * subscription (spec 02, 07). Returns null for another event type, a missing
 * or empty request id, or an answer without text — there is nothing to show.
 * [owner] is the screen token taken when the frame was read, not here: the
 * asking run may already be over by the time a client handles the event.
 *
 * A missing or unknown status reads as a success and an absent age as fresh:
 * showing the answer matters more than the speech decision, and the text of a
 * failed request is a short reason either way.
 */
internal fun parseBackgroundEvent(event: JsonObject, owner: Any?): BackgroundEvent? {
    val requestId = event["request_id"].str()
    if (requestId.isNullOrEmpty()) return null
    val query = event["query"].str() ?: ""
    val agentName = event["agent_name"].str() ?: ""
    return when (event["type"].str()) {
        BACKGROUND_EVENT_PENDING -> BackgroundEvent.Pending(
            requestId = requestId,
            query = query,
            agentName = agentName,
            owner = owner,
        )
        BACKGROUND_EVENT_ANSWER -> {
            val text = event["text"].str() ?: return null
            BackgroundEvent.Answer(
                requestId = requestId,
                query = query,
                agentName = agentName,
                outcome = if (event["status"].str() == BACKGROUND_STATUS_FAILED) {
                    BackgroundOutcome.FAILED
                } else {
                    BackgroundOutcome.SUCCESS
                },
                text = text,
                ageSeconds = event["age_seconds"].int() ?: 0,
                ttsUrl = event["tts_url"].str()?.takeIf { it.isNotEmpty() },
                owner = owner,
            )
        }
        else -> null
    }
}
