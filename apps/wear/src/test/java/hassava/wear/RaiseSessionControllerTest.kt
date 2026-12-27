package hassava.wear

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun chunk() = ByteArray(3200)

/**
 * Tests of the raise-to-talk session state machine (issue #49): the raise
 * flow, the gates, speech onset, the no-speech abort, the wrist drop, the
 * silence endpoint, the battery cutoff and the UI cancel.
 */
class RaiseSessionControllerTest {

    private fun controller(
        actions: FakeRaiseActions,
        gate: RaiseGateState = RaiseGateState(enabled = true, batteryPercent = 80),
        probabilities: List<Float> = emptyList(),
    ) = RaiseSessionController(
        gateState = { gate },
        actions = actions,
        vadFactory = { RaiseVad(FakeVadDetector(probabilities)) },
    )

    @Test
    fun raiseStartsASession() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.onRaise()
        assertEquals(RaiseSessionController.State.CAPTURING, c.state)
        assertEquals(listOf("lightScreen", "acquire", "openMic"), actions.calls)
    }

    @Test
    fun raiseRefusedWhenTheGatesAreClosed() {
        val gates = listOf(
            RaiseGateState(enabled = false),
            RaiseGateState(enabled = true, charging = true),
            RaiseGateState(enabled = true, inCall = true),
            RaiseGateState(enabled = true, onWrist = false),
            RaiseGateState(enabled = true, runActive = true),
            RaiseGateState(enabled = true, micPermissionGranted = false),
            RaiseGateState(enabled = true, batteryPercent = 10),
        )
        for (gate in gates) {
            val actions = FakeRaiseActions()
            val c = controller(actions, gate)
            c.onRaise()
            assertEquals(RaiseSessionController.State.IDLE, c.state, "gate: $gate")
            assertEquals(emptyList(), actions.calls, "gate: $gate")
        }
    }

    @Test
    fun raiseWhileASessionIsActiveIsIgnored() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.onRaise()
        c.onRaise()
        assertEquals(1, actions.calls.count { it == "openMic" })
    }

    @Test
    fun speechStartsTheRunWithAVibration() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "vibrate", "startRun"),
            actions.calls,
        )
    }

    @Test
    fun noSpeechAbortsTheSessionWithoutARun() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = List(25) { 0.1f })
        c.onRaise()
        repeat(20) { actions.chunkListener?.invoke(chunk()) }
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )
    }

    @Test
    fun wristDropWhileCapturingAbortsWithoutARun() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.onRaise()
        c.onWristDrop()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )
    }

    @Test
    fun wristDropDuringARunClosesTheMicAndLetsTheRunFinish() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        c.onWristDrop()
        // End of speech: the microphone closes, but the session stays alive
        // until the run ends, so the captured audio is still sent.
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)
        assertEquals("closeMic", actions.calls.last())
        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(listOf("release", "releaseScreen"), actions.calls.takeLast(2))
    }

    @Test
    fun silenceEndpointClosesTheMic() {
        val actions = FakeRaiseActions()
        // Speech, then 20 silent chunks (the default 2 s endpoint).
        val c = controller(actions, probabilities = listOf(0.9f) + List(25) { 0.1f })
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        repeat(20) { actions.chunkListener?.invoke(chunk()) }
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)
        assertEquals("closeMic", actions.calls.last())
        assertEquals(1, actions.calls.count { it == "startRun" })
    }

    @Test
    fun runFinishedEndsTheSession() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(listOf("release", "releaseScreen"), actions.calls.takeLast(2))
    }

    @Test
    fun batteryBelowCutoffSwitchesTheFeatureOff() {
        val actions = FakeRaiseActions()
        val c = controller(
            actions,
            gate = RaiseGateState(enabled = true, batteryPercent = 10),
        )
        c.onBatteryChanged()
        assertEquals(listOf("switchItselfOff"), actions.calls)
    }

    @Test
    fun batteryOnChargerDoesNotSwitchTheFeatureOff() {
        val actions = FakeRaiseActions()
        val c = controller(
            actions,
            gate = RaiseGateState(enabled = true, charging = true, batteryPercent = 10),
        )
        c.onBatteryChanged()
        assertEquals(emptyList(), actions.calls)
    }

    @Test
    fun cancelSessionClosesTheMicAndCancelsTheRun() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        c.cancelSession()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("closeMic", "cancelRun", "release", "releaseScreen"),
            actions.calls.takeLast(4),
        )
    }

    @Test
    fun cancelSessionWhenIdleDoesNothing() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.cancelSession()
        assertEquals(emptyList(), actions.calls)
    }

    @Test
    fun microphoneFailureEndsTheSessionBeforeItStarted() {
        val actions = FakeRaiseActions().apply { micFailure = true }
        val c = controller(actions)
        c.onRaise()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "release", "releaseScreen"),
            actions.calls,
        )
        assertNull(actions.chunkListener)
    }

    @Test
    fun chunksAfterTheSessionEndedAreIgnored() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        c.onWristDrop()
        assertTrue(actions.calls.contains("closeMic"))
        val callsAfterAbort = actions.calls.size
        actions.chunkListener?.invoke(chunk())
        assertEquals(callsAfterAbort, actions.calls.size)
        assertEquals(RaiseSessionController.State.IDLE, c.state)
    }

    @Test
    fun micErrorWhileCapturingAbortsTheSession() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.onRaise()
        c.onMicError()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )
    }

    @Test
    fun micErrorDuringARunLetsTheRunFinish() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        // The closed audio channel ends the speech; the run completes on its
        // own and ends the session through onRunFinished.
        c.onMicError()
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)
        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
    }

    @Test
    fun runFinishedWithTheMicStillOpenClosesIt() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        // The run ends while the user is still talking (session timeout):
        // the session cleanup must close the microphone it opened.
        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "vibrate", "startRun", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )
    }

    @Test
    fun chunkCallbackOfAnEndedSessionIsIgnored() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        val staleChunk = actions.chunkListener
        c.onWristDrop() // aborts the first session
        c.onRaise() // a replacement session starts
        assertEquals(RaiseSessionController.State.CAPTURING, c.state)
        val callsBefore = actions.calls.size

        // A chunk of the aborted session, delivered late, must not feed the
        // replacement session's VAD (it would start a run on old audio).
        staleChunk?.invoke(chunk())
        assertEquals(callsBefore, actions.calls.size)
        assertEquals(RaiseSessionController.State.CAPTURING, c.state)
    }

    @Test
    fun runFinishedOfAnEndedSessionIsIgnored() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        val staleFinished = actions.runFinished
        c.cancelSession() // ends the first session
        c.onRaise() // a replacement session starts
        actions.chunkListener?.invoke(chunk())
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)
        val callsBefore = actions.calls.size

        // The cancelled run's completion arrives late: it must not end the
        // replacement session or release the connection a second time.
        staleFinished?.invoke()
        assertEquals(callsBefore, actions.calls.size)
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)

        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
    }

    @Test
    fun stopCaptureEndsTheCaptureOfAnActiveRun() {
        val actions = FakeRaiseActions()
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onStopCapture() // idle: no-op
        assertEquals(emptyList(), actions.calls)

        c.onRaise()
        c.onStopCapture() // capturing, no run yet: no-op
        assertEquals(RaiseSessionController.State.CAPTURING, c.state)
        assertEquals(false, actions.calls.contains("closeMic"))

        actions.chunkListener?.invoke(chunk())
        c.onStopCapture() // the app's stop tap during the run
        assertEquals("closeMic", actions.calls.last())
        assertEquals(RaiseSessionController.State.RUN_ACTIVE, c.state)

        actions.runFinished?.invoke()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(1, actions.calls.count { it == "closeMic" })
    }

    @Test
    fun gateViolatedMidSessionStopsListening() {
        val actions = FakeRaiseActions()
        val c = controller(actions)
        c.onGateViolated() // idle: no-op
        assertEquals(emptyList(), actions.calls)

        // Capturing (off-wrist, charging or in-call mid-session): abort,
        // nothing was sent.
        c.onRaise()
        c.onGateViolated()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )

        // During a run: close the microphone, cancel the run, end the
        // session so nothing more is sent.
        val actions2 = FakeRaiseActions()
        val c2 = controller(actions2, probabilities = listOf(0.9f))
        c2.onRaise()
        actions2.chunkListener?.invoke(chunk())
        c2.onGateViolated()
        assertEquals(RaiseSessionController.State.IDLE, c2.state)
        assertEquals(
            listOf("closeMic", "cancelRun", "release", "releaseScreen"),
            actions2.calls.takeLast(4),
        )
    }

    @Test
    fun speechYieldsToAManualRunThatStartedMeanwhile() {
        val actions = FakeRaiseActions()
        var gate = RaiseGateState(enabled = true, batteryPercent = 80)
        val c = RaiseSessionController(
            gateState = { gate },
            actions = actions,
            vadFactory = { RaiseVad(FakeVadDetector(listOf(0.9f))) },
        )
        c.onRaise()
        // A manual tap-to-talk run started while this session was
        // capturing (owner decision 2026-12-27: the raise yields).
        gate = gate.copy(runActive = true)
        actions.chunkListener?.invoke(chunk())
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(false, actions.calls.contains("startRun"))
        assertEquals(false, actions.calls.contains("vibrate"))
        assertEquals(
            listOf("lightScreen", "acquire", "openMic", "closeMic", "release", "releaseScreen"),
            actions.calls,
        )
    }

    @Test
    fun cancelReleasesTheConnectionOnceWhenTheCallbackFiresInline() {
        // The service scope uses Dispatchers.Main.immediate: cancelling
        // the run can execute its completion callback synchronously,
        // inside cancelRun (CodeRabbit review, PR #56). The generation
        // must already be invalidated by then.
        val actions = FakeRaiseActions().apply { runFinishedOnCancel = true }
        val c = controller(actions, probabilities = listOf(0.9f))
        c.onRaise()
        actions.chunkListener?.invoke(chunk())
        c.cancelSession()
        assertEquals(RaiseSessionController.State.IDLE, c.state)
        assertEquals(1, actions.calls.count { it == "release" })
        assertEquals(1, actions.calls.count { it == "releaseScreen" })
        assertEquals(1, actions.calls.count { it == "closeMic" })
    }
}
