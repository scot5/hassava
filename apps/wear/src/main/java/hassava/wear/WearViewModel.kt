package hassava.wear

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaConfig
import hassava.core.HaException
import hassava.core.PipelineEvent
import hassava.core.SecureStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state of the watch app (issue #46: minimal single screen). */
data class WearUiState(
    val hasConfig: Boolean = false,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val transcript: String? = null,
    val replyText: String? = null,
    val error: String? = null,
    val warning: String? = null,
    val waitingForConnection: Boolean = false,
)

/**
 * The watch app screen (issue #46): hold-to-talk, status, transcript and
 * reply text, cancel. No chat thread and no typed input — spec 06 covers
 * phone, tablet and desktop; the watch gets a separate minimal Compose UI.
 *
 * No on-device VAD in this issue: hold-to-talk ends on release; Silero VAD
 * (#37) belongs to #49 (raise to talk).
 *
 * The HA connection is shared process-wide through [WearHaConnection].
 * The connection is bound to screen visibility, not to this ViewModel's
 * lifetime: the activity calls [onScreenStart] and [onScreenStop] from its
 * own onStart/onStop (CodeRabbit review, PR #51; spec 01 § Connection:
 * connect on demand while the app is visible). Every platform feature sits
 * behind a core interface and is injected, so the ViewModel unit tests run
 * on the JVM with fakes; [create] is the Android wiring.
 */
class WearViewModel(
    private val store: SecureStore,
    private val connection: WearHaConnection,
    private val audioInputFactory: () -> AudioInput,
    private val audioOutputFactory: () -> AudioOutput,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WearUiState())
    val uiState: StateFlow<WearUiState> = _uiState.asStateFlow()

    /** This screen's owner token for run retraction (issue #33 pattern). */
    private val runOwner = Any()

    /** The microphone of the currently active voice run, or null. */
    private var currentInput: AudioInput? = null

    /** Collector of the active voice run. */
    private var voiceRunJob: Job? = null

    /** Token of the run waiting for the connection, or null. */
    private var waitingRunToken: Any? = null

    init {
        refreshConfig()
        // Mirror the shared connection state (spec 01 § State machine).
        viewModelScope.launch {
            connection.state.collect { state ->
                _uiState.update {
                    it.copy(
                        status = state.status,
                        transcript = state.transcript,
                        replyText = state.replyText,
                        error = state.error?.toString(),
                    )
                }
                // A run that reaches an active state has registered with the
                // core; it no longer waits for the connection.
                if (state.status == AssistStatus.LISTENING ||
                    state.status == AssistStatus.PROCESSING ||
                    state.status == AssistStatus.SPEAKING
                ) {
                    clearWaiting()
                }
            }
        }
        // A new client means the profile changed (for example a config push
        // from the phone): refresh the UI state so the screen shows the talk
        // controls and the current warning (CodeRabbit review, PR #51).
        viewModelScope.launch {
            var previous: hassava.core.HaClient? = null
            connection.client.collect { c ->
                if (c !== previous) {
                    previous = c
                    refreshConfig()
                }
            }
        }
    }

    /**
     * Called from the activity's onStart: acquires the shared connection and
     * refreshes the config state (CodeRabbit review, PR #51: bind connection
     * ownership to screen visibility, not ViewModel lifetime).
     */
    fun onScreenStart() {
        connection.acquire()
        refreshConfig()
    }

    /**
     * Called from the activity's onStop: cancels this screen's run and
     * releases the shared connection (spec 01 § Connection: connect on
     * demand while the app is visible).
     */
    fun onScreenStop() {
        cancel()
        connection.release()
    }

    /** Re-reads the stored profile and updates hasConfig and warning. */
    private fun refreshConfig() {
        viewModelScope.launch {
            val url = store.get(ProfileKeys.URL)
            val token = store.get(ProfileKeys.TOKEN)
            val hasConfig = !url.isNullOrBlank() && !token.isNullOrBlank()
            var warning: String? = null
            if (hasConfig && url != null && token != null) {
                try {
                    warning = HaConfig(url, token).insecureWarning
                } catch (e: IllegalArgumentException) {
                    _uiState.update { it.copy(error = e.message) }
                }
            }
            _uiState.update { it.copy(hasConfig = hasConfig, warning = warning) }
        }
    }

    /**
     * Hold-to-talk: starts a voice run and returns true when one started.
     * [stopTalking] (button released) completes the audio flow; the run then
     * continues to the spoken reply. Pressing while a reply plays interrupts
     * it (spec 01); pressing while disconnected or while another run is
     * active is refused.
     */
    fun startTalking(): Boolean {
        val c = connection.currentClient() ?: return false
        val status = connection.state.value.status
        when (status) {
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return false
            else -> Unit
        }
        if (currentInput != null && status != AssistStatus.SPEAKING) return false
        val token = Any()
        if (status == AssistStatus.ERROR) {
            waitingRunToken = token
            _uiState.update { it.copy(waitingForConnection = true) }
        }
        val input = audioInputFactory()
        currentInput = input
        voiceRunJob = viewModelScope.launch {
            try {
                c.runVoice(input, audioOutputFactory(), null, owner = runOwner)
                    .collect { event -> handleRunEvent(event) }
            } catch (e: HaException) {
                _uiState.update { it.copy(error = e.error.toString()) }
            } finally {
                input.stop()
                if (currentInput === input) currentInput = null
                if (waitingRunToken === token) clearWaiting()
            }
        }
        return true
    }

    /** Push-to-talk release: stop the audio input (spec 01). */
    fun stopTalking() {
        currentInput?.stop()
    }

    /** Cancel (spec 01): works from every active state. */
    fun cancel() {
        voiceRunJob?.cancel()
        voiceRunJob = null
        currentInput?.stop()
        currentInput = null
        clearWaiting()
        connection.currentClient()?.cancelActiveRun(runOwner)
    }

    private fun handleRunEvent(event: PipelineEvent) {
        when (event) {
            is PipelineEvent.TranscriptReceived ->
                _uiState.update { it.copy(transcript = event.text) }
            is PipelineEvent.ReplyReceived ->
                _uiState.update { it.copy(replyText = event.text) }
            is PipelineEvent.Failed ->
                _uiState.update { it.copy(error = event.message) }
            is PipelineEvent.ConnectionLost ->
                _uiState.update { it.copy(error = "Connection to Home Assistant lost") }
            else -> Unit
        }
    }

    private fun clearWaiting() {
        waitingRunToken = null
        _uiState.update { it.copy(waitingForConnection = false) }
    }

    override fun onCleared() {
        cancel()
        super.onCleared()
    }

    companion object {
        /** Android wiring: platform features behind core interfaces. */
        fun create(context: Context): WearViewModel {
            val store = WearSecureStore(context)
            return WearViewModel(
                store = store,
                connection = WearHaConnections.process(context, store),
                audioInputFactory = { WearAudioInput(context) },
                audioOutputFactory = { WearAudioOutput() },
            )
        }
    }
}
