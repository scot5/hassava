package hassava.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Connection to one Home Assistant instance: authentication, typed-text Assist
 * runs and the state machine from spec 01. Platform features (sockets, audio,
 * secure storage) sit behind interfaces, so this class stays free of UI and
 * direct platform calls.
 *
 * Long-lived token auth is used for early development only; the OAuth flow and
 * the platform SecureStore arrive with the app milestones.
 */
class HaClient(
    private val config: HaConfig,
    private val transportFactory: HaTransportFactory,
    private val scope: CoroutineScope,
    private val reconnectInitialDelay: Duration = 1.seconds,
    private val reconnectMaxDelay: Duration = 30.seconds,
    /** When set, the client registers with the companion integration on every connection (spec 02). */
    private val clientInfo: ClientInfo? = null,
    private val deviceController: DeviceController? = null,
    private val clock: Clock = Clock.System,
    /** How often a connected client registers again, so an integration reload cannot starve it (spec 02). */
    private val reRegisterInterval: Duration = 5.minutes,
) {
    private companion object {
        /** Bound on the unsubscribe send during run cleanup (finishRun). */
        val UNSUBSCRIBE_TIMEOUT = 5.seconds

        /** Bound on the register and subscribe answers of the integration (spec 02). */
        val SESSION_TIMEOUT = 10.seconds

        /** Attempts for a register or subscribe whose acknowledgement is lost (spec 02). */
        const val MAX_SESSION_ATTEMPTS = 3

        /** Bound on the audio buffered before stt-start (issue #67): 300 chunks = 30 s at 100 ms per chunk, matching the watch's raise buffer. */
        const val MAX_BUFFERED_AUDIO_CHUNKS = 300

        /** The PipelineEvent.Failed code and PipelineFailure code for a capture failure (issue #67). */
        const val AUDIO_INPUT_ERROR_CODE = "audio-input"

        /** The PipelineFailure message when a capture failure carries no message of its own. */
        const val AUDIO_INPUT_FAILURE_MESSAGE = "Audio input failed"

        /** Answers buffered for a slow collector; the integration re-sends what
         * was not acknowledged, so dropping the oldest is safe (spec 07). */
        const val BACKGROUND_EVENT_BUFFER = 32

        /** Request ids remembered to drop repeats (spec 02); bounded so a long
         * session cannot grow without limit. */
        const val MAX_REMEMBERED_BACKGROUND = 64

        /** The Failure reason when the platform speaker throws without a message. */
        const val BACKGROUND_PLAYBACK_FAILURE = "Playback failed"
    }

    private val _state = MutableStateFlow(AssistState())
    val state: StateFlow<AssistState> = _state.asStateFlow()

    /**
     * Background agent events for the app (spec 07): a pending request and,
     * later, its answer. Each event is emitted once: a repeat the integration
     * re-sends is dropped, and an answer this client already acknowledged is
     * acknowledged again (spec 02). A client that is not collecting misses
     * the event, but an answer it never acknowledged is sent again on the
     * next subscribe.
     */
    private val _backgroundEvents = MutableSharedFlow<BackgroundEvent>(
        extraBufferCapacity = BACKGROUND_EVENT_BUFFER,
        // The connection loop must never wait for a slow collector: the
        // integration keeps an unacknowledged answer and re-sends it.
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val backgroundEvents: SharedFlow<BackgroundEvent> = _backgroundEvents.asSharedFlow()

    /** Request ids already handed to the app, so a repeat is dropped (spec 02). */
    private val shownRequests = RememberedRequests(MAX_REMEMBERED_BACKGROUND)

    /** Request ids this client acknowledged, so a repeat is acknowledged again. */
    private val acknowledgedRequests = RememberedRequests(MAX_REMEMBERED_BACKGROUND)

    private val mutex = Mutex()
    private var lastCommandId = 0
    private var transport: HaTransport? = null
    private var connected = false
    private var connectSignal = CompletableDeferred<Unit>()
    private val pending = mutableMapOf<Int, Channel<ServerMessage>>()
    /** Active run ids with the owner token they were started with (issue
     * #33: one screen must not cancel the other screen's run on the shared
     * client). Null owner means the caller passed no token. */
    private val activeRuns = mutableMapOf<Int, Any?>()
    private var activeAudio: ActiveAudio? = null
    private var currentRunId: Int? = null
    /** Identity of the background answer being spoken, or null (spec 07). A
     * token, not a boolean: a playback that a run or a drop retired must not
     * reset the state when it returns. */
    private var backgroundPlayback: Any? = null
    /** The screen token the background playback belongs to, for [cancelActiveRun]. */
    private var backgroundPlaybackOwner: Any? = null
    private var connectionJob: Job? = null
    /** The device_id the integration returned at registration (spec 02). */
    private var deviceId: String? = null
    /** Registration and command collection of the current connection. */
    private var sessionJob: Job? = null

    /** Starts the connection loop: connect, authenticate, reconnect with backoff. */
    fun start() {
        if (connectionJob != null) return
        connectionJob = scope.launch { connectionLoop() }
    }

    /** Stops the connection loop, closes the socket and ends every active run
     * and background playback. Final: a stopped client cannot be started again. */
    fun stop() {
        connectionJob?.cancel()
        sessionJob?.cancel()
        transportFactory.close()
        scope.launch {
            // Retire the runs first (currency cleared under the mutex), then
            // stop the audio: a run loop only resumes after this point and
            // discards its events, and the output's latched stop() refuses
            // any playback already on its way (spec 01).
            val (channels, audio) = mutex.withLock {
                if (!connectSignal.isCompleted) {
                    connectSignal.completeExceptionally(CancellationException("HaClient stopped"))
                }
                currentRunId = null
                backgroundPlayback = null
                backgroundPlaybackOwner = null
                val open = pending.values.toList()
                pending.clear()
                activeRuns.clear()
                val a = activeAudio
                activeAudio = null
                open to a
            }
            audio?.input?.stop()
            audio?.output?.stop()
            // Close the run channels so collectors finish instead of waiting
            // forever on a connection that is gone.
            for (channel in channels) {
                channel.close()
            }
        }
    }

    /**
     * Runs one typed question through the Assist pipeline (start_stage and
     * end_stage "intent", spec 01). The returned flow emits progress events and
     * completes at run-end, on error, or when the connection drops. Pass the
     * previous [PipelineEvent.ReplyReceived.conversationId] to ask a follow-up
     * question in the same conversation. [owner] tags the run, so
     * [cancelActiveRun] can retract only that owner's runs (issue #33).
     */
    fun runTyped(
        text: String,
        conversationId: String? = null,
        pipelineId: String? = null,
        deviceId: String? = null,
        owner: Any? = null,
    ): Flow<PipelineEvent> = channelFlow {
        awaitConnected()
        val messages = Channel<ServerMessage>(Channel.UNLIMITED)
        val runDeviceId = deviceId ?: currentDeviceId()
        var id: Int? = null
        var completed = false
        try {
            // beginRun sends the run's first message itself, under the same
            // lock that allocates its id, so no session message can take a
            // higher id into the wire first (spec 01: ids strictly increase).
            val runId = beginRun(messages, null, owner) {
                runMessage(it, text, conversationId, pipelineId, runDeviceId)
            }
            id = runId
            updateStateIfCurrent(runId) { it.copy(status = AssistStatus.PROCESSING, transcript = text, error = null) }
            completed = collectTypedMessages(runId, messages, conversationId, this::send)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            send(PipelineEvent.ConnectionLost)
            val runId = id
            if (runId != null) {
                updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = HaError.Unreachable) }
            }
        } finally {
            val runId = id
            if (runId != null) {
                finishRun(runId, messages, completed)
            } else {
                // beginRun failed before the run existed; there is nothing
                // to clean up but the channel.
                messages.close()
            }
        }
    }

    /**
     * Collects one typed run's server messages. Returns true when the run
     * finished normally (run-end or an error from HA), false when it was
     * retired, cancelled or lost.
     */
    private suspend fun ProducerScope<PipelineEvent>.collectTypedMessages(
        runId: Int,
        messages: Channel<ServerMessage>,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Boolean {
        var conversation = conversationId
        for (message in messages) {
            when (retiredAction(runId, message, conversation, sendEvent)) {
                RunCurrency.STOP -> return false
                RunCurrency.DISCARD -> continue
                RunCurrency.CURRENT -> Unit
            }
            val progress = handleRunMessage(runId, message, conversation, sendEvent)
            conversation = progress.conversationId
            if (progress.finished) return true
        }
        return false
    }

    /**
     * Runs one voice command through the Assist pipeline (start_stage "stt",
     * end_stage "tts", spec 01). Capture starts at run start: chunks are
     * buffered until the stt-start event arrives, then sent to HA prefixed
     * with the stt binary handler id byte, so speech during a connection wait
     * and the opening word before stt-start are not lost (issue #67, owner
     * decision: capture while waiting, like the watch's raise buffering).
     * Sending stays gated on stt-start (spec 01 § Assist pipeline); the input
     * flow completing marks the end of speech (the handler byte alone). Plays
     * the reply through [audioOutput] when tts-end arrives, with the URL
     * resolved against the current HA URL. Starting to talk stops the playback
     * of a previous reply. Pass the previous conversation id to ask a
     * follow-up question in the same conversation. [owner] tags the run, so
     * [cancelActiveRun] can retract only that owner's runs (issue #33).
     */
    fun runVoice(
        audioInput: AudioInput,
        audioOutput: AudioOutput,
        conversationId: String? = null,
        pipelineId: String? = null,
        deviceId: String? = null,
        owner: Any? = null,
    ): Flow<PipelineEvent> = channelFlow {
        // Capture starts now, before the connection wait: chunks buffer in
        // [audioChunks] until launchAudioJob drains them after stt-start.
        // [audioFailure] completes when the input fails, so a failure during
        // the connection wait can fail the run fast.
        // The buffer is bounded like the watch's raise buffer
        // (RaiseAudioInput): when it fills with no drainer — the connection
        // is down and the user keeps talking — capture aborts gracefully
        // instead of growing memory without bound, and the run sends what it
        // has and ends speech.
        val audioChunks = Channel<ByteArray>(MAX_BUFFERED_AUDIO_CHUNKS)
        val audioFailure = CompletableDeferred<HaError>()
        val captureJob = launchCaptureJob(audioInput, audioChunks, audioFailure)
        try {
            if (!awaitVoiceConnected(audioFailure)) return@channelFlow
            runVoiceSession(
                audioInput,
                audioOutput,
                audioChunks,
                conversationId,
                pipelineId,
                deviceId,
                owner,
            )
        } finally {
            // Backstop for every exit path, including cancellation during the
            // connection wait, where the session's finally never runs.
            captureJob.cancel()
            audioInput.stop()
            audioChunks.close()
        }
    }

    /**
     * Captures the microphone into [audioChunks] until the input's flow ends
     * (issue #67). A full buffer with no drainer — the connection is down and
     * the user keeps talking — stops the input and closes the channel, so
     * capture aborts gracefully instead of growing memory without bound. Any
     * failure also completes [audioFailure], so a failure during the
     * connection wait can fail the run fast: an [HaException] keeps its own
     * error, any other exception maps to the audio-input pipeline failure.
     */
    private fun CoroutineScope.launchCaptureJob(
        audioInput: AudioInput,
        audioChunks: Channel<ByteArray>,
        audioFailure: CompletableDeferred<HaError>,
    ): Job = launch {
        try {
            audioInput.start().collect { chunk ->
                if (!audioChunks.trySend(chunk).isSuccess) {
                    audioInput.stop()
                    audioChunks.close()
                    return@collect
                }
            }
            audioChunks.close()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HaException) {
            audioFailure.complete(e.error)
            audioChunks.close(e)
        } catch (e: Exception) {
            // An ordinary recorder failure (for example AudioRecord.read
            // returning a negative value) must also wake a run that still
            // waits for the connection, exactly like an HaException does
            // (issue #67 review): without this the run would stay pending
            // and register on recovery for a capture that already failed.
            audioFailure.complete(
                HaError.PipelineFailure(AUDIO_INPUT_ERROR_CODE, e.message ?: AUDIO_INPUT_FAILURE_MESSAGE),
            )
            audioChunks.close(e)
        }
    }

    /**
     * Waits for the connection like [awaitConnectedForVoice]. Returns false
     * when the audio failed while the run waited (for example the VAD's
     * no-speech timeout, issue #67): the error is surfaced without
     * registering a run, so there is nothing to unsubscribe. A login-expired
     * error still propagates as [HaException], and cancellation propagates
     * like it does from [awaitConnectedForVoice].
     */
    private suspend fun ProducerScope<PipelineEvent>.awaitVoiceConnected(
        audioFailure: Deferred<HaError>,
    ): Boolean {
        try {
            awaitConnectedForVoice(audioFailure)
            return true
        } catch (e: HaException) {
            if (e.error is HaError.LoginExpired) throw e
            send(PipelineEvent.Failed(failureCode(e.error), e.error.toString()))
            return false
        }
    }

    /**
     * The connected part of a voice run ([runVoice]): registers the run,
     * streams the captured audio once stt-start arrives and collects the
     * server messages. Starting a run retires any active run, which stops a
     * playing reply (spec 01: starting to talk stops playback). beginRun
     * sends the run's first message under the same lock that allocates its
     * id (spec 01: ids strictly increase on the wire).
     */
    private suspend fun ProducerScope<PipelineEvent>.runVoiceSession(
        audioInput: AudioInput,
        audioOutput: AudioOutput,
        audioChunks: ReceiveChannel<ByteArray>,
        conversationId: String?,
        pipelineId: String?,
        deviceId: String?,
        owner: Any?,
    ) {
        val messages = Channel<ServerMessage>(Channel.UNLIMITED)
        val runDeviceId = deviceId ?: currentDeviceId()
        // Completed with the handler id once HA is ready to receive audio.
        val sttReady = CompletableDeferred<Int>()
        var audioJob: Job? = null
        var id: Int? = null
        var completed = false
        try {
            val runId = beginRun(messages, ActiveAudio(audioInput, audioOutput), owner) {
                voiceRunMessage(it, SAMPLE_RATE, conversationId, pipelineId, runDeviceId)
            }
            id = runId
            updateStateIfCurrent(runId) {
                it.copy(status = AssistStatus.LISTENING, transcript = null, replyText = null, error = null)
            }
            audioJob = launchAudioJob(sttReady, audioChunks, runId, this::send)
            completed = collectVoiceMessages(runId, messages, sttReady, audioOutput, conversationId, this::send)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            send(PipelineEvent.ConnectionLost)
            val runId = id
            if (runId != null) {
                updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = HaError.Unreachable) }
            }
        } finally {
            audioJob?.cancel()
            audioInput.stop()
            val runId = id
            if (runId != null) {
                finishRun(runId, messages, completed)
            } else {
                messages.close()
            }
        }
    }

    /**
     * Streams the captured microphone chunks to HA once [sttReady] completes
     * with the handler id: first the chunks buffered while the connection was
     * pending, then live ones (issue #67). The channel closing marks the end
     * of speech; a close cause fails the run. Failures surface through
     * [sendEvent] and end the run loop.
     */
    private fun CoroutineScope.launchAudioJob(
        sttReady: CompletableDeferred<Int>,
        audioChunks: ReceiveChannel<ByteArray>,
        runId: Int,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Job = launch {
        try {
            val handlerId = sttReady.await()
            for (chunk in audioChunks) {
                sendCommand(HaFrame.Binary(byteArrayOf(handlerId.toByte()) + chunk))
            }
            // The handler byte alone marks the end of speech (spec 01).
            sendCommand(HaFrame.Binary(byteArrayOf(handlerId.toByte())))
            updateStateIfCurrent(runId) {
                if (it.status == AssistStatus.LISTENING) {
                    it.copy(status = AssistStatus.PROCESSING)
                } else {
                    it
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: HaException) {
            failVoiceRun(runId, e.error, sendEvent)
        } catch (e: Exception) {
            failVoiceRun(
                runId,
                HaError.PipelineFailure(AUDIO_INPUT_ERROR_CODE, e.message ?: AUDIO_INPUT_FAILURE_MESSAGE),
                sendEvent,
            )
        }
    }

    /**
     * Consumes the run's server messages: gates the audio on stt-start (via
     * [SttGate]), plays the reply on tts-end, and hands everything else to
     * [handleRunMessage]. Returns true when the run finished normally (run-end
     * or an error from HA); false when it was retired, cancelled or lost.
     */
    private suspend fun ProducerScope<PipelineEvent>.collectVoiceMessages(
        runId: Int,
        messages: Channel<ServerMessage>,
        sttReady: CompletableDeferred<Int>,
        audioOutput: AudioOutput,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Boolean {
        val gate = SttGate()
        var conversation = conversationId
        for (message in messages) {
            when (retiredAction(runId, message, conversation, sendEvent)) {
                RunCurrency.STOP -> return false
                RunCurrency.DISCARD -> continue
                RunCurrency.CURRENT -> Unit
            }
            if (message is ServerMessage.Event &&
                handleVoiceEvent(runId, message.event, gate, sttReady, audioOutput, sendEvent)
            ) {
                continue
            }
            val progress = handleRunMessage(runId, message, conversation, sendEvent)
            conversation = progress.conversationId
            if (progress.finished) return true
        }
        return false
    }

    /** What a run loop should do with a message, given the run's currency. */
    private enum class RunCurrency { CURRENT, DISCARD, STOP }

    /**
     * Checks whether [runId] is still the current run. A retired run (newer
     * run, cancel, disconnect) has its events discarded — except a
     * connection-loss notice, which is delivered so the collector learns the
     * connection dropped, after which the loop stops.
     */
    private suspend fun retiredAction(
        runId: Int,
        message: ServerMessage,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): RunCurrency {
        if (mutex.withLock { currentRunId == runId }) return RunCurrency.CURRENT
        if (message is ServerMessage.ConnectionLost) {
            handleRunMessage(runId, message, conversationId, sendEvent)
            return RunCurrency.STOP
        }
        return RunCurrency.DISCARD
    }

    /**
     * Handles a voice run's server event that needs the platform audio
     * adapters: playback on tts-end, the stt binary handler id gate
     * otherwise. Returns true when the event was fully handled here (tts-end)
     * and the run loop should skip the generic handler.
     */
    private suspend fun handleVoiceEvent(
        runId: Int,
        event: JsonObject,
        gate: SttGate,
        sttReady: CompletableDeferred<Int>,
        audioOutput: AudioOutput,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Boolean {
        // Playback happens here, not in handleRunMessage, because it needs
        // the platform AudioOutput.
        if (event["type"].str() == "tts-end") {
            handleTtsEnd(runId, event, audioOutput, sendEvent)
            return true
        }
        val handlerId = gate.onEvent(event)
        if (handlerId != null && !sttReady.isCompleted) {
            sttReady.complete(handlerId)
        }
        return false
    }

    /**
     * Cancels active pipeline runs; HA stops each run on unsubscribe. With
     * [owner], only the runs started with that owner token are retired
     * (issue #33: one screen must not cancel the other screen's run on the
     * shared client); without it, every active run is retired. The shared
     * state returns to Idle when this call retires the current run, and also
     * when no run is current any more: a collector cancelled just before can
     * already have deregistered its run and left the status active.
     *
     * Background speech is cancelled like a run, with the same owner filter
     * (spec 07): Cancel stops it from every active state, and a background
     * request that is still running is not stopped in this version.
     */
    fun cancelActiveRun(owner: Any? = null) {
        scope.launch {
            // Retire the runs first: their loops stop at the currency check,
            // so a queued tts-end cannot start playback after this returns.
            val retired = retireRuns(owner)
            // Cancelling stops both recording and playback (spec 01).
            retired.audio?.input?.stop()
            retired.audio?.output?.stop()
            unsubscribeRetired(retired.ids)
            if (retired.resetState) resetRunState()
        }
    }

    /**
     * Retires the runs [owner] started (null: every active run) under the
     * mutex and returns what was retired. The shared audio belongs to the
     * current run, so it is returned only when that run is among the retired;
     * the state resets when the current run was retired or no run is current
     * any more — a collector cancelled just before can already have
     * deregistered its run and left the status active.
     *
     * Background speech is retired like a reply: Cancel stops it from every
     * status, and with a token it stops only that screen's speech (spec 07).
     */
    private suspend fun retireRuns(owner: Any?): RetiredRuns = mutex.withLock {
        val ids = mutableListOf<Int>()
        for ((id, runOwner) in activeRuns) {
            if (owner == null || runOwner === owner) ids.add(id)
        }
        val current = currentRunId
        val retiredCurrent = current != null && current in ids
        val retiredSpeech = backgroundPlayback != null &&
            (owner == null || backgroundPlaybackOwner === owner)
        val audio = if (retiredCurrent || retiredSpeech) activeAudio else null
        for (id in ids) {
            activeRuns.remove(id)
        }
        if (retiredSpeech) {
            backgroundPlayback = null
            backgroundPlaybackOwner = null
        }
        if (retiredCurrent) {
            currentRunId = null
        }
        if (audio != null) activeAudio = null
        // Background speech keeps the status active with no run, so another
        // screen's Cancel must not return the shared state to idle (spec 07).
        RetiredRuns(
            ids = ids,
            audio = audio,
            resetState = retiredCurrent || retiredSpeech ||
                (current == null && backgroundPlayback == null),
        )
    }

    /** Unsubscribes each retired run and closes its message channel. */
    private suspend fun unsubscribeRetired(ids: List<Int>) {
        for (id in ids) {
            unsubscribe(id)
            mutex.withLock { pending[id] }?.close()
        }
    }

    /** Returns the shared state to Idle when a run was active (spec 01). */
    private suspend fun resetRunState() {
        updateStateLocked {
            if (it.status == AssistStatus.PROCESSING ||
                it.status == AssistStatus.LISTENING ||
                it.status == AssistStatus.SPEAKING
            ) {
                it.copy(status = AssistStatus.IDLE)
            } else {
                it
            }
        }
    }

    /**
     * Registers a run as the current one, retiring every previous run: their
     * message loops stop at the currency check, their audio endpoints stop,
     * and HA is asked to unsubscribe them. One run at a time (spec 01).
     * Returns the new run's command id.
     *
     * The whole step — retiring the old runs, sending their unsubscribes,
     * allocating the new id and sending the run's first message — happens
     * under one mutex hold, so message ids reach the wire in allocation
     * order and HA never rejects a message with id_reuse (spec 01).
     * [firstMessage] builds the run's first message from its fresh id.
     * [owner] is stored with the run for [cancelActiveRun] (issue #33).
     */
    private suspend fun beginRun(
        messages: Channel<ServerMessage>,
        audio: ActiveAudio?,
        owner: Any?,
        firstMessage: (Int) -> String,
    ): Int {
        var previous: ActiveAudio? = null
        try {
            return mutex.withLock {
                previous = activeAudio
                val retired = activeRuns.keys.toList()
                activeRuns.clear()
                // A new run stops background speech like it stops a reply
                // (spec 01, 07): the playback's own cleanup then finds its
                // token gone and leaves the new run's state alone.
                backgroundPlayback = null
                backgroundPlaybackOwner = null
                activeAudio = audio
                sendRetirementUnsubscribes(retired)
                // Check the transport before registering the run, so a dead
                // connection cannot leave a registration no caller knows.
                val open = transport ?: throw HaException(HaError.Unreachable)
                val newId = ++lastCommandId
                activeRuns[newId] = owner
                currentRunId = newId
                pending[newId] = messages
                sendFirstMessage(open, newId, firstMessage)
                newId
            }
        } finally {
            stopRetiredAudio(previous, audio)
        }
    }

    /**
     * Sends the retirement unsubscribes, each with its own freshly allocated
     * id, so they precede the new run's id on the wire (spec 01). Called
     * with the mutex held.
     */
    private suspend fun sendRetirementUnsubscribes(retired: List<Int>) {
        for (oldId in retired) {
            val unsubscribeId = ++lastCommandId
            try {
                transport?.send(HaFrame.Text(unsubscribeMessage(unsubscribeId, oldId)))
            } catch (_: Exception) {
                // Socket already dead; the connection loop handles the rest.
            }
            pending.remove(oldId)?.close()
        }
    }

    /**
     * Sends the run's first message. On failure the registration is rolled
     * back, so no cleanup waits on an id the caller never learned. Called
     * with the mutex held.
     */
    private suspend fun sendFirstMessage(
        open: HaTransport,
        newId: Int,
        firstMessage: (Int) -> String,
    ) {
        try {
            open.send(HaFrame.Text(firstMessage(newId)))
        } catch (e: Exception) {
            // The run never reached HA: roll its registration back.
            pending.remove(newId)
            activeRuns.remove(newId)
            if (currentRunId == newId) currentRunId = null
            if (activeRuns.isEmpty()) activeAudio = null
            throw e
        }
    }

    /**
     * Stops the retired run's endpoints. Called outside the lock: platform
     * calls may be slow. A caller that reuses one instance across runs must
     * not have its new recording stopped by the retirement.
     */
    private suspend fun stopRetiredAudio(previous: ActiveAudio?, audio: ActiveAudio?) {
        previous?.let { old ->
            val oldInput = old.input
            if (oldInput != null && oldInput !== audio?.input) oldInput.stop()
            if (old.output !== audio?.output) old.output.stop()
        }
    }

    /**
     * Cleans up a finished run. When the run ended without HA confirming it
     * (microphone failure, collector gone) and HA still considers it active,
     * unsubscribe so HA does not wait for audio until its pipeline timeout.
     * Runs under [NonCancellable]: the callers invoke this from `finally` in
     * a possibly cancelled coroutine, where a suspending send would otherwise
     * be cancelled before it reaches HA. The send gets a bounded timeout so a
     * dead socket cannot hang the cleanup.
     */
    private suspend fun finishRun(id: Int, messages: Channel<ServerMessage>, completed: Boolean) {
        withContext(NonCancellable) {
            val stillActive = mutex.withLock {
                pending.remove(id)
                val active = activeRuns.containsKey(id)
                activeRuns.remove(id)
                if (currentRunId == id) currentRunId = null
                // A background playback started between the run's last event
                // and this cleanup owns the slot now (spec 07): clearing it
                // would leave the speech unstoppable by Cancel.
                if (activeRuns.isEmpty() && backgroundPlayback == null) activeAudio = null
                active
            }
            if (!completed && stillActive) {
                withTimeoutOrNull(UNSUBSCRIBE_TIMEOUT) { unsubscribe(id) }
            }
            messages.close()
        }
    }

    /** Best-effort unsubscribe of a run; HA stops the run on unsubscribe_events. */
    private suspend fun unsubscribe(runId: Int) {
        // unsubscribe_events needs its own fresh command id; the run id goes
        // in the "subscription" field. The id is allocated and sent under one
        // mutex hold, so it cannot reach the wire after a higher id (spec 01).
        try {
            sendNumbered(null) { unsubscribeMessage(it, runId) }
        } catch (_: Exception) {
            // Socket already dead; the connection loop handles the rest.
        }
    }

    /** Updates the shared state only while [id] is the current run. The check
     * and the write happen under one mutex hold, so a replacement run cannot
     * interleave between them. */
    private suspend fun updateStateIfCurrent(id: Int, transform: (AssistState) -> AssistState) {
        mutex.withLock {
            if (currentRunId == id) {
                _state.value = transform(_state.value)
            }
        }
    }

    // --- Background agent (spec 07) ---

    /**
     * Acknowledges a background answer the app has taken, so the integration
     * deletes it and stops re-sending it (spec 02, 07). Fire and forget: the
     * answer is shown or stored by then, and a lost acknowledgement is
     * repeated when the answer is delivered again.
     */
    fun acknowledgeBackground(requestId: String) {
        if (requestId.isEmpty()) return
        scope.launch {
            mutex.withLock { acknowledgedRequests.add(requestId) }
            sendBackgroundAck(requestId)
        }
    }

    /**
     * Speaks a background answer through [audioOutput] (spec 07).
     *
     * The output is registered as the active audio, so a new run,
     * [cancelActiveRun] or [stop] ends the speech like it ends a reply
     * (spec 01 § State machine). Refused unless the status is
     * [AssistStatus.IDLE], so an answer never talks over a run: the caller
     * keeps it and tries again when the status returns to idle.
     *
     * [url] is the answer's `tts_url`, resolved against the HA URL: an
     * absolute URL outside that origin is refused, like a reply's. Only
     * [BackgroundSpeech.Played] means the user heard it.
     */
    suspend fun playBackgroundAnswer(
        url: String,
        audioOutput: AudioOutput,
        owner: Any? = null,
    ): BackgroundSpeech {
        val resolved = config.resolveUrl(url) ?: return BackgroundSpeech.Refused
        val token = Any()
        val started = mutex.withLock {
            // A stopped or disconnected client has no session to speak over;
            // the caller keeps the answer and retries when it is idle again.
            if (_state.value.status == AssistStatus.IDLE && connected) {
                activeAudio = ActiveAudio(input = null, output = audioOutput)
                backgroundPlayback = token
                backgroundPlaybackOwner = owner
                _state.value = _state.value.copy(status = AssistStatus.SPEAKING)
                true
            } else {
                false
            }
        }
        if (!started) return BackgroundSpeech.Busy
        val failure = try {
            audioOutput.play(resolved)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.message ?: BACKGROUND_PLAYBACK_FAILURE
        } finally {
            // Only a playback that still owns the slot returns the state to
            // idle: a run, Cancel, a stop or a drop that retired it gave the
            // shared state its own meaning by then.
            mutex.withLock {
                if (backgroundPlayback === token) {
                    backgroundPlayback = null
                    backgroundPlaybackOwner = null
                    activeAudio = null
                    if (_state.value.status == AssistStatus.SPEAKING) {
                        _state.value = _state.value.copy(status = AssistStatus.IDLE)
                    }
                }
            }
        }
        return if (failure == null) BackgroundSpeech.Played else BackgroundSpeech.Failed(failure)
    }

    /** Sends one background acknowledgement, best effort (spec 02, 07). */
    private suspend fun sendBackgroundAck(requestId: String) {
        try {
            sendNumbered(null) { backgroundAckMessage(it, requestId) }
        } catch (_: Exception) {
            // The socket is gone; the integration re-sends the answer on the
            // next subscribe because it was never deleted.
        }
    }

    private suspend fun connectionLoop() {
        var backoff = reconnectInitialDelay
        while (currentCoroutineContext().isActive) {
            if (!connectOnce()) break
            if (!currentCoroutineContext().isActive) break
            delay(backoff)
            backoff = minOf(backoff + backoff, reconnectMaxDelay)
        }
    }

    /** One connection attempt; returns false when the loop must stop (login expired). */
    private suspend fun connectOnce(): Boolean {
        var session: HaTransport? = null
        var loginExpired = false
        try {
            val open = transportFactory.connect(config.webSocketUrl)
            session = open
            mutex.withLock { transport = open }
            sessionLoop(open)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HaException) {
            loginExpired = handleConnectionFailure(e)
        } catch (e: Exception) {
            onDisconnect(HaError.Unreachable)
        } finally {
            mutex.withLock {
                transport = null
                connected = false
                // Keep an incomplete signal: waiters captured it and the next
                // authenticated attempt completes that same signal. Replace it
                // only when an authenticated connection ended (the signal was
                // completed by auth_ok), not on every failed attempt.
                if (!loginExpired && connectSignal.isCompleted) {
                    connectSignal = CompletableDeferred()
                }
            }
            // The registration and command collection belong to this connection.
            sessionJob?.cancel()
            try {
                session?.close()
            } catch (_: Exception) {
                // The socket is already gone; there is nothing left to close.
            }
        }
        return !loginExpired
    }

    /** Handles a failed session; returns true when the token was rejected. */
    private suspend fun handleConnectionFailure(e: HaException): Boolean {
        if (e.error !is HaError.LoginExpired) {
            onDisconnect(e.error)
            return false
        }
        updateStateLocked { it.copy(status = AssistStatus.ERROR, error = e.error) }
        mutex.withLock { connectSignal.completeExceptionally(e) }
        return true
    }

    /** Runs one socket session until it fails. Authentication happens in-band. */
    private suspend fun sessionLoop(session: HaTransport) {
        session.frames.collect { frame ->
            val text = (frame as? HaFrame.Text)?.text ?: return@collect
            when (val message = parseServerMessage(text)) {
                is ServerMessage.AuthRequired ->
                    session.send(HaFrame.Text(authMessage(config.token)))
                is ServerMessage.AuthOk -> {
                    updateStateLocked { it.copy(status = AssistStatus.IDLE, error = null) }
                    mutex.withLock {
                        connected = true
                        connectSignal.complete(Unit)
                    }
                    // Register with the companion integration and collect its
                    // commands (spec 02). This runs in its own coroutine so a
                    // slow or absent integration never delays the voice loop.
                    if (clientInfo != null) startSession()
                }
                is ServerMessage.AuthInvalid ->
                    throw HaException(HaError.LoginExpired(message.message))
                is ServerMessage.Ping ->
                    session.send(HaFrame.Text(pongMessage()))
                is ServerMessage.Result -> dispatch(message.id, message)
                is ServerMessage.Event -> dispatch(message.id, message)
                else -> Unit
            }
        }
        // A clean close of the frame flow still means the socket is gone.
        throw HaException(HaError.Unreachable)
    }

    private suspend fun dispatch(id: Int, message: ServerMessage) {
        // Background events belong to no run: they are routed before the
        // channel lookup, so they arrive even when no run is active and never
        // reach a run's collector (spec 07).
        if (message is ServerMessage.Event && dispatchBackgroundEvent(message.event)) return
        val channel = mutex.withLock { pending[id] } ?: return
        // The run may have finished and closed its channel after the lookup;
        // a closed receiver must not throw into the connection loop.
        channel.trySend(message)
    }

    /**
     * Routes one background agent event to [backgroundEvents] (spec 07).
     * Returns true for both background types, also when the event is dropped:
     * they never belong to a run.
     *
     * The owner token is the one of the run that is current when the frame is
     * read. The asking run is still active when `background_pending` arrives,
     * and after a reconnect there is no owner.
     */
    private suspend fun dispatchBackgroundEvent(event: JsonObject): Boolean {
        val type = event["type"].str()
        if (type != BACKGROUND_EVENT_PENDING && type != BACKGROUND_EVENT_ANSWER) return false
        val owner = mutex.withLock { currentRunId?.let { activeRuns[it] } }
        val parsed = parseBackgroundEvent(event, owner) ?: return true
        // Pending and answer share one request id, so the repeat check is per
        // type: the answer to a pending request is not a repeat.
        if (mutex.withLock { shownRequests.add("$type:${parsed.requestId}") }) {
            _backgroundEvents.tryEmit(parsed)
            return true
        }
        // A repeat: the integration re-sends an answer it never saw
        // acknowledged (spec 02). A client that had already taken it
        // acknowledges it again, so a lost acknowledgement does not leave the
        // integration re-sending forever.
        if (parsed is BackgroundEvent.Answer &&
            mutex.withLock { acknowledgedRequests.contains(parsed.requestId) }
        ) {
            sendBackgroundAck(parsed.requestId)
        }
        return true
    }

    /** Starts registration and command collection for the current connection (spec 02). */
    private fun startSession() {
        sessionJob?.cancel()
        sessionJob = scope.launch {
            try {
                registerAndCollectCommands()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Registration failed (integration absent, timeout, dead
                // socket): the voice loop keeps working without device
                // features (spec 02).
            }
        }
    }

    /**
     * Registers this client with the companion integration, then executes
     * the commands it pushes on the subscription (spec 02). Runs once per
     * connection; a reconnect registers again. While the connection stays up
     * it registers again every [reRegisterInterval]: an integration reload
     * drops the sessions while the client's socket stays open, and only a
     * fresh register restores command delivery (spec 02). A failed register
     * or subscribe is retried at the next interval instead of ending the
     * session, so an integration installed or re-enabled while the socket
     * stays open starts working without a reconnect.
     */
    private suspend fun registerAndCollectCommands() {
        val info = clientInfo ?: return
        val capabilities = deviceController?.capabilities() ?: emptySet()
        // Duplicate command ids are remembered until their command expires
        // (spec 02) across re-registrations on this connection: a replay on
        // a new subscription inside the expiry window is still dropped.
        val seen = mutableMapOf<String, Instant>()
        while (currentCoroutineContext().isActive) {
            val newDeviceId = registerWithRetry(info, capabilities)
            if (newDeviceId != null) {
                mutex.withLock { deviceId = newDeviceId }
                // Subscribe, with the same retry: HA records the subscription
                // before it answers, so a lost acknowledgement must not end
                // command collection. Every attempt shares one channel, so a
                // command HA pushes to any recorded subscription id arrives.
                val commandChannel = Channel<ServerMessage>(Channel.UNLIMITED)
                val attemptIds = mutableListOf<Int>()
                try {
                    if (subscribeWithRetry(commandChannel, attemptIds)) {
                        // Collect until the connection drops (collectCommands
                        // returns) or the re-register interval elapses
                        // (timeout: loop and register again).
                        val dropped = withTimeoutOrNull(reRegisterInterval) {
                            collectCommands(commandChannel, seen)
                        }
                        if (dropped != null) return
                        continue
                    }
                } finally {
                    mutex.withLock { attemptIds.forEach { pending.remove(it) } }
                    commandChannel.close()
                }
            }
            // Registration or subscription failed — the integration is not
            // installed, is reloading, or its acknowledgements were lost.
            // Wait for the next interval and try again: the integration may
            // be installed or re-enabled while this socket stays open, and
            // only a fresh register restores command delivery (spec 02). The
            // voice loop is unaffected either way, and a dead connection
            // cancels this coroutine.
            delay(reRegisterInterval)
        }
    }

    /**
     * Registers with the integration, retrying with a fresh message id when
     * the acknowledgement times out: HA records the registration before it
     * answers, so giving up would leave the connection without command
     * delivery (spec 02). Returns the device_id, or null when registration
     * failed definitively, the connection dropped, or the attempts ran out.
     */
    private suspend fun registerWithRetry(info: ClientInfo, capabilities: Set<Capability>): String? {
        val registered = awaitSessionAnswer { registerMessage(it, info, capabilities) } ?: return null
        if (!registered.success) return null
        return registered.result?.get("device_id").str()
    }

    /**
     * Subscribes to commands, retrying with a fresh message id when the
     * acknowledgement is lost or late. Every attempt shares [commandChannel],
     * so a command HA pushes to any recorded subscription id still arrives; a
     * command event that arrives before the acknowledgement is dropped and
     * answered by HA's own timeout, never by a false success. Returns true
     * when subscribed.
     */
    private suspend fun subscribeWithRetry(
        commandChannel: Channel<ServerMessage>,
        attemptIds: MutableList<Int>,
    ): Boolean {
        repeat(MAX_SESSION_ATTEMPTS) {
            attemptIds.add(sendNumbered(commandChannel) { subscribeCommandsMessage(it) })
            when (val answer = withTimeoutOrNull(SESSION_TIMEOUT) { commandChannel.receive() }) {
                is ServerMessage.Result -> return answer.success
                is ServerMessage.ConnectionLost -> return false
                else -> Unit // acknowledgement lost or late, or a command event first: retry
            }
        }
        return false
    }

    /**
     * Sends one session command and waits for its result, retrying up to
     * [MAX_SESSION_ATTEMPTS] times with a fresh message id when the answer
     * times out: HA may have accepted the command whose acknowledgement was
     * lost. A definitive answer — a result or a lost connection — ends the
     * wait. Returns the result, or null when the connection dropped or the
     * attempts are exhausted.
     */
    private suspend fun awaitSessionAnswer(build: (Int) -> String): ServerMessage.Result? {
        repeat(MAX_SESSION_ATTEMPTS) {
            val channel = Channel<ServerMessage>(Channel.UNLIMITED)
            val id = sendNumbered(channel, build)
            val answer = try {
                withTimeoutOrNull(SESSION_TIMEOUT) { channel.receive() }
            } finally {
                mutex.withLock { pending.remove(id) }
                channel.close()
            }
            when (answer) {
                is ServerMessage.Result -> return answer
                is ServerMessage.ConnectionLost -> return null
                else -> Unit // acknowledgement lost or late: retry with a fresh id
            }
        }
        return null
    }

    /**
     * Executes the commands HA pushes on the subscription (spec 02). Expired
     * and duplicate command ids are dropped before they reach the controller.
     * [seen] is owned by the caller so duplicate ids stay remembered across
     * re-registrations on the same connection.
     */
    private suspend fun collectCommands(
        commandChannel: Channel<ServerMessage>,
        seen: MutableMap<String, Instant>,
    ) {
        val controller = deviceController
        for (message in commandChannel) {
            when (message) {
                is ServerMessage.ConnectionLost -> break
                is ServerMessage.Event -> {
                    val now = clock.now()
                    val command = parseCommandEvent(message.event, now) ?: continue
                    seen.entries.removeAll { (_, expiresAt) -> expiresAt <= now }
                    if (command.id in seen) continue
                    seen[command.id] = command.expiresAt
                    val result = try {
                        controller?.execute(command) ?: CommandResult.Unsupported
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        CommandResult.Failed(e.message ?: "Command execution failed")
                    }
                    // Fire and forget: HA answers this command with a result
                    // message whose id has no pending channel, so dispatch
                    // drops it.
                    sendNumbered(null) { commandResultMessage(it, command.id, result) }
                }
                else -> Unit
            }
        }
    }

    /**
     * Sends one numbered message. The id allocation, the pending registration
     * and the wire send happen under one mutex hold, so ids reach HA in
     * allocation order and HA never answers id_reuse (spec 01). A null channel
     * means fire-and-forget. Returns the allocated id.
     */
    private suspend fun sendNumbered(channel: Channel<ServerMessage>?, build: (Int) -> String): Int {
        mutex.withLock {
            val id = ++lastCommandId
            if (channel != null) pending[id] = channel
            val open = transport ?: throw HaException(HaError.Unreachable)
            open.send(HaFrame.Text(build(id)))
            return id
        }
    }

    /** The device_id from registration, added to runs that pass no explicit id (spec 01, 02). */
    private suspend fun currentDeviceId(): String? = mutex.withLock { deviceId }

    private suspend fun onDisconnect(error: HaError) {
        // Retire the runs first: their loops stop at the currency check, so a
        // buffered tts-end cannot start playback on a dead connection. The
        // ConnectionLost message itself is still delivered (the loop checks
        // let it through) so collectors learn the connection dropped.
        val (channels, audio) = mutex.withLock {
            val open = pending.values.toList()
            val a = activeAudio
            pending.clear()
            activeRuns.clear()
            activeAudio = null
            currentRunId = null
            // A dropped connection ends background speech too: its playback
            // must not return the state to idle over the error.
            backgroundPlayback = null
            backgroundPlaybackOwner = null
            open to a
        }
        // A run suspended in playback or recording must not hang on a dead
        // connection; stopping the audio releases it.
        audio?.input?.stop()
        audio?.output?.stop()
        for (channel in channels) {
            // trySend: a channel closed by its run's cleanup after the capture
            // above must not terminate connection handling.
            channel.trySend(ServerMessage.ConnectionLost(error))
            channel.close()
        }
        updateStateLocked { it.copy(status = AssistStatus.ERROR, error = error) }
    }

    private suspend fun awaitConnected() {
        while (true) {
            _state.value.error?.let { error ->
                if (error is HaError.LoginExpired) throw HaException(error)
            }
            val signal = mutex.withLock { connectSignal }
            signal.await()
            if (mutex.withLock { connected }) return
            // The connection dropped between the signal and now; wait for the next one.
        }
    }

    /**
     * Waits for the connection like [awaitConnected], but also fails fast when
     * the audio capture failed while waiting (issue #67): the error is thrown
     * as [HaException] so a voice run surfaces it without registering. The
     * audio failure wins ties: an error that completed together with the
     * connection recovery still fails the run without registering (PR #68
     * review), instead of registering and surfacing later through the audio
     * job. An exceptionally completed connect signal (stop, login expired)
     * propagates from the select like it does from [CompletableDeferred.await].
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun awaitConnectedForVoice(audioFailure: Deferred<HaError>) {
        while (true) {
            _state.value.error?.let { error ->
                if (error is HaError.LoginExpired) throw HaException(error)
            }
            if (audioFailure.isCompleted) throw HaException(audioFailure.getCompleted())
            if (mutex.withLock { connected }) return
            val signal = mutex.withLock { connectSignal }
            select<Unit> {
                signal.onAwait { }
                audioFailure.onAwait { }
            }
        }
    }

    /** Sends an unnumbered frame (audio binary); numbered messages go through [sendNumbered]. */
    private suspend fun sendCommand(frame: HaFrame) {
        val open = mutex.withLock { transport } ?: throw HaException(HaError.Unreachable)
        open.send(frame)
    }

    /** Updates the shared state under the mutex, so connection-level writes
     * cannot interleave with a run-scoped check-and-write. */
    private suspend fun updateStateLocked(transform: (AssistState) -> AssistState) {
        mutex.withLock {
            _state.value = transform(_state.value)
        }
    }

    /**
     * Fails a voice run from the audio coroutine (for example a missing
     * microphone permission): surfaces the error and ends the run loop.
     * [finishRun] unsubscribes HA for the unfinished run.
     */
    private suspend fun failVoiceRun(
        id: Int,
        error: HaError,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ) {
        sendEvent(PipelineEvent.Failed(failureCode(error), error.toString()))
        updateStateIfCurrent(id) { it.copy(status = AssistStatus.ERROR, error = error) }
        // Closing the run channel ends the run loop.
        mutex.withLock { pending[id] }?.close()
    }

    /** Maps an audio failure to the [PipelineEvent.Failed] code the app uses. */
    private fun failureCode(error: HaError): String = when (error) {
        is HaError.MicPermissionMissing -> "mic-permission-missing"
        is HaError.NoSpeechDetected -> "no-speech-detected"
        is HaError.PipelineFailure -> error.code
        else -> AUDIO_INPUT_ERROR_CODE
    }

    /** Plays the tts-end audio URL through [audioOutput], resolved against the HA URL. */
    private suspend fun handleTtsEnd(
        runId: Int,
        event: JsonObject,
        audioOutput: AudioOutput,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ) {
        val parsed = parsePipelineEvent(event) as? PipelineEvent.TtsAudioReady ?: return
        if (parsed.url.isEmpty()) return
        val url = config.resolveUrl(parsed.url)
        if (url == null) {
            // Absolute URL outside the configured HA origin: refuse it rather
            // than send the reply (and any data in the URL) to another host.
            val failure = HaError.PipelineFailure(
                "tts-url-refused",
                "Refusing a playback URL outside the Home Assistant origin",
            )
            sendEvent(PipelineEvent.Failed(failure.code, failure.message))
            updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = failure) }
            return
        }
        // The run may have been retired while this event was handled: a
        // retired run emits nothing more, and the output's latched stop()
        // refuses any playback already on its way (spec 01).
        if (mutex.withLock { currentRunId != runId }) return
        sendEvent(PipelineEvent.TtsAudioReady(url, parsed.mimeType))
        updateStateIfCurrent(runId) { it.copy(status = AssistStatus.SPEAKING) }
        try {
            audioOutput.play(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val failure = HaError.PipelineFailure("tts-playback", e.message ?: "Playback failed")
            sendEvent(PipelineEvent.Failed(failure.code, failure.message))
            updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = failure) }
        }
    }

    /** Outcome of one server message of an active run. */
    private data class RunProgress(val conversationId: String?, val finished: Boolean)

    /** Handles one server message of an active run; [RunProgress.finished] stops the run loop. */
    private suspend fun handleRunMessage(
        runId: Int,
        message: ServerMessage,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): RunProgress = when (message) {
        is ServerMessage.ConnectionLost -> {
            sendEvent(PipelineEvent.ConnectionLost)
            updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = message.error) }
            RunProgress(conversationId, finished = true)
        }
        is ServerMessage.Result -> RunProgress(conversationId, handleRunResult(runId, message, sendEvent))
        is ServerMessage.Event -> handleRunEvent(runId, message.event, conversationId, sendEvent)
        else -> RunProgress(conversationId, finished = false)
    }

    /** Handles the result confirmation of a run command; returns true when the run is over. */
    private suspend fun handleRunResult(
        runId: Int,
        message: ServerMessage.Result,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Boolean {
        if (message.success) return false
        val failure = HaError.PipelineFailure(
            message.errorCode ?: "unknown",
            message.errorMessage ?: "Unknown error",
        )
        sendEvent(PipelineEvent.Failed(failure.code, failure.message))
        updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = failure) }
        return true
    }

    /** Handles one pipeline event; returns the updated conversation and whether the run is over. */
    private suspend fun handleRunEvent(
        runId: Int,
        event: JsonObject,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): RunProgress {
        val parsed = parsePipelineEvent(event, conversationId)
            ?: return RunProgress(conversationId, finished = false)
        val conversation = if (parsed is PipelineEvent.RunStarted) parsed.conversationId else conversationId
        sendEvent(parsed)
        return when (parsed) {
            is PipelineEvent.ReplyReceived -> {
                updateStateIfCurrent(runId) { it.copy(replyText = parsed.text) }
                RunProgress(conversation, finished = false)
            }
            is PipelineEvent.TranscriptReceived -> {
                updateStateIfCurrent(runId) { it.copy(transcript = parsed.text) }
                RunProgress(conversation, finished = false)
            }
            is PipelineEvent.RunFinished -> {
                updateStateIfCurrent(runId) { it.copy(status = AssistStatus.IDLE) }
                RunProgress(conversation, finished = true)
            }
            is PipelineEvent.Failed -> {
                // HA reports "no text recognized" when the audio held no speech.
                val error = if (parsed.code.contains("no-text-recognized")) {
                    HaError.NoSpeechDetected
                } else {
                    HaError.PipelineFailure(parsed.code, parsed.message)
                }
                updateStateIfCurrent(runId) { it.copy(status = AssistStatus.ERROR, error = error) }
                RunProgress(conversation, finished = true)
            }
            else -> RunProgress(conversation, finished = false)
        }
    }
}

