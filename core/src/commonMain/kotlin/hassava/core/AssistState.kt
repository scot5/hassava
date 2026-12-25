package hassava.core

/** States of the state machine in spec 01. */
enum class AssistStatus {
    DISCONNECTED,
    IDLE,
    LISTENING,
    PROCESSING,
    SPEAKING,
    ERROR,
}

/**
 * Exposed as a StateFlow from [HaClient.state]. LISTENING and SPEAKING are
 * reached from milestone 2 (voice loop); cards join this state in milestone 5.
 */
data class AssistState(
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val transcript: String? = null,
    val replyText: String? = null,
    val error: HaError? = null,
)
