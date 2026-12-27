@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package hassava.wear

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fake [RaiseToTalkControl]: records setEnabled calls, settable state. */
private class FakeRaiseToTalkControl : RaiseToTalkControl {
    private val _enabled = MutableStateFlow(false)
    override val enabled: StateFlow<Boolean> = _enabled
    val setCalls = mutableListOf<Boolean>()

    override fun setEnabled(on: Boolean) {
        setCalls.add(on)
        _enabled.value = on
    }

    /** The service changed the setting (toggle or battery cutoff). */
    fun setFromService(on: Boolean) {
        _enabled.value = on
    }
}

/**
 * Tests of the watch app's raise-to-talk wiring (issue #49): the toggle
 * mirrors the stored setting (including the automatic battery cutoff), is
 * hidden without a control, and the Cancel button cancels an active raise
 * session.
 */
class WearViewModelRaiseToTalkTest {

    private fun TestScope.newViewModel(control: RaiseToTalkControl?): WearViewModel {
        val connection = WearHaConnection(
            store = FakeStore(),
            transportFactory = { FakeTransportFactory() },
            clientInfoProvider = { null },
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )
        return WearViewModel(
            store = FakeStore(),
            connection = connection,
            audioInputFactory = { FakeAudioInput() },
            audioOutputFactory = { FakeAudioOutput() },
            raiseToTalk = control,
        )
    }

    @Test
    fun toggleMirrorsTheStoredSetting() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val control = FakeRaiseToTalkControl()
            val vm = newViewModel(control)
            runCurrent()
            assertTrue(vm.uiState.value.raiseToTalkAvailable)
            assertFalse(vm.uiState.value.raiseToTalkEnabled)

            // The service changed the setting (for example the automatic
            // battery cutoff turned it off): the toggle follows.
            control.setFromService(true)
            runCurrent()
            assertTrue(vm.uiState.value.raiseToTalkEnabled)

            vm.setRaiseToTalkEnabled(false)
            runCurrent()
            assertEquals(listOf(false), control.setCalls)
            assertFalse(vm.uiState.value.raiseToTalkEnabled)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun noControlHidesTheToggle() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = newViewModel(null)
            runCurrent()
            assertFalse(vm.uiState.value.raiseToTalkAvailable)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun cancelEverythingCancelsTheActiveRaiseSession() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = newViewModel(null)
            // An active raise session, as the service would have registered.
            val actions = FakeRaiseActions()
            val controller = RaiseSessionController(
                gateState = { RaiseGateState(enabled = true, batteryPercent = 80) },
                actions = actions,
                vadFactory = { RaiseVad(FakeVadDetector(listOf(0.9f))) },
            )
            ActiveRaiseSession.controller = controller
            try {
                controller.onRaise()
                actions.chunkListener?.invoke(ByteArray(3200))
                assertEquals(RaiseSessionController.State.RUN_ACTIVE, controller.state)

                vm.cancelEverything()
                assertEquals(RaiseSessionController.State.IDLE, controller.state)
                assertTrue(actions.calls.contains("cancelRun"))
            } finally {
                ActiveRaiseSession.controller = null
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun raiseSessionActivityShowsInTheUiState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = newViewModel(null)
            runCurrent()
            assertFalse(vm.uiState.value.raiseSessionActive)

            // The service reports a session start and end (CodeRabbit
            // review, PR #56: Cancel must show while a raise session is
            // active, even when the app was closed at the raise).
            ActiveRaiseSession.setActive(true)
            runCurrent()
            assertTrue(vm.uiState.value.raiseSessionActive)

            ActiveRaiseSession.setActive(false)
            runCurrent()
            assertFalse(vm.uiState.value.raiseSessionActive)
        } finally {
            ActiveRaiseSession.setActive(false)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stopTalkingEndsTheCaptureOfARaiseRun() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = newViewModel(null)
            val actions = FakeRaiseActions()
            val controller = RaiseSessionController(
                gateState = { RaiseGateState(enabled = true, batteryPercent = 80) },
                actions = actions,
                vadFactory = { RaiseVad(FakeVadDetector(listOf(0.9f))) },
            )
            ActiveRaiseSession.controller = controller
            try {
                controller.onRaise()
                actions.chunkListener?.invoke(ByteArray(3200))
                assertEquals(RaiseSessionController.State.RUN_ACTIVE, controller.state)

                // The screen has no input of its own: the stop tap ends the
                // raise session's capture so the run completes with the
                // audio captured so far (CodeRabbit review, PR #56).
                vm.stopTalking()
                assertEquals("closeMic", actions.calls.last())
                assertEquals(RaiseSessionController.State.RUN_ACTIVE, controller.state)
            } finally {
                ActiveRaiseSession.controller = null
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