/** Spec 01: audio is 16 kHz, 16-bit, mono PCM. */
private const val SAMPLE_RATE = 16000

/** The audio endpoints holding the shared status: a voice run's input and
 * output, or a background answer's output alone (spec 07). A null input means
 * nothing is recording and Cancel only stops the playback. */
private class ActiveAudio(val input: AudioInput?, val output: AudioOutput)

/** What [HaClient.cancelActiveRun] retired: the run ids, the current run's
 * audio to stop (null when the current run was not retired), and whether the
 * shared state returns to Idle. */
private class RetiredRuns(val ids: List<Int>, val audio: ActiveAudio?, val resetState: Boolean)

/**
 * Tracks the stt-start gate of a voice run: audio may flow once HA has sent
 * stt-start and the stt binary handler id is known (from run-start's
 * runner_data on current HA, or the event data on older HA).
 */
private class SttGate {
    private var handlerId: Int? = null
    private var sttStarted = false

    /** Returns the handler id once audio may flow, null until then. */
    fun onEvent(event: JsonObject): Int? {
        when (event["type"].str()) {
            "run-start" -> handlerId = event["data"].obj().sttBinaryHandlerId() ?: handlerId
            "stt-start" -> {
                sttStarted = true
                if (handlerId == null) {
                    handlerId = event["data"].obj().sttBinaryHandlerId()
                }
            }
        }
        return if (sttStarted) handlerId else null
    }
}

/**
 * Remembers request ids in arrival order, bounded so a long session cannot
 * grow without limit. Spec 02: a repeated request id is dropped, and an answer
 * the client had already acknowledged is acknowledged again.
 */
private class RememberedRequests(private val max: Int) {
    private val ids = LinkedHashSet<String>()

    /** Returns true when the id is new, and forgets the oldest to stay bounded. */
    fun add(id: String): Boolean {
        if (!ids.add(id)) return false
        if (ids.size > max) ids.remove(ids.first())
        return true
    }

    fun contains(id: String): Boolean = id in ids
}
