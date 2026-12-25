package hassava.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.ClientInfo
import hassava.core.DeviceController
import hassava.core.HaClient
import hassava.core.HaConfig
import hassava.core.HaException
import hassava.core.HaTransportFactory
import hassava.core.OkHttpHaTransportFactory
import hassava.core.PipelineEvent
import hassava.core.SecureStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

private const val KEY_URL = "ha_url"
private const val KEY_TOKEN = "ha_token"
private const val KEY_CLIENT_ID = "client_id"

/** Screens of the app. */
enum class Screen { SETTINGS, TALK }

/** UI state of the chat app (spec 06). */
data class UiState(
    val screen: Screen = Screen.SETTINGS,
    val url: String = "",
    val token: String = "",
    val settingsError: String? = null,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val thread: List<ThreadItem> = emptyList(),
    val error: String? = null,
    val warning: String? = null,
    /**
     * True while an accepted run waits for the connection to recover: its
     * collector exists but the core has not registered the run yet, so
     * cancelActiveRun cannot retract it (issue #30). Cancel stays visible
     * while this is true.
     */
    val waitingForConnection: Boolean = false,
)

/**
 * Wires the core [HaClient] to the platform audio and secure storage and
 * exposes UI state. Survives rotation as a [ViewModel]; the thread, the
 * connection and the conversation all persist across configuration changes.
 * Process death clears the thread — session-only means session-only (spec 06).
 *
 * Every platform feature sits behind a core interface and is injected, so
 * the ViewModel unit tests run on the JVM with fakes; [create] is the
 * Android wiring.
 */
