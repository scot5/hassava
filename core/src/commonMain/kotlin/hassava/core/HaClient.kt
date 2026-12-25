package hassava.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
) {
    private val _state = MutableStateFlow(AssistState())
    val state: StateFlow<AssistState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var lastCommandId = 0
    private var transport: HaTransport? = null
    private var connected = false
    private var connectSignal = CompletableDeferred<Unit>()
    private val pending = mutableMapOf<Int, Channel<ServerMessage>>()
    private val activeRuns = mutableSetOf<Int>()
    private var connectionJob: Job? = null

    /** Starts the connection loop: connect, authenticate, reconnect with backoff. */
    fun start() {
        if (connectionJob != null) return
        connectionJob = scope.launch { connectionLoop() }
    }

    /** Stops the connection loop, closes the socket and ends every active run.
     * Final: a stopped client cannot be started again. */
    fun stop() {
        connectionJob?.cancel()
        transportFactory.close()
        scope.launch {
            val channels = mutex.withLock {
                if (!connectSignal.isCompleted) {
                    connectSignal.completeExceptionally(CancellationException("HaClient stopped"))
                }
                val open = pending.values.toList()
                pending.clear()
                activeRuns.clear()
                open
            }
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
     * question in the same conversation.
     */
    fun runTyped(
        text: String,
        conversationId: String? = null,
        pipelineId: String? = null,
        deviceId: String? = null,
    ): Flow<PipelineEvent> = channelFlow {
        awaitConnected()
        val id = mutex.withLock { ++lastCommandId }
        val messages = Channel<ServerMessage>(Channel.UNLIMITED)
        mutex.withLock {
            pending[id] = messages
            activeRuns.add(id)
        }
        updateState { it.copy(status = AssistStatus.PROCESSING, transcript = text, error = null) }
        try {
            sendCommand(HaFrame.Text(runMessage(id, text, conversationId, pipelineId, deviceId)))
            var conversation = conversationId
            for (message in messages) {
                val progress = handleRunMessage(message, conversation, this::send)
                conversation = progress.conversationId
                if (progress.finished) break
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            send(PipelineEvent.ConnectionLost)
            updateState { it.copy(status = AssistStatus.ERROR, error = HaError.Unreachable) }
        } finally {
            mutex.withLock {
                pending.remove(id)
                activeRuns.remove(id)
            }
            messages.close()
        }
    }

    /** Cancels every active pipeline run; HA stops the run on unsubscribe. */
    fun cancelActiveRun() {
        scope.launch {
            val ids = mutex.withLock { activeRuns.toList() }
            for (id in ids) {
                // unsubscribe_events needs its own fresh command id; the run id
                // goes in the "subscription" field.
                val commandId = mutex.withLock { ++lastCommandId }
                try {
                    sendCommand(HaFrame.Text(unsubscribeMessage(commandId, id)))
                } catch (_: Exception) {
                    // Socket already dead; the connection loop handles the rest.
                }
                mutex.withLock { pending[id] }?.close()
            }
            updateState {
                if (it.status == AssistStatus.PROCESSING) it.copy(status = AssistStatus.IDLE) else it
            }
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
        updateState { it.copy(status = AssistStatus.ERROR, error = e.error) }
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
                    updateState { it.copy(status = AssistStatus.IDLE, error = null) }
                    mutex.withLock {
                        connected = true
                        connectSignal.complete(Unit)
                    }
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
        val channel = mutex.withLock { pending[id] } ?: return
        // The run may have finished and closed its channel after the lookup;
        // a closed receiver must not throw into the connection loop.
        channel.trySend(message)
    }

    private suspend fun onDisconnect(error: HaError) {
        val channels = mutex.withLock {
            val open = pending.values.toList()
            pending.clear()
            activeRuns.clear()
            open
        }
        for (channel in channels) {
            // trySend: a channel closed by its run's cleanup after the capture
            // above must not terminate connection handling.
            channel.trySend(ServerMessage.ConnectionLost(error))
            channel.close()
        }
        updateState { it.copy(status = AssistStatus.ERROR, error = error) }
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

    private suspend fun sendCommand(frame: HaFrame) {
        val open = mutex.withLock { transport } ?: throw HaException(HaError.Unreachable)
        open.send(frame)
    }

    private fun updateState(transform: (AssistState) -> AssistState) {
        _state.value = transform(_state.value)
    }

    /** Outcome of one server message of an active run. */
    private data class RunProgress(val conversationId: String?, val finished: Boolean)

    /** Handles one server message of an active run; [RunProgress.finished] stops the run loop. */
    private suspend fun handleRunMessage(
        message: ServerMessage,
        conversationId: String?,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): RunProgress = when (message) {
        is ServerMessage.ConnectionLost -> {
            sendEvent(PipelineEvent.ConnectionLost)
            updateState { it.copy(status = AssistStatus.ERROR, error = message.error) }
            RunProgress(conversationId, finished = true)
        }
        is ServerMessage.Result -> RunProgress(conversationId, handleRunResult(message, sendEvent))
        is ServerMessage.Event -> handleRunEvent(message.event, conversationId, sendEvent)
        else -> RunProgress(conversationId, finished = false)
    }

    /** Handles the result confirmation of a run command; returns true when the run is over. */
    private suspend fun handleRunResult(
        message: ServerMessage.Result,
        sendEvent: suspend (PipelineEvent) -> Unit,
    ): Boolean {
        if (message.success) return false
        val failure = HaError.PipelineFailure(
            message.errorCode ?: "unknown",
            message.errorMessage ?: "Unknown error",
        )
        sendEvent(PipelineEvent.Failed(failure.code, failure.message))
        updateState { it.copy(status = AssistStatus.ERROR, error = failure) }
        return true
    }

    /** Handles one pipeline event; returns the updated conversation and whether the run is over. */
    private suspend fun handleRunEvent(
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
                updateState { it.copy(replyText = parsed.text) }
                RunProgress(conversation, finished = false)
            }
            is PipelineEvent.RunFinished -> {
                updateState { it.copy(status = AssistStatus.IDLE) }
                RunProgress(conversation, finished = true)
            }
            is PipelineEvent.Failed -> {
                updateState {
                    it.copy(
                        status = AssistStatus.ERROR,
                        error = HaError.PipelineFailure(parsed.code, parsed.message),
                    )
                }
                RunProgress(conversation, finished = true)
            }
            else -> RunProgress(conversation, finished = false)
        }
    }
}
