package hassava.wear

import hassava.core.AssistStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests for the watch-side UI state (issue #46). */
class WearUiStateTest {

    @Test
    fun defaultStateHasNoConfig() {
        val state = WearUiState()
        assertFalse(state.hasConfig)
        assertEquals(AssistStatus.DISCONNECTED, state.status)
        assertNull(state.transcript)
        assertNull(state.replyText)
        assertNull(state.error)
        assertFalse(state.waitingForConnection)
        assertFalse(state.autoListenPending)
    }

    @Test
    fun configuredStateShowsConfig() {
        val state = WearUiState(hasConfig = true, status = AssistStatus.IDLE)
        assertTrue(state.hasConfig)
        assertEquals(AssistStatus.IDLE, state.status)
    }

    @Test
    fun listeningStateShowsTranscript() {
        val state = WearUiState(
            hasConfig = true,
            status = AssistStatus.LISTENING,
            transcript = "Turn off the lights",
        )
        assertEquals("Turn off the lights", state.transcript)
        assertEquals(AssistStatus.LISTENING, state.status)
    }

    @Test
    fun speakingStateShowsReply() {
        val state = WearUiState(
            hasConfig = true,
            status = AssistStatus.SPEAKING,
            transcript = "Turn off the lights",
            replyText = "The lights are now off.",
        )
        assertEquals("The lights are now off.", state.replyText)
        assertEquals(AssistStatus.SPEAKING, state.status)
    }

    @Test
    fun errorStateShowsError() {
        val state = WearUiState(
            hasConfig = true,
            status = AssistStatus.ERROR,
            error = "HA unreachable",
        )
        assertEquals("HA unreachable", state.error)
        assertEquals(AssistStatus.ERROR, state.status)
    }

    @Test
    fun waitingForConnectionFlag() {
        val state = WearUiState(
            hasConfig = true,
            status = AssistStatus.ERROR,
            waitingForConnection = true,
        )
        assertTrue(state.waitingForConnection)
    }

    @Test
    fun autoListenPendingFlag() {
        val state = WearUiState(
            hasConfig = true,
            status = AssistStatus.DISCONNECTED,
            autoListenPending = true,
        )
        assertTrue(state.autoListenPending)
    }
}
