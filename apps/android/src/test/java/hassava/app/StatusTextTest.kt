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
}
