package hassava.app

import android.content.Context
import hassava.core.AssistStatus
import hassava.core.HaClient
import hassava.core.HaConfig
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
    context: Context,
    private val scope: CoroutineScope,
    private val store: SecureStore = AndroidSecureStore(context),
    private val transportFactory: () -> HaTransportFactory = { OkHttpHaTransportFactory() },
) {
    private val audioInput = AndroidAudioInput(context)
    private val audioOutput = AndroidAudioOutput()

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var client: HaClient? = null
    private var stateJob: Job? = null
    private var conversationId: String? = null

    init {
        scope.launch {
            val url = store.get(KEY_URL)
            val token = store.get(KEY_TOKEN)
            _uiState.update { it.copy(url = url ?: "", token = token ?: "") }
            if (!url.isNullOrBlank() && !token.isNullOrBlank()) {
                try {
                    startClient(HaConfig(url, token))
                    _uiState.update { it.copy(screen = Screen.TALK) }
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
            store.put(KEY_URL, url)
            store.put(KEY_TOKEN, token)
            startClient(config)
            _uiState.update {
                it.copy(
                    screen = Screen.TALK,
                    settingsError = null,
                    warning = config.insecureWarning,
                )
            }
        }
    }

    /**
     * Hold-to-talk: starts a voice run and returns true when one started.
     * [stopTalking] (button released) completes the audio flow, which sends
     * the end-of-speech byte; the run then continues to the spoken reply.
     */
    fun startTalking(): Boolean {
        val c = client ?: return false
        if (isBusy(_uiState.value.status)) return false
        // A stop left over from a previous run must not cut this run short.
        audioInput.clearPendingStops()
        scope.launch {
            c.runVoice(audioInput, audioOutput, conversationId).collect { event ->
                when (event) {
                    is PipelineEvent.RunStarted -> conversationId = event.conversationId
                    is PipelineEvent.ReplyReceived -> conversationId = event.conversationId
                    else -> Unit
                }
            }
        }
        return true
    }

    fun stopTalking() {
        audioInput.stop()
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

        fun isBusy(status: AssistStatus): Boolean =
            status == AssistStatus.LISTENING ||
                status == AssistStatus.PROCESSING ||
                status == AssistStatus.SPEAKING
    }
}
