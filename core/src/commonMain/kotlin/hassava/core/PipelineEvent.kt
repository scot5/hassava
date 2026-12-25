package hassava.core

/** Progress events of one Assist pipeline run. */
sealed interface PipelineEvent {
    data class RunStarted(val conversationId: String, val pipelineId: String, val language: String) : PipelineEvent
    data class IntentStarted(val engine: String, val language: String, val input: String) : PipelineEvent
    data class ReplyReceived(val text: String, val conversationId: String, val continueConversation: Boolean) : PipelineEvent
    data object RunFinished : PipelineEvent
    data class Failed(val code: String, val message: String) : PipelineEvent
    data object ConnectionLost : PipelineEvent
}
