package hassava.app

import hassava.core.AssistStatus
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** Tests for the run-status labels shared by the main screen and the sheet. */
class StatusTextTest {

    @Test
    fun activeStatesHaveTheirOwnLabels() {
        assertEquals("Listening…", statusText(AssistStatus.LISTENING, "Hold to talk"))
        assertEquals("Processing…", statusText(AssistStatus.PROCESSING, "Hold to talk"))
        assertEquals("Speaking…", statusText(AssistStatus.SPEAKING, "Hold to talk"))
    }

    @Test
    fun otherStatesUseTheIdleLabel() {
        assertEquals("Hold to talk", statusText(AssistStatus.IDLE, "Hold to talk"))
        assertEquals("Hold to talk", statusText(AssistStatus.DISCONNECTED, "Hold to talk"))
        assertEquals("Hold to talk", statusText(AssistStatus.ERROR, "Hold to talk"))
        // The status line passes the status name as the idle label.
        assertEquals("IDLE", statusText(AssistStatus.IDLE, AssistStatus.IDLE.name))
    }

    @Test
    fun tapModeListeningShowsTapToCancel() {
        // Issue #38: while a tap-mode run listens, the button label tells
        // the user a second tap cancels the run.
        assertEquals(
            "Listening… (tap to cancel)",
            statusText(AssistStatus.LISTENING, "Hold to talk", tapModeActive = true),
        )
    }

    @Test
    fun tapModeDoesNotAffectOtherStatuses() {
        assertEquals(
            "Processing…",
            statusText(AssistStatus.PROCESSING, "Hold to talk", tapModeActive = true),
        )
        assertEquals(
            "Speaking…",
            statusText(AssistStatus.SPEAKING, "Hold to talk", tapModeActive = true),
        )
        assertEquals(
            "Hold to talk",
            statusText(AssistStatus.IDLE, "Hold to talk", tapModeActive = true),
        )
    }

    @Test
    fun listeningWithoutTapModeKeepsPlainLabel() {
        assertEquals(
            "Listening…",
            statusText(AssistStatus.LISTENING, "Hold to talk", tapModeActive = false),
        )
    }

    @Test
    fun tapModeWaitingForConnectionShowsTapToCancel() {
        // Issue #67: a tap-mode run queued while the connection is down never
        // reaches LISTENING (it has not registered), but a second tap still
        // cancels it, so the button must say so.
        assertEquals(
            "Waiting… (tap to cancel)",
            statusText(
                AssistStatus.ERROR,
                "Hold to talk",
                tapModeActive = true,
                waitingForConnection = true,
            ),
        )
    }

    @Test
    fun waitingWithoutTapModeKeepsIdleLabel() {
        // A typed run waiting for the connection does not change the button.
        assertEquals(
            "Hold to talk",
            statusText(
                AssistStatus.ERROR,
                "Hold to talk",
                tapModeActive = false,
                waitingForConnection = true,
            ),
        )
    }
}
