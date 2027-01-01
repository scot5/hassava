package hassava.core

/**
 * Progress events of the background agent (spec 07): a slow question that the
 * integration asks on the client's behalf, while the voice run that asked ends
 * normally.
 *
 * [owner] is the screen token of the run that asked, taken when the frame was
 * read. Compare it by identity (`===`): it is the token the app passed to
 * [HaClient.runTyped] or [HaClient.runVoice]. It is null after a reconnect and
 * for a question another screen asked.
 */
sealed interface BackgroundEvent {
    /** The request this event belongs to. A repeated id is dropped by [HaClient] (spec 02). */
    val requestId: String

    /** The question the user asked. */
    val query: String

    /** The background agent's name, as the integration's options set it. */
    val agentName: String

    /** The screen token of the asking run, or null when it is unknown. */
    val owner: Any?

    /** The request started: show it as pending on the screen that asked. */
    data class Pending(
        override val requestId: String,
        override val query: String,
        override val agentName: String,
        override val owner: Any? = null,
    ) : BackgroundEvent

    /**
     * The answer arrived. [outcome] is the real result: a failed request
     * carries a short reason in [text] and is never reported as a success.
     */
    data class Answer(
        override val requestId: String,
        override val query: String,
        override val agentName: String,
        val outcome: BackgroundOutcome,
        val text: String,
        /**
         * Seconds since the agent finished. Show an old answer but do not
         * speak it, so opening the app does not read out old mail
         * (spec 07, owner decision 2026-12-27).
         */
        val ageSeconds: Int,
        /** HA's TTS stream for the answer, when the integration created one. */
        val ttsUrl: String?,
        override val owner: Any? = null,
    ) : BackgroundEvent
}

/** The real outcome of a background request (spec 07). */
enum class BackgroundOutcome {
    SUCCESS,
    FAILED,
}

/**
 * What [HaClient.playBackgroundAnswer] did with an answer's audio (spec 07).
 * Only [Played] means the user heard it.
 */
sealed interface BackgroundSpeech {
    /** Played to the end, or until a run, Cancel, a stop or a drop ended it. */
    data object Played : BackgroundSpeech

    /** A run or another reply holds the status: keep the answer and retry on IDLE. */
    data object Busy : BackgroundSpeech

    /** The URL points outside the HA origin, so it was never played. */
    data object Refused : BackgroundSpeech

    /** Playback failed; the answer stays shown. */
    data class Failed(val reason: String) : BackgroundSpeech
}