class AppViewModel(
    private val store: SecureStore,
    private val transportFactory: () -> HaTransportFactory,
    private val audioInputFactory: () -> AudioInput,
    private val audioOutputFactory: () -> AudioOutput,
    private val deviceController: DeviceController?,
    private val clientInfoProvider: suspend () -> ClientInfo?,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** The session-only chat thread (spec 06). */
    private val chatThread = ChatThread()

    private var client: HaClient? = null
    private var stateJob: Job? = null
    private var cachedClientInfo: ClientInfo? = null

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
     * Identity token of the run that waits for the connection, or null when
     * no run waits (issue #30). A token, not the job, because a collector's
     * `finally` can run before its [Job] reference is assigned.
     */
    private var waitingRunToken: Any? = null

    init {
        viewModelScope.launch {
            val url = store.get(KEY_URL)
            val token = store.get(KEY_TOKEN)
            _uiState.update { it.copy(url = url ?: "", token = token ?: "") }
            if (!url.isNullOrBlank() && !token.isNullOrBlank()) {
                try {
                    val config = HaConfig(url, token)
                    startClient(config)
                    _uiState.update {
                        it.copy(screen = Screen.TALK, warning = config.insecureWarning)
                    }
                } catch (e: IllegalArgumentException) {
                    _uiState.update { it.copy(settingsError = e.message) }
                }
            }
        }
        // Mirror the thread into the UI state.
        viewModelScope.launch {
            chatThread.items.collect { items ->
                _uiState.update { it.copy(thread = items) }
            }
        }
    }

    fun showSettings() {
        _uiState.update { it.copy(screen = Screen.SETTINGS) }
    }

    fun updateUrl(value: String) {
        _uiState.update { it.copy(url = value) }
    }

    fun saveSettings(url: String, token: String) {
        viewModelScope.launch {
            val config = try {
                HaConfig(url, token)
            } catch (e: IllegalArgumentException) {
                _uiState.update { it.copy(settingsError = e.message) }
                return@launch
            }
            // One committed profile: the endpoint and its credential are
            // stored together, never as two separate writes.
            store.putAll(mapOf(KEY_URL to url, KEY_TOKEN to token))
            startClient(config)
            _uiState.update {
                it.copy(
                    screen = Screen.TALK,
                    settingsError = null,
                    warning = config.insecureWarning,
                    url = url,
                    token = token,
                )
            }
        }
    }

    /**
     * Hold-to-talk: starts a voice run and returns true when one started.
     * [stopTalking] (button released) completes the audio flow, which sends
     * the end-of-speech byte; the run then continues to the spoken reply.
     * Pressing while a reply plays interrupts it (spec 01); pressing while
     * disconnected or while another run is active is refused, so runs cannot
     * accumulate while the connection waits.
     */
    fun startTalking(): Boolean {
        val c = client ?: return false
        val status = _uiState.value.status
        when (status) {
            // Actively recording or processing, or not connected: refuse.
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return false
            else -> Unit
        }
        // Guard the status-lag window: a press whose run has not shown up in
        // the state yet must not start a second collector — unless the state
        // says SPEAKING, where a press interrupts the reply (spec 01).
        if (currentInput != null && status != AssistStatus.SPEAKING) return false
        // A typed run the core has not published yet owns admission.
        if (typedRunPending) return false
        val input = audioInputFactory()
        currentInput = input
        val generation = threadGeneration
        val token = Any()
        // A run accepted while the connection is down waits in the core's
        // awaitConnected, where cancelActiveRun cannot reach it yet: track it
        // so Cancel retracts the collector job and the run never dispatches
        // (issue #30). Marked before the launch so a collector that ends
        // immediately still clears the flag in its finally.
        if (status == AssistStatus.ERROR) markWaiting(token)
        voiceRunJob = viewModelScope.launch {
            try {
                c.runVoice(input, audioOutputFactory(), chatThread.conversationId).collect { event ->
                    if (generation == threadGeneration) handleRunEvent(event)
                }
            } catch (e: HaException) {
                // Expected connection failures (for example login expired);
                // the core state already carries the error.
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
                if (currentInput === input) currentInput = null
                if (waitingRunToken === token) clearWaiting()
            }
        }
        return true
    }

    fun stopTalking() {
        currentInput?.stop()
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
        val c = client ?: return false
        val status = _uiState.value.status
        when (status) {
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return false
            else -> Unit
        }
        if (currentInput != null && status != AssistStatus.SPEAKING) return false
        if (typedRunPending) return false
        typedRunPending = true
        val generation = threadGeneration
        val token = Any()
        chatThread.appendUserMessage(trimmed, typed = true)
        // Same waiting tracking as [startTalking] (issue #30).
        if (status == AssistStatus.ERROR) markWaiting(token)
        typedRunJob = viewModelScope.launch {
            try {
                c.runTyped(trimmed, chatThread.conversationId).collect { event ->
                    if (generation == threadGeneration) handleRunEvent(event)
                }
            } catch (e: HaException) {
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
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
        threadGeneration++
        voiceRunJob?.cancel()
        typedRunJob?.cancel()
        clearWaiting()
        client?.cancelActiveRun()
        chatThread.clear()
    }

    /**
     * Cancels the active or waiting run (spec 01, issue #30). A run still
     * waiting for the connection has no command id in the core yet, so
     * cancelActiveRun cannot retract it: its collector job is cancelled so
     * it never dispatches when the connection recovers. A run that
     * registered in the meantime is retired through the core.
     */
    fun cancel() {
        voiceRunJob?.cancel()
        typedRunJob?.cancel()
        clearWaiting()
        client?.cancelActiveRun()
    }

    override fun onCleared() {
        client?.stop()
        stateJob?.cancel()
        super.onCleared()
    }

    /** Marks the run behind [token] as waiting for the connection (issue #30). */
    private fun markWaiting(token: Any) {
        waitingRunToken = token
        _uiState.update { it.copy(waitingForConnection = true) }
    }

    /** Clears the waiting flag; a no-op when no run waits (issue #30). */
    private fun clearWaiting() {
        if (waitingRunToken == null) return
        waitingRunToken = null
        _uiState.update { it.copy(waitingForConnection = false) }
    }

    /**
     * Appends a pipeline event to the chat thread (spec 06): the user's
     * spoken transcript, the assistant's reply, and errors. Typed messages
     * are appended by [sendTyped] directly; [IntentStarted] is not double-
     * counted because typed runs append on send.
     */
    private fun handleRunEvent(event: PipelineEvent) {
        when (event) {
            is PipelineEvent.RunStarted -> chatThread.setConversationId(event.conversationId)
            is PipelineEvent.TranscriptReceived ->
                chatThread.appendUserMessage(event.text, typed = false)
            is PipelineEvent.ReplyReceived ->
                chatThread.appendReply(event.text, event.conversationId)
            is PipelineEvent.Failed -> chatThread.appendError(event.message)
            is PipelineEvent.ConnectionLost ->
                chatThread.appendError("Connection to Home Assistant lost")
            else -> Unit
        }
    }

    private suspend fun startClient(config: HaConfig) {
        client?.stop()
        stateJob?.cancel()
        // The new client starts a fresh thread: retire the old runs and
        // discard their late events, like [clearThread] does.
        threadGeneration++
        voiceRunJob?.cancel()
        typedRunJob?.cancel()
        clearWaiting()
        val info = cachedClientInfo ?: clientInfoProvider()?.also { cachedClientInfo = it }
        val c = HaClient(
            config,
            transportFactory(),
            viewModelScope,
            clientInfo = info,
            deviceController = deviceController,
        )
        client = c
        chatThread.clear()
        stateJob = viewModelScope.launch {
            c.state.collect { state ->
                // A waiting run that reaches an active state has registered
                // with the core; it no longer waits for the connection (#30).
                if (state.status == AssistStatus.LISTENING ||
                    state.status == AssistStatus.PROCESSING ||
                    state.status == AssistStatus.SPEAKING
                ) {
                    clearWaiting()
                }
                _uiState.update {
                    it.copy(
                        status = state.status,
                        error = state.error?.toString(),
                    )
                }
            }
        }
        c.start()
    }

    companion object {
        /**
         * Android wiring: every platform feature behind a core interface
         * (spec 01), so the ViewModel unit tests run on the JVM with fakes.
         */
        fun create(context: Context): AppViewModel {
            val store = AndroidSecureStore(context)
            return AppViewModel(
                store = store,
                transportFactory = { OkHttpHaTransportFactory() },
                audioInputFactory = { AndroidAudioInput(context) },
                audioOutputFactory = { AndroidAudioOutput() },
                deviceController = AndroidDeviceController(context),
                clientInfoProvider = { loadClientInfo(context, store) },
            )
        }
    }
}

/**
 * The identity this phone registers with the companion integration
 * (spec 02). The client id is generated once and kept in the secure
 * storage, so HA sees the same device across reinstalls of the connection.
 */
private suspend fun loadClientInfo(context: Context, store: SecureStore): ClientInfo {
    val id = store.get(KEY_CLIENT_ID)
        ?: UUID.randomUUID().toString().also { store.put(KEY_CLIENT_ID, it) }
    val version = try {
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }
    } catch (e: Exception) {
        null
    } ?: "unknown"
    return ClientInfo(
        clientId = id,
        name = Build.MODEL,
        platform = "android",
        appVersion = version,
    )
}
