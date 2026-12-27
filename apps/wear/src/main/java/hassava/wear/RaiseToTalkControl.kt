package hassava.wear

import kotlinx.coroutines.flow.StateFlow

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

    /** Cancels the active session, if any. */
    fun cancel() {
        controller?.cancelSession()
    }
}
