package hassava.app

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.ClientInfo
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
)

/**
 * Wires the core [HaClient] to the platform audio and secure storage and
 * exposes UI state. Survives rotation as a [ViewModel]; the thread, the
 * connection and the conversation all persist across configuration changes.
 * Process death clears the thread — session-only means session-only (spec 06).
 */
class AppViewModel(
    private val context: Context,
    private val store: SecureStore = AndroidSecureStore(context),
    private val transportFactory: () -> HaTransportFactory = { OkHttpHaTransportFactory() },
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
    private var currentInput: AndroidAudioInput? = null

    /**
     * Generation of the thread, bumped whenever the thread is cleared. Events
     * of a run that belongs to an earlier thread are discarded, so a late
     * reply cannot repopulate a cleared thread or restore its conversation id
     * (spec 06: after Clear the next message has no follow-up context).
     */
    private var threadGeneration = 0

    /**
     * Collectors of the active runs, so [clearThread] can stop a run that
     * still waits for the connection and never reached the core, where
     * cancelActiveRun could not retract it.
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
        when (_uiState.value.status) {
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
        if (currentInput != null && _uiState.value.status != AssistStatus.SPEAKING) return false
        // A typed run the core has not published yet owns admission.
        if (typedRunPending) return false
        val input = AndroidAudioInput(context)
        currentInput = input
        val generation = threadGeneration
        voiceRunJob = viewModelScope.launch {
            try {
                c.runVoice(input, AndroidAudioOutput(), chatThread.conversationId).collect { event ->
                    if (generation == threadGeneration) handleRunEvent(event)
                }
            } catch (e: HaException) {
                // Expected connection failures (for example login expired);
                // the core state already carries the error.
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
                if (currentInput === input) currentInput = null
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
        when (_uiState.value.status) {
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return false
            else -> Unit
        }
        if (currentInput != null && _uiState.value.status != AssistStatus.SPEAKING) return false
        if (typedRunPending) return false
        typedRunPending = true
        val generation = threadGeneration
        chatThread.appendUserMessage(trimmed, typed = true)
        typedRunJob = viewModelScope.launch {
            try {
                c.runTyped(trimmed, chatThread.conversationId).collect { event ->
                    if (generation == threadGeneration) handleRunEvent(event)
                }
            } catch (e: HaException) {
                if (generation == threadGeneration) chatThread.appendError(e.error.toString())
            } finally {
                typedRunPending = false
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
        client?.cancelActiveRun()
        chatThread.clear()
    }

    fun cancel() {
        client?.cancelActiveRun()
    }

    override fun onCleared() {
        client?.stop()
        stateJob?.cancel()
        super.onCleared()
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
        val c = HaClient(
            config,
            transportFactory(),
            viewModelScope,
            clientInfo = clientInfo(),
            deviceController = AndroidDeviceController(context),
        )
        client = c
        chatThread.clear()
        stateJob = viewModelScope.launch {
            c.state.collect { state ->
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

    /**
     * The identity this phone registers with the companion integration
     * (spec 02). The client id is generated once and kept in the secure
     * storage, so HA sees the same device across reinstalls of the connection.
     */
    private suspend fun clientInfo(): ClientInfo {
        cachedClientInfo?.let { return it }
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
        ).also { cachedClientInfo = it }
    }

    private companion object {
        const val KEY_URL = "ha_url"
        const val KEY_TOKEN = "ha_token"
        const val KEY_CLIENT_ID = "client_id"
    }
}
