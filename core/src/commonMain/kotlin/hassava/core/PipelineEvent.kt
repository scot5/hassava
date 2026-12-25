package hassava.core

/** Progress events of one Assist pipeline run. */
sealed interface PipelineEvent {
    data class RunStarted(
        val conversationId: String,
        val pipelineId: String,
        val language: String,
        /** From run-start runner_data; voice runs prefix audio with this byte. */
        val sttBinaryHandlerId: Int? = null,
    ) : PipelineEvent
    data class IntentStarted(val engine: String, val language: String, val input: String) : PipelineEvent

    /** stt-start: HA is ready to receive audio (voice runs only). */
    data class SttStarted(val sttBinaryHandlerId: Int? = null) : PipelineEvent

    /** stt-end: the recognized transcript of the spoken input (voice runs only). */
    data class TranscriptReceived(val text: String) : PipelineEvent

    /** tts-end: the spoken reply is ready at [url] (voice runs only). */
    data class TtsAudioReady(val url: String, val mimeType: String?) : PipelineEvent

    data class ReplyReceived(val text: String, val conversationId: String, val continueConversation: Boolean) : PipelineEvent
    data object RunFinished : PipelineEvent
    data class Failed(val code: String, val message: String) : PipelineEvent
    data object ConnectionLost : PipelineEvent
}
