package hassava.wear

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests of the raise-to-talk gates (issue #49, spec 01 § Later: raise to
 * talk § Rules): off by default, never while charging, in a call, off the
 * wrist, during another run, without the microphone permission or below
 * the battery cutoff.
 */
class RaiseGateStateTest {

    @Test
    fun enabledAndClearAllowsRaise() {
        assertTrue(RaiseGateState(enabled = true, batteryPercent = 80).allowsRaise())
    }

    @Test
    fun offByDefaultRefusesRaise() {
        assertFalse(RaiseGateState(enabled = false).allowsRaise())
    }

    @Test
    fun chargingRefusesRaise() {
        assertFalse(
            RaiseGateState(enabled = true, charging = true, batteryPercent = 80).allowsRaise(),
        )
    }

    @Test
    fun inCallRefusesRaise() {
        assertFalse(
            RaiseGateState(enabled = true, inCall = true, batteryPercent = 80).allowsRaise(),
        )
    }

    @Test
    fun offWristRefusesRaise() {
        assertFalse(
            RaiseGateState(enabled = true, onWrist = false, batteryPercent = 80).allowsRaise(),
        )
    }

    @Test
    fun activeRunRefusesRaise() {
        assertFalse(
            RaiseGateState(enabled = true, runActive = true, batteryPercent = 80).allowsRaise(),
        )
    }

    @Test
    fun missingMicPermissionRefusesRaise() {
        assertFalse(
            RaiseGateState(
                enabled = true,
                micPermissionGranted = false,
                batteryPercent = 80,
            ).allowsRaise(),
        )
    }

    @Test
    fun batteryBelowCutoffRefusesRaise() {
        assertFalse(
            RaiseGateState(enabled = true, batteryPercent = 19).allowsRaise(),
        )
        assertTrue(
            RaiseGateState(enabled = true, batteryPercent = 20).allowsRaise(),
        )
    }

    @Test
    fun unknownBatteryAllowsRaise() {
        assertTrue(RaiseGateState(enabled = true, batteryPercent = -1).allowsRaise())
    }

    @Test
    fun switchesItselfOffBelowCutoffWhenDischarging() {
        assertTrue(
            RaiseGateState(enabled = true, batteryPercent = 10).shouldSwitchItselfOff(),
        )
    }

    @Test
    fun lowBatteryOnChargerDoesNotSwitchOff() {
        // Charging already blocks raises; the feature stays on so it works
        // again once unplugged above the cutoff.
        assertFalse(
            RaiseGateState(
                enabled = true,
                charging = true,
                batteryPercent = 10,
            ).shouldSwitchItselfOff(),
        )
    }

    @Test
    fun disabledFeatureNeverSwitchesItselfOff() {
        assertFalse(
            RaiseGateState(enabled = false, batteryPercent = 10).shouldSwitchItselfOff(),
        )
    }
}
