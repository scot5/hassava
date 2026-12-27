package hassava.app

import hassava.core.AudioInput

/**
 * An [AudioInput] that reports whether its most recent [stop] arrived
 * before its recorder session was registered (issue #67, PR #68 review).
 * [VadAudioInput] uses this to separate a stop before recording started —
 * which completes silently, like a stop before [start] — from a release
 * during capture with no speech detected, which surfaces NoSpeechDetected
 * (issue #38). Both can end the flow with zero chunks, so the chunk count
 * cannot tell them apart; only the delegate knows which stop it received.
 *
 * App-module only: the core [AudioInput] contract is unchanged.
 */
interface StopAwareAudioInput : AudioInput {
    /**
     * True when the most recent [stop] found no registered session, so the
     * stop arrived before recording started. False when the stop reached a
     * registered session. Safe to read from any thread, after [stop] returns.
     */
    val stoppedBeforeStart: Boolean
}
