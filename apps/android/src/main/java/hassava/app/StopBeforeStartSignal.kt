package hassava.app

import hassava.core.AudioInput

/**
 * Signals that an [AudioInput.stop] arrived before the recorder session was
 * registered, so [AudioInput.start]'s flow completes without recording
 * (issue #67, PR #68 review). [AndroidAudioInput] throws this from [start]'s
 * flow when it consumes a pending stop; [VadAudioInput] catches it and
 * completes silently instead of surfacing NoSpeechDetected.
 *
 * The signal travels with the flow completion itself, so the decision needs
 * no cross-thread flag: a stop before recording and a release during capture
 * can both end the flow with zero chunks, and only the completion cause
 * separates them atomically.
 *
 * App-module only: the core [AudioInput] contract is unchanged. Any consumer
 * of [AndroidAudioInput] other than [VadAudioInput] must handle this signal.
 */
class StopBeforeStartSignal : RuntimeException("stop arrived before the recorder session started")
