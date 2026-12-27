package hassava.wear

/**
 * The conditions under which a raise may start a raise-to-talk session
 * (issue #49, spec 01 § Later: raise to talk § Rules). Read live at raise
 * time by the service; pure data so the rules are unit tested on the JVM.
 *
 * @param enabled the user turned the feature on (off by default)
 * @param charging the watch is on the charger: never listen
 * @param inCall a phone call is active on the watch
 * @param onWrist the off-body sensor says the watch is being worn; true
 *        when the sensor is absent (fail-open, spec 00 B6 is unverified —
 *        tracked in issue #50)
 * @param runActive another voice run is active (tap-to-talk or a previous
 *        raise): one run at a time (spec 01 § State machine)
 * @param micPermissionGranted the microphone permission is granted
 * @param batteryPercent battery level 0-100, or -1 when unknown
 * @param batteryCutoffPercent below this level (and not charging) the
 *        feature switches itself off (owner decision 2026-12-27: 20%)
 */
data class RaiseGateState(
    val enabled: Boolean = false,
    val charging: Boolean = false,
    val inCall: Boolean = false,
    val onWrist: Boolean = true,
    val runActive: Boolean = false,
    val micPermissionGranted: Boolean = true,
    val batteryPercent: Int = -1,
    val batteryCutoffPercent: Int = 20,
) {
    /** True when a raise signal may open a session. */
    fun allowsRaise(): Boolean =
        enabled &&
            !charging &&
            !inCall &&
            onWrist &&
            !runActive &&
            micPermissionGranted &&
            (batteryPercent < 0 || batteryPercent >= batteryCutoffPercent)

    /**
     * True when the feature must switch itself off: enabled, discharging
     * and below the cutoff. Charging already blocks raises, so a low
     * battery on the charger does not turn the feature off.
     */
    fun shouldSwitchItselfOff(): Boolean =
        enabled && !charging && batteryPercent in 0 until batteryCutoffPercent
}
