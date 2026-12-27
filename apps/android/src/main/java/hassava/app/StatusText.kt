package hassava.app

import hassava.core.AssistStatus

/**
 * The transient run-status label (spec 06): Listening, Processing, Speaking.
 * [idleLabel] is shown in every other state — the status line passes the
 * status name, the hold-to-talk button passes "Hold to talk".
 *
 * When [tapModeActive] is true and the status is LISTENING, the label
 * becomes "Listening… (tap to cancel)" so the user knows a second tap
 * cancels the run (issue #38). [tapModeActive] lasts exactly as long as the
 * run's audio flow is open (issue #67); when a tap-mode run instead waits
 * for the connection to recover with its flow still open, the status never
 * reaches LISTENING (the run has not registered yet), so the label becomes
 * "Waiting… (tap to cancel)" — the second tap cancels the waiting run all
 * the same.
 *
 * Pure Kotlin, unit-testable on the JVM.
 */
internal fun statusText(
    status: AssistStatus,
    idleLabel: String,
    tapModeActive: Boolean = false,
    waitingForConnection: Boolean = false,
): String = when {
    tapModeActive && waitingForConnection -> "Waiting… (tap to cancel)"
    status == AssistStatus.LISTENING && tapModeActive -> "Listening… (tap to cancel)"
    status == AssistStatus.LISTENING -> "Listening…"
    status == AssistStatus.PROCESSING -> "Processing…"
    status == AssistStatus.SPEAKING -> "Speaking…"
    else -> idleLabel
}
