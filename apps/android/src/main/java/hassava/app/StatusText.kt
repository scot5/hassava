package hassava.app

import hassava.core.AssistStatus

/**
 * The transient run-status label (spec 06): Listening, Processing, Speaking.
 * [idleLabel] is shown in every other state — the status line passes the
 * status name, the hold-to-talk button passes "Hold to talk".
 *
 * Pure Kotlin, unit-testable on the JVM.
 */
internal fun statusText(status: AssistStatus, idleLabel: String): String = when (status) {
    AssistStatus.LISTENING -> "Listening…"
    AssistStatus.PROCESSING -> "Processing…"
    AssistStatus.SPEAKING -> "Speaking…"
    else -> idleLabel
}
