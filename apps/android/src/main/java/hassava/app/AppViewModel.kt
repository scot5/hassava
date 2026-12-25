package hassava.app

import android.content.Context
import hassava.core.AssistStatus
import hassava.core.HaClient
import hassava.core.HaConfig
import hassava.core.HaException
import hassava.core.HaTransportFactory
import hassava.core.OkHttpHaTransportFactory
import hassava.core.PipelineEvent
import hassava.core.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Screens of the bare app. */
enum class Screen { SETTINGS, TALK }

/** UI state of the bare voice-loop app (milestone 2). */
data class UiState(
    val screen: Screen = Screen.SETTINGS,
    val url: String = "",
    val token: String = "",
    val settingsError: String? = null,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val transcript: String? = null,
    val replyText: String? = null,
    val error: String? = null,
    val warning: String? = null,
)

/**
 * Wires the core [HaClient] to the platform audio and secure storage and
 * exposes UI state. Follow-up questions keep the conversation id of the
 * previous run.
 */
class AppViewModel(
    private val context: Context,
    private val scope: CoroutineScope,
    private val store: SecureStore = AndroidSecureStore(context),
    private val transportFactory: () -> HaTransportFactory = { OkHttpHaTransportFactory() },
) {
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var client: HaClient? = null
    private var stateJob: Job? = null
    private var conversationId: String? = null

    /**
     * The microphone of the run currently accepted from the hold gesture, or
     * null when no run is active. Each run gets fresh audio endpoints (spec 01
     * AudioInput contract), and this identity keeps gesture acceptance,
     * release and cleanup scoped to the same run.
     */
    private var currentInput: AndroidAudioInput? = null

    init {
        scope.launch {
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
    }

    fun showSettings() {
        _uiState.update { it.copy(screen = Screen.SETTINGS) }
    }

    fun updateUrl(value: String) {
        _uiState.update { it.copy(url = value) }
    }

    fun saveSettings(url: String, token: String) {
        scope.launch {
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
        val input = AndroidAudioInput(context)
        currentInput = input
        scope.launch {
            try {
                c.runVoice(input, AndroidAudioOutput(), conversationId).collect { event ->
                    when (event) {
                        is PipelineEvent.RunStarted -> conversationId = event.conversationId
                        is PipelineEvent.ReplyReceived -> conversationId = event.conversationId
                        else -> Unit
                    }
                }
            } catch (e: HaException) {
                // Expected connection failures (for example login expired);
                // the core state already carries the error.
                _uiState.update { it.copy(error = e.error.toString()) }
            } finally {
                if (currentInput === input) currentInput = null
            }
        }
        return true
    }

    fun stopTalking() {
        currentInput?.stop()
    }

    fun cancel() {
        client?.cancelActiveRun()
    }

    fun close() {
        client?.stop()
        stateJob?.cancel()
    }

    private fun startClient(config: HaConfig) {
        client?.stop()
        stateJob?.cancel()
        val c = HaClient(config, transportFactory(), scope)
        client = c
        conversationId = null
        stateJob = scope.launch {
            c.state.collect { state ->
                _uiState.update {
                    it.copy(
                        status = state.status,
                        transcript = state.transcript,
                        replyText = state.replyText,
                        error = state.error?.toString(),
                    )
                }
            }
        }
        c.start()
    }

    private companion object {
        const val KEY_URL = "ha_url"
        const val KEY_TOKEN = "ha_token"
    }
}
