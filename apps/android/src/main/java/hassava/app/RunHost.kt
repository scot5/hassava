package hassava.app

import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaClient
import hassava.core.HaException
import hassava.core.PipelineEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch

/**
 * The run mechanics of one screen (spec 01 § State machine, spec 06, issue
 * #30): admission, the pending bubbles with their cancel controls, waiting
 * for the connection, cancel, and the generation guard that discards late
 * events of a retired run. Shared by the main app and the assistant sheet
 * (issue #33): each screen has its own RunHost and its own [ChatThread], so
 * their threads and conversation ids are fully separate, while both run
 * through the one shared [HaConnection].
 *
 * All state is confined to [scope] (the owning ViewModel's viewModelScope).
 */
class RunHost(
    private val connection: HaConnection,
    private val chatThread: ChatThread,
    private val audioInputFactory: () -> AudioInput,
    private val audioOutputFactory: () -> AudioOutput,
    private val scope: CoroutineScope,
) {
    private val _waitingForConnection = MutableStateFlow(false)
    private val _tapModeActive = MutableStateFlow(false)

    /**
     * This screen's owner token, passed to every run so the core can retract
     * only this screen's runs on cancel (issue #33: one screen must not
     * cancel the other screen's run on the shared client).
     */
    private val runOwner = Any()

    /**
     * True while an accepted run waits for the connection to recover: its
     * collector exists but the core has not registered the run yet, so
     * cancelActiveRun cannot retract it (issue #30).
     */
    val waitingForConnection: StateFlow<Boolean> = _waitingForConnection.asStateFlow()

    /**
     * True while a voice run is active in tap mode: the run started but
     * [stopTalking] has not been called, so the on-device VAD (issue #37)
     * decides when speech ends. The hold button shows this state and a
     * second tap cancels the run (issue #38).
     */
    val tapModeActive: StateFlow<Boolean> = _tapModeActive.asStateFlow()

    /**
     * The microphone of the run currently accepted from the hold gesture, or
     * null when no run is active. Each run gets fresh audio endpoints (spec 01
     * AudioInput contract), and this identity keeps gesture acceptance,
     * release and cleanup scoped to the same run.
     */
    private var currentInput: AudioInput? = null

    /**
     * Generation of the thread, bumped whenever the thread is cleared. Events
     * of a run that belongs to an earlier thread are discarded, so a late
     * reply cannot repopulate a cleared thread or restore its conversation id
     * (spec 06: after Clear the next message has no follow-up context).
     */
    private var threadGeneration = 0

    /**
     * Collectors of the active runs, so [clearThread] and [cancel] can stop a
     * run that still waits for the connection and never reached the core,
     * where cancelActiveRun could not retract it (issue #30).
     */
    private var voiceRunJob: Job? = null
    private var typedRunJob: Job? = null

    /**
     * Synchronous admission reservation of a typed run, like [currentInput]
     * does for voice: until the core publishes PROCESSING, a second send
     * would pass the status guards and its run would retire this one,
     * stranding the accepted message without a reply. Released when the
     * run's collector ends.
     */
    private var typedRunPending = false

    /**
     * The thread bubble of the run currently in progress, or null when no run
     * is active or the run already delivered its reply (issue #30). The
     * bubble shows the busy animation and a cancel button while pending;
     * cancelling removes it from the thread.
     */
    private var activeBubbleId: Long? = null

    /**
     * The reply bubble of the run currently in progress, or null when the
     * active run has not delivered its reply yet (issue #30). Only this
     * reply ever shows the stop button, so an old reply's control cannot
     * cancel a newer run.
     */
    private var activeReplyId: Long? = null

    /**
     * Identity token of the run that waits for the connection, or null when
     * no run waits (issue #30). A token, not the job, because a collector's
     * `finally` can run before its [Job] reference is assigned.
     */
    private var waitingRunToken: Any? = null

    init {
        // A waiting run that reaches an active state has registered with the
        // core; it no longer waits for the connection (issue #30). The active
        // run's reply bubble offers a stop button while speaking (spec 01:
        // cancel works from every active state). Only the active run's reply
        // is marked, so an old reply cannot offer a control that cancels a
        // newer run (issue #30).
        scope.launch {
            var previousStatus: AssistStatus? = null
            connection.state.collect { state ->
                if (state.status == AssistStatus.LISTENING ||
                    state.status == AssistStatus.PROCESSING ||
                    state.status == AssistStatus.SPEAKING
                ) {
                    clearWaiting()
                }
                // Tap mode ends when the run leaves LISTENING: the VAD sent
                // the end-of-speech byte and the core moved to PROCESSING.
                // From then on a new press interrupts the reply instead of
                // toggle-cancelling (issue #38 review; spec 06: starting to
                // talk while a reply plays stops playback).
                if (previousStatus == AssistStatus.LISTENING &&
                    state.status != AssistStatus.LISTENING
                ) {
                    _tapModeActive.value = false
                }
                previousStatus = state.status
                chatThread.setReplyPlaying(
                    activeReplyId,
                    state.status == AssistStatus.SPEAKING,
                )
            }
        }
        // A new connection starts a fresh thread: retire the old runs and
        // discard their late events, like [clearThread] does (spec 06).
        scope.launch {
            var previous: HaClient? = null
            connection.client.collect { c ->
                if (c !== previous) {
                    previous = c
                    resetThread()
                }
            }
        }
    }

    /**
     * Admission guard shared by [startTalking] and [sendTyped] (spec 01):
     * refuses while disconnected, listening or processing; refuses when
     * another run holds admission (currentInput or typedRunPending) unless
     * the state says SPEAKING, where a new press interrupts the reply;
     * refuses while any screen's run waits for the connection, at any status
     * (spec 06: at most one run waits at a time, across both screens). The
     * status check alone is not enough: on recovery the core publishes Idle
     * before the waiting run registers and publishes an active status, so
     * the slot must be checked even then.
     * [allowInterrupt] is false for the sheet's auto-listen on invocation
     * (issue #35): admission then also refuses while a reply plays
     * (SPEAKING), so an invocation never retires another screen's run
     * mid-reply (spec 06) — the user talks via the button, which keeps the
     * interrupt.
     * Returns the client and current status when admitted, null when refused.
     */
    private fun admitRun(allowInterrupt: Boolean = true): Pair<HaClient, AssistStatus>? {
        val c = connection.currentClient() ?: return null
        val status = connection.state.value.status
        when (status) {
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return null
            AssistStatus.SPEAKING -> if (!allowInterrupt) return null
            else -> Unit
        }
        if (currentInput != null && status != AssistStatus.SPEAKING) return null
        if (typedRunPending) return null
        if (connection.hasWaitingRun()) return null
        return Pair(c, status)
    }

    /**
     * Hold-to-talk: starts a voice run and returns true when one started.
     * [stopTalking] (button released) completes the audio flow, which sends
     * the end-of-speech byte; the run then continues to the spoken reply.
     * Pressing while a reply plays interrupts it (spec 01); pressing while
     * disconnected or while another run is active is refused, so runs cannot
     * accumulate while the connection waits. [allowInterrupt] is false for
     * the sheet's auto-listen (issue #35), which then also refuses while a
     * reply plays.
     */
    fun startTalking(allowInterrupt: Boolean = true): Boolean {
        val (c, status) = admitRun(allowInterrupt) ?: return false
        val token = Any()
        // A run accepted while the connection is down takes the shared
        // waiting slot before anything else changes, so the other screen is
        // refused (spec 06: at most one run waits at a time, across both
        // screens). admitRun already checked the slot; the reservation is
        // repeated here so no state changes before it is held.
        if (status == AssistStatus.ERROR && !connection.reserveWaitingRun(token)) return false
        val input = audioInputFactory()
        currentInput = input
        // The in-progress voice run is visible as a pending bubble right
        // away; the transcript fills it in place when HA sends it (#30).
        val bubbleId = chatThread.appendPendingUserMessage("", typed = false)
        activeBubbleId = bubbleId
        activeReplyId = null
        chatThread.setReplyPlaying(null, false)
        val generation = threadGeneration
        // A run accepted while the connection is down waits in the core's
        // awaitConnected, where cancelActiveRun cannot reach it yet: track it
        // so Cancel retracts the collector job and the run never dispatches
        // (issue #30). Marked before the launch so a collector that ends
        // immediately still clears the flag in its finally.
        if (status == AssistStatus.ERROR) markWaiting(token)
        // Tap mode is active from the start: the finger may be released
        // before the hold threshold, leaving the VAD to end the run
        // (issue #38). stopTalking (push-to-talk release) or the collector
        // ending clears it.
        _tapModeActive.value = true
        // Tap mode ends when the AUDIO flow completes — the VAD endpointed,
        // the no-speech timeout fired, or the input was stopped — not only
        // when the whole run ends (issue #67). Offline, a run whose speech
        // was captured stays pending for the connection, and the button must
        // revert to its default state like after a push-to-talk release,
        // with cancel living on the bubble. The identity guard keeps a
        // retiring run's late completion from clearing a newer run's mode.
        val observed = object : AudioInput by input {
            override fun start(): Flow<ByteArray> =
                input.start().onCompletion {
                    if (currentInput === input) _tapModeActive.value = false
                }
        }
        launchVoiceCollector(c, input, observed, bubbleId, token, generation)
        return true
    }

    /**
     * Collects one voice run's events into the thread ([startTalking]). The
     * generation guard discards the events of a run that belongs to an
     * earlier thread (spec 06).
     */
    private fun launchVoiceCollector(
        c: HaClient,
        input: AudioInput,
        observed: AudioInput,
        bubbleId: Long,
        token: Any,
        generation: Int,
    ) {
        voiceRunJob = scope.launch {
            try {
                c.runVoice(observed, audioOutputFactory(), chatThread.conversationId, owner = runOwner)
                    .collect { event ->
                        if (generation == threadGeneration) handleRunEvent(event, bubbleId, typed = false)
                    }
            } catch (e: HaException) {
                // Expected connection failures (for example login expired);
                // the core state already carries the error.
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
                finishVoiceRun(input, bubbleId, token)
            }
        }
    }

    /**
     * Cleans up after a voice run's collector ends ([startTalking]).
     * Backstop: a run whose collector ends without a terminal event still
     * loses its cancel button, scoped to this run's own bubble, so a
     * retiring run cannot touch a newer run's. The core's runVoice stops the
     * input in its own finally on every exit path (issue #67); stop() is
     * idempotent, so the backstop double call is safe. Only the owning run
     * clears the tap-mode flag and the waiting slot, so a retiring collector
     * cannot clear a replacement run's state (issue #38 review).
     */
    private fun finishVoiceRun(input: AudioInput, bubbleId: Long, token: Any) {
        finishBubble(bubbleId)
        input.stop()
        if (currentInput === input) {
            currentInput = null
            _tapModeActive.value = false
        }
        if (waitingRunToken === token) clearWaiting()
    }

    fun stopTalking() {
        // Push-to-talk release: the finger was held past the threshold, so
        // stop the audio input and leave tap mode (issue #38).
        _tapModeActive.value = false
        currentInput?.stop()
    }

    /**
     * The hold gesture crossed the threshold and converted to push-to-talk
     * (issue #38). Disable the VAD's automatic silence endpointing on the
     * current input so recording continues until release, as before issue
     * #38; speech detection stays active for the release-time
     * NoSpeechDetected check (spec 06).
     */
    fun onHoldThresholdCrossed() {
        (currentInput as? VadAudioInput)?.autoEndpointEnabled = false
    }

    /**
     * Typed input (spec 06): sends a text message through the Assist pipeline
     * (start_stage "intent", spec 01). Admission follows the same rules as
     * hold-to-talk: refused while listening or processing, interrupts playback
     * while speaking. The message appears in the thread immediately; the reply
     * is appended when it arrives. Returns true when the message was accepted;
     * the caller clears the input field only on acceptance, so a refused send
     * never loses the typed text.
     */
    fun sendTyped(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val (c, status) = admitRun() ?: return false
        val token = Any()
        // Same shared waiting slot as [startTalking] (spec 06).
        if (status == AssistStatus.ERROR && !connection.reserveWaitingRun(token)) return false
        typedRunPending = true
        val generation = threadGeneration
        // The message appears in the thread immediately as a pending bubble
        // with a cancel button (issue #30).
        val bubbleId = chatThread.appendPendingUserMessage(trimmed, typed = true)
        activeBubbleId = bubbleId
        activeReplyId = null
        chatThread.setReplyPlaying(null, false)
        // Same waiting tracking as [startTalking] (issue #30).
        if (status == AssistStatus.ERROR) markWaiting(token)
        typedRunJob = scope.launch {
            try {
                c.runTyped(trimmed, chatThread.conversationId, owner = runOwner).collect { event ->
                    if (generation == threadGeneration) handleRunEvent(event, bubbleId, typed = true)
                }
            } catch (e: HaException) {
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
                finishBubble(bubbleId)
                typedRunPending = false
                if (waitingRunToken === token) clearWaiting()
            }
        }
        return true
    }

    /**
     * Clears the thread and resets the conversation id (spec 06 clear action).
     * The active runs are retired too: a run still waiting for the connection
     * is stopped through its collector job so it never dispatches, a
     * registered run through the core, and the generation guard discards
     * events already buffered for delivery — nothing of the cleared thread
     * repopulates it or restores the old conversation id.
     */
    fun clearThread() {
        resetThread()
        // Scoped to this screen's owner token, so Clear never cancels the
        // other screen's run on the shared client (issue #33).
        connection.currentClient()?.cancelActiveRun(runOwner)
    }

    /**
     * Local reset behind a fresh thread: bumps the generation, retires this
     * screen's run collectors and clears the thread, without touching the
     * core. Used when a new connection replaces the old one, where the old
     * client is stopped separately.
     */
    fun resetThread() {
        threadGeneration++
        activeBubbleId = null
        activeReplyId = null
        voiceRunJob?.cancel()
        typedRunJob?.cancel()
        clearWaiting()
        _tapModeActive.value = false
        chatThread.clear()
    }

    /**
     * Cancels the active or waiting run (spec 01, issue #30). The run's
     * pending bubble disappears from the thread; a reply already playing
     * keeps its bubbles and just stops. A run still waiting for the
     * connection has no command id in the core yet, so cancelActiveRun
     * cannot retract it: its collector job is cancelled so it never
     * dispatches when the connection recovers. A run that registered in the
     * meantime is retired through the core.
     */
    fun cancel() {
        activeBubbleId?.let { chatThread.removeUserMessage(it) }
        activeBubbleId = null
        activeReplyId?.let { chatThread.removePendingReply(it) }
        activeReplyId = null
        chatThread.setReplyPlaying(null, false)
        voiceRunJob?.cancel()
        typedRunJob?.cancel()
        clearWaiting()
        _tapModeActive.value = false
        // Scoped to this screen's owner token (issue #33).
        connection.currentClient()?.cancelActiveRun(runOwner)
    }

    /**
     * Retracts this screen's own active or waiting run when the screen
     * closes (issue #33). Does nothing when this screen owns no run, so a
     * closing screen never cancels the other screen's run on the shared
     * connection (spec 01: one run at a time).
     */
    fun retractOwnRun() {
        if (activeBubbleId == null && waitingRunToken == null) return
        cancel()
    }

    /** Marks the run behind [token] as waiting for the connection (issue #30). */
    private fun markWaiting(token: Any) {
        waitingRunToken = token
        _waitingForConnection.value = true
    }

    /** Clears the waiting flag and releases the shared waiting slot; a no-op
     * when no run waits (issue #30, spec 06). */
    private fun clearWaiting() {
        val token = waitingRunToken ?: return
        waitingRunToken = null
        _waitingForConnection.value = false
        connection.releaseWaitingRun(token)
    }

    /** Ends the bubble of the run behind [bubbleId]: the cancel button goes
    * away, the message stays. Clears [activeBubbleId] and [activeReplyId]
    * only when they still point at this run, so a retiring run cannot
    * finish a newer run's bubbles (issue #30). A pending assistant reply
    * that never received its text is removed, so no empty loading bubble
    * is left behind (issue #38 follow-up). */
    private fun finishBubble(bubbleId: Long) {
        chatThread.finishUserMessage(bubbleId)
        if (activeBubbleId == bubbleId) {
            activeBubbleId = null
            activeReplyId?.let { chatThread.removePendingReply(it) }
            activeReplyId = null
            chatThread.setReplyPlaying(null, false)
        }
    }

    /**
     * Applies a pipeline event to the chat thread (spec 06): the user's
     * spoken transcript fills the run's pending bubble in place, the
     * assistant's reply ends it, and errors appear in the thread. Typed
     * messages are appended by [sendTyped] directly; [IntentStarted] is not
     * double-counted because typed runs append on send. [bubbleId] is the
     * receiving run's own bubble, captured at launch (issue #30).
     *
     * The busy animation stops once the message is sent (issue #38
     * follow-up): for voice when the transcript arrives, for typed when HA
     * accepts the run ([RunStarted]). The cancel button stays until the run
     * ends.
     */
    private fun handleRunEvent(event: PipelineEvent, bubbleId: Long, typed: Boolean) {
        when (event) {
            is PipelineEvent.RunStarted -> {
                chatThread.setConversationId(event.conversationId)
                // Typed: HA accepted the run, the message is sent. The
                // assistant's loading indicator appears in the thread
                // (issue #38 follow-up).
                if (typed) {
                    chatThread.markUserMessageSent(bubbleId)
                    activeReplyId = chatThread.appendPendingReply()
                }
            }
            is PipelineEvent.TranscriptReceived -> {
                chatThread.setUserMessageText(bubbleId, event.text)
                // Voice: the transcript arrived, the message is sent. The
                // assistant's loading indicator appears in the thread
                // (issue #38 follow-up).
                chatThread.markUserMessageSent(bubbleId)
                activeReplyId = chatThread.appendPendingReply()
            }
            is PipelineEvent.ReplyReceived -> {
                // Fill in the pending reply's text: the loading indicator
                // stops and the reply shows (issue #38 follow-up). Falls
                // back to appending when no pending reply exists (for
                // example a voice run whose transcript never arrived).
                val replyId = activeReplyId
                if (replyId != null) {
                    chatThread.setReplyText(replyId, event.text, event.conversationId)
                } else {
                    activeReplyId = chatThread.appendReply(event.text, event.conversationId)
                }
                // The pending bubble keeps its cancel control through TTS
                // preparation (status stays PROCESSING until tts-end sets
                // SPEAKING); RunFinished or the collector's finally ends it.
            }
            is PipelineEvent.Failed -> {
                finishBubble(bubbleId)
                // "No speech detected" from the on-device VAD (issue #38)
                // is transient: the user just talks again, so the error
                // dismisses itself after a few seconds. All other errors
                // stay in the thread.
                if (event.code == NO_SPEECH_ERROR_CODE) {
                    appendAutoDismissError(event.message)
                } else {
                    chatThread.appendError(event.message)
                }
            }
            is PipelineEvent.ConnectionLost -> {
                finishBubble(bubbleId)
                chatThread.appendError("Connection to Home Assistant lost")
            }
            is PipelineEvent.RunFinished -> finishBubble(bubbleId)
            else -> Unit
        }
    }

    /**
     * Appends a transient error that dismisses itself after
     * [NO_SPEECH_ERROR_DISMISS_MS] (issue #38): "No speech detected" from
     * the on-device VAD is informational — the user just talks again — so
     * it must not linger in the thread. The removal is scoped to the
     * error's own id, so a cleared thread or a newer error is untouched.
     */
    private fun appendAutoDismissError(text: String) {
        val errorId = chatThread.appendError(text)
        scope.launch {
            delay(NO_SPEECH_ERROR_DISMISS_MS)
            chatThread.removeError(errorId)
        }
    }

    private companion object {
        /** How long a "No speech detected" error stays in the thread (issue #38). */
        const val NO_SPEECH_ERROR_DISMISS_MS = 5000L

        /** The PipelineEvent.Failed code the core uses for NoSpeechDetected. */
        const val NO_SPEECH_ERROR_CODE = "no-speech-detected"
    }
}
