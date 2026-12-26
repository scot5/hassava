package hassava.app

import hassava.core.AssistStatus

/**
 * The transient run-status label (spec 06): Listening, Processing, Speaking.
 * [idleLabel] is shown in every other state — the status line passes the
 * status name, the hold-to-talk button passes "Hold to talk".
 *
 * When [tapModeActive] is true and the status is LISTENING, the label
 * becomes "Listening… (tap to cancel)" so the user knows a second tap
 * cancels the run (issue #38).
 *
 * Pure Kotlin, unit-testable on the JVM.
 */
internal fun statusText(
    status: AssistStatus,
    idleLabel: String,
    tapModeActive: Boolean = false,
): String = when {
    status == AssistStatus.LISTENING && tapModeActive -> "Listening… (tap to cancel)"
    status == AssistStatus.LISTENING -> "Listening…"
    status == AssistStatus.PROCESSING -> "Processing…"
    status == AssistStatus.SPEAKING -> "Speaking…"
    else -> idleLabel
}
