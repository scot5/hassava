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
    /** Called after every state change, with the lock held; must not
     * block. The service wires it to publish the session activity to the
     * app UI (CodeRabbit review, PR #56). */
    private val onStateChange: (State) -> Unit = {},
) {

    enum class State { IDLE, CAPTURING, RUN_ACTIVE }

    private val lock = Any()

    var state = State.IDLE
        private set

    /** Identity of the current session, bumped at every start and end.
     * Callbacks that captured an older identity — a chunk already waiting
     * for the lock, the completion of a cancelled run — are rejected, so an
     * ended session cannot touch a replacement session or release the
     * shared connection twice (CodeRabbit review, PR #56). */
    private var generation = 0L

    private var input: AudioInput? = null
    private var micOpen = false
    private var vad: RaiseVad? = null

    /** A raise signal from the wake-up tilt sensor (spec 00 B1). */
    fun onRaise() = synchronized(lock) {
        if (state != State.IDLE) return@synchronized
        if (!gateState().allowsRaise()) return@synchronized
        actions.lightScreen()
        actions.acquireConnection()
        val v = vadFactory()
        val gen = ++generation
        val mic = try {
            actions.openMic { chunk -> onChunk(gen, chunk) }
        } catch (e: Exception) {
            // The microphone failed to open (permission revoked, recorder
            // error): end the session before it started.
            actions.releaseConnection()
            actions.releaseScreen()
            return@synchronized
        }
        vad = v
        input = mic
        micOpen = true
        setStateLocked(State.CAPTURING)
    }

    /** The wrist went down; the tilt sensor reports it (spec 00 B1). */
    fun onWristDrop() = synchronized(lock) {
        when (state) {
            State.CAPTURING -> abortLocked() // no speech: nothing is sent
            State.RUN_ACTIVE -> closeMicLocked() // end of speech
            State.IDLE -> Unit
        }
    }

    /** The run ended (run-end, error, cancel or timeout). A completion
     * callback of an ended or replaced session is ignored. */
    private fun onRunFinished(gen: Long) = synchronized(lock) {
        if (gen != generation) return@synchronized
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
        teardownLocked(cancelRun = true)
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

    /** The app's stop tap while a raise run is active: end the capture so
     * the run completes with the audio captured so far (spec 01 § Later:
     * raise to talk; CodeRabbit review, PR #56). No-op in any other
     * state. */
    fun onStopCapture() = synchronized(lock) {
        if (state == State.RUN_ACTIVE) closeMicLocked()
    }

    /** A gate condition turned false mid-session (off the wrist, charging,
     * in a call): stop listening — close the microphone and cancel the run
     * so nothing more is sent (owner decision 2026-12-27, CodeRabbit
     * review PR #56). No-op when idle. */
    fun onGateViolated() = synchronized(lock) {
        when (state) {
            State.CAPTURING -> abortLocked() // no speech yet: nothing was sent
            State.RUN_ACTIVE -> teardownLocked(cancelRun = true)
            State.IDLE -> Unit
        }
    }

    private fun onChunk(gen: Long, chunk: ByteArray) = synchronized(lock) {
        if (gen != generation) return@synchronized // an ended or replaced session
        if (state == State.IDLE) return@synchronized
        when (vad?.process(chunk)) {
            RaiseVad.Event.SPEECH_STARTED -> {
                // One run at a time (spec 01 § State machine): a manual run
                // may have started while this session was capturing. The
                // raise yields — abort instead of replacing the manual run
                // (owner decision 2026-12-27, CodeRabbit review PR #56).
                if (gateState().runActive) {
                    abortLocked()
                    return@synchronized
                }
                setStateLocked(State.RUN_ACTIVE)
                actions.vibrate()
                val mic = input ?: return@synchronized
                actions.startRun(mic) { onRunFinished(gen) }
            }
            RaiseVad.Event.SPEECH_ENDED -> closeMicLocked()
            RaiseVad.Event.NO_SPEECH -> abortLocked()
            null -> Unit
        }
    }

    /** Closes the microphone at most once per session, so a session never
     * releases its resources twice (CodeRabbit review, PR #56). */
    private fun closeMicLocked() {
        if (!micOpen) return
        micOpen = false
        input?.let { actions.closeMic(it) }
    }

    /** Ends an active session. The generation is invalidated first: the
     * service scope uses Dispatchers.Main.immediate, so cancelling the
     * run can execute its completion callback synchronously, inside this
     * call — that callback must already be stale, or it would end the
     * session a second time and release the connection twice
     * (CodeRabbit review, PR #56). */
    private fun teardownLocked(cancelRun: Boolean) {
        generation++
        closeMicLocked()
        if (cancelRun) actions.cancelRun()
        endLocked()
    }

    /** No speech (or a raise aborted before any run): close and reset. */
    private fun abortLocked() {
        generation++
        closeMicLocked()
        endLocked()
    }

    private fun endLocked() {
        // Invalidate the late callbacks of this session.
        generation++
        // The service can end a session while the microphone is still open
        // (connection or session timeout): close it before dropping the
        // input, or capture continues with no owner (CodeRabbit review,
        // PR #56).
        closeMicLocked()
        input = null
        vad = null
        actions.releaseConnection()
        actions.releaseScreen()
        setStateLocked(State.IDLE)
    }

    private fun setStateLocked(newState: State) {
        state = newState
        onStateChange(newState)
    }
}
