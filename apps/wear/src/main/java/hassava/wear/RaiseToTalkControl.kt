package hassava.wear

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app-side control of raise to talk (issue #49), injected into
 * [WearViewModel] so the unit tests run on the JVM with a fake. The
 * Android implementation is [AndroidRaiseToTalkControl].
 */
interface RaiseToTalkControl {
    /** Whether the feature is on; mirrors the stored setting, so the
     * automatic battery cutoff and the app toggle both show up here. */
    val enabled: StateFlow<Boolean>

    /** Turns the feature on or off; starts or stops the service. */
    fun setEnabled(on: Boolean)
}

/**
 * Process-wide handle of the running raise-to-talk session, so the app UI
 * can cancel a session that started from a raise while the app was closed
 * (spec 01 § Later: raise to talk § Rules: cancelling is one tap). Set by
 * [RaiseToTalkService]; plain Kotlin so JVM tests can load it safely.
 */
object ActiveRaiseSession {
    @Volatile
    var controller: RaiseSessionController? = null

    private val _active = MutableStateFlow(false)

    /** True while a raise session is active (capturing or running), so the
     * app shows Cancel and routes the stop tap to the session (spec 01 §
     * Later: raise to talk § Rules: cancelling is one tap; CodeRabbit
     * review, PR #56). Set by the service from the controller's state
     * changes. */
    val active: StateFlow<Boolean> = _active.asStateFlow()

    /** Cancels the active session, if any. */
    fun cancel() {
        controller?.cancelSession()
    }

    /** Ends the capture of an active raise run so the run completes with
     * the audio captured so far (the app's stop tap). */
    fun stopCapture() {
        controller?.onStopCapture()
    }

    internal fun setActive(on: Boolean) {
        _active.value = on
    }
}
