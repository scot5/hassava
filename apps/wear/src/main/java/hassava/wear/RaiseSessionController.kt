package hassava.wear

import hassava.core.AudioInput

/**
 * The platform effects a raise-to-talk session needs, implemented by
 * [RaiseToTalkService] and faked in the unit tests. All methods are called
 * with the controller's lock held and must not block.
 */
interface RaiseSessionActions {
    /** Lights the screen itself (spec 00 B1: with Tilt to wake off the
     * watch stays dark on a raise, so the app lights it). */
    fun lightScreen()

    /** Lets the screen go dark again at the end of a session. */
    fun releaseScreen()

    /** Brief vibration when speech starts (spec 01 § Later: raise to talk). */
    fun vibrate()

    /** Opens the microphone and starts capturing; every chunk goes to
     * [onChunk]. Returns the input to hand to the Assist run. */
    fun openMic(onChunk: (ByteArray) -> Unit): AudioInput

    /** Closes the microphone; completing the audio flow marks the end of
     * speech (spec 01 § Assist pipeline). */
    fun closeMic(input: AudioInput)

    /** Acquires the shared HA connection (connect on raise, owner decision
     * 2026-12-27); reference counted with [releaseConnection]. */
    fun acquireConnection()

    fun releaseConnection()

    /** Starts the Assist run on [input] and calls [onFinished] when it
     * ends, fails or times out — exactly once. */
    fun startRun(input: AudioInput, onFinished: () -> Unit)

    /** Cancels the active run of this session, if any (UI cancel). */
    fun cancelRun()

    /** Battery below the cutoff: turn the feature off and stop the service. */
    fun switchItselfOff()
}

/**
 * The raise-to-talk session state machine (issue #49). Pure logic — the
 * Android wiring lives in [RaiseToTalkService]; the unit tests drive this
 * class with fake [RaiseSessionActions].
 *
 * States: IDLE (waiting for a raise) -> CAPTURING (microphone open, VAD
 * running, no speech yet) -> RUN_ACTIVE (speech detected, Assist run
 * started) -> IDLE. Thread-safe: sensor callbacks arrive on the main
 * thread, microphone chunks on the capture thread.
 *
 * Flow (spec 01 § Later: raise to talk, corrected with the phase 0
 * findings): on a raise the gates are checked, the screen is lit, the
 * connection is acquired (connect on raise) and the microphone opens. No
 * speech within the VAD window aborts the session — nothing leaves the
 * watch. Speech starts the run with the buffered audio first. End of
 * speech, cancel or the wrist dropping closes the microphone; the run then
 * completes with the captured audio. The session ends when the run ends.
 */
class RaiseSessionController(
    private val gateState: () -> RaiseGateState,
    private val actions: RaiseSessionActions,
    private val vadFactory: () -> RaiseVad,
) {

    enum class State { IDLE, CAPTURING, RUN_ACTIVE }

    private val lock = Any()

    var state = State.IDLE
        private set

    private var input: AudioInput? = null
    private var vad: RaiseVad? = null

    /** A raise signal from the wake-up tilt sensor (spec 00 B1). */
    fun onRaise() = synchronized(lock) {
        if (state != State.IDLE) return@synchronized
        if (!gateState().allowsRaise()) return@synchronized
        actions.lightScreen()
        actions.acquireConnection()
        val v = vadFactory()
        val mic = try {
            actions.openMic { chunk -> onChunk(chunk) }
        } catch (e: Exception) {
            // The microphone failed to open (permission revoked, recorder
            // error): end the session before it started.
            actions.releaseConnection()
            actions.releaseScreen()
            return@synchronized
        }
        vad = v
        input = mic
        state = State.CAPTURING
    }

    /** The wrist went down; the tilt sensor reports it (spec 00 B1). */
    fun onWristDrop() = synchronized(lock) {
        when (state) {
            State.CAPTURING -> abortLocked() // no speech: nothing is sent
            State.RUN_ACTIVE -> input?.let { actions.closeMic(it) } // end of speech
            State.IDLE -> Unit
        }
    }

    /** The run ended (run-end, error, cancel or timeout). */
    fun onRunFinished() = synchronized(lock) {
        endLocked()
    }

    /** Battery changed: below the cutoff the feature switches itself off. */
    fun onBatteryChanged() = synchronized(lock) {
        if (gateState().shouldSwitchItselfOff()) actions.switchItselfOff()
    }

    /** UI cancel of an active session: close the microphone, cancel the
     * run and end the session. No-op when idle. */
    fun cancelSession() = synchronized(lock) {
        if (state == State.IDLE) return@synchronized
        input?.let { actions.closeMic(it) }
        actions.cancelRun()
        endLocked()
    }

    /**
     * The microphone capture failed (reported by [RaiseAudioInput]). While
     * CAPTURING the session aborts — nothing was sent. While RUN_ACTIVE the
     * closed audio channel ends the speech and the run completes with what
     * was captured, so nothing extra happens here.
     */
    fun onMicError() = synchronized(lock) {
        if (state == State.CAPTURING) abortLocked()
    }

    private fun onChunk(chunk: ByteArray) = synchronized(lock) {
        if (state == State.IDLE) return@synchronized
        when (vad?.process(chunk)) {
            RaiseVad.Event.SPEECH_STARTED -> {
                state = State.RUN_ACTIVE
                actions.vibrate()
                val mic = input ?: return@synchronized
                actions.startRun(mic) { onRunFinished() }
            }
            RaiseVad.Event.SPEECH_ENDED -> input?.let { actions.closeMic(it) }
            RaiseVad.Event.NO_SPEECH -> abortLocked()
            null -> Unit
        }
    }

    /** No speech (or a raise aborted before any run): close and reset. */
    private fun abortLocked() {
        input?.let { actions.closeMic(it) }
        endLocked()
    }

    private fun endLocked() {
        input = null
        vad = null
        actions.releaseConnection()
        actions.releaseScreen()
        state = State.IDLE
    }
}
