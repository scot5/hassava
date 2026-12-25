package hassava.core

/** Errors the user must be able to tell apart (spec 01). */
sealed interface HaError {
    data object Unreachable : HaError {
        override fun toString(): String = "Home Assistant unreachable"
    }

    data class LoginExpired(val message: String) : HaError {
        override fun toString(): String = "Login expired: $message"
    }

    data class PipelineFailure(val code: String, val message: String) : HaError {
        override fun toString(): String = "Pipeline failure [$code]: $message"
    }

    /** Milestone 2 (voice loop). */
    data object MicPermissionMissing : HaError {
        override fun toString(): String = "Microphone permission missing"
    }

    /** Milestone 2 (voice loop). */
    data object NoSpeechDetected : HaError {
        override fun toString(): String = "No speech detected"
    }
}

class HaException(val error: HaError) : Exception(error.toString())
