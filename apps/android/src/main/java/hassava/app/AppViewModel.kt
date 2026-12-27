package hassava.app

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaConfig
import hassava.core.SecureStore
import hassava.vad.SileroVadDetector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    /**
     * True while a voice run is active in tap mode: the finger was released
     * before the hold threshold and the on-device VAD (issue #37) decides
     * when speech ends. A second tap cancels the run (issue #38).
     */
    val tapModeActive: Boolean = false,
)

/**
 * The main app screen (spec 06): settings, the chat thread and its runs.
 * Survives rotation as a [ViewModel]; the thread persists across
 * configuration changes. Process death clears the thread — session-only
 * means session-only.
 *
 * The HA connection is not owned here but shared process-wide through
 * [HaConnection] (issue #33, owner decision 2026-12-25): the main app and
 * the assistant sheet run through one connection, each with its own thread
 * behind its own [RunHost]. Every platform feature sits behind a core
 * interface and is injected, so the ViewModel unit tests run on the JVM with
 * fakes; [create] is the Android wiring.
 */
class AppViewModel(
    private val store: SecureStore,
    private val connection: HaConnection,
    audioInputFactory: () -> AudioInput,
    audioOutputFactory: () -> AudioOutput,
) : ViewModel() {

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** The session-only chat thread of this screen (spec 06). */
    private val chatThread = ChatThread()

    /** The run mechanics of this screen; the sheet has its own (issue #33). */
    private val runHost = RunHost(
        connection,
        chatThread,
        audioInputFactory,
        audioOutputFactory,
        viewModelScope,
    )

    init {
        connection.acquire()
        viewModelScope.launch {
            val url = store.get(ProfileKeys.URL)
            val token = store.get(ProfileKeys.TOKEN)
            _uiState.update { it.copy(url = url ?: "", token = token ?: "") }
            if (!url.isNullOrBlank() && !token.isNullOrBlank()) {
                try {
                    val config = HaConfig(url, token)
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
        // Mirror the shared connection state (spec 01 § State machine).
        viewModelScope.launch {
            connection.state.collect { state ->
                _uiState.update {
                    it.copy(
                        status = state.status,
                        error = state.error?.toString(),
                    )
                }
            }
        }
        // Mirror the waiting flag of this screen's runs (issue #30).
        viewModelScope.launch {
            runHost.waitingForConnection.collect { waiting ->
                _uiState.update { it.copy(waitingForConnection = waiting) }
            }
        }
        // Mirror the tap-mode flag of this screen's runs (issue #38).
        viewModelScope.launch {
            runHost.tapModeActive.collect { active ->
                _uiState.update { it.copy(tapModeActive = active) }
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
            store.putAll(mapOf(ProfileKeys.URL to url, ProfileKeys.TOKEN to token))
            // The shared connection picks up the new profile; every screen
            // observes the new client and starts a fresh thread (issue #33).
            connection.reconfigure(config)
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

    /** Hold-to-talk (spec 01); the run mechanics live in [RunHost]. */
    fun startTalking(): Boolean = runHost.startTalking()

    fun stopTalking() = runHost.stopTalking()

    /** The hold gesture crossed the threshold (issue #38); the run mechanics
     * live in [RunHost]. */
    fun onHoldThresholdCrossed() = runHost.onHoldThresholdCrossed()

    /** Typed input (spec 06); the run mechanics live in [RunHost]. */
    fun sendTyped(text: String): Boolean = runHost.sendTyped(text)

    /** The clear action (spec 06); the run mechanics live in [RunHost]. */
    fun clearThread() = runHost.clearThread()

    /** Cancel (spec 01, issue #30); the run mechanics live in [RunHost]. */
    fun cancel() = runHost.cancel()

    /**
     * Sends the committed HA profile to the paired watch over the data layer
     * (issue #46). Reads both values from the secure store, never from the
     * editable settings fields, so unsaved drafts cannot mix a new URL with
     * an old token. Returns a result message for the UI.
     */
    fun sendToWatch(context: Context, onResult: (String) -> Unit) {
        viewModelScope.launch {
            val result = try {
                val url = store.get(ProfileKeys.URL)
                val token = store.get(ProfileKeys.TOKEN)
                if (url.isNullOrBlank() || token.isNullOrBlank()) {
                    "Save the settings first."
                } else {
                    val sender = WearConfigSender(context)
                    sender.sendConfig(url, token)
                    "Sent to watch."
                }
            } catch (e: Exception) {
                "Send failed: ${e.message}"
            }
            onResult(result)
        }
    }

    override fun onCleared() {
        // Retract only this screen's own run, then close this screen's hold
        // on the shared connection; the last screen to close stops it
        // (issue #33).
        runHost.retractOwnRun()
        connection.release()
        super.onCleared()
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
                connection = HaConnections.process(context, store),
                // Wrap the platform microphone with the on-device VAD
                // (issue #37): it ends the run on silence in tap mode
                // (issue #38) and surfaces NoSpeechDetected after 5 s
                // without speech. Push-to-talk still stops it on release.
                audioInputFactory = {
                    VadAudioInput(AndroidAudioInput(context), SileroVadDetector(context))
                },
                audioOutputFactory = { AndroidAudioOutput() },
            )
        }
    }
}
