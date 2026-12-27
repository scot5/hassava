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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state of the watch assistant session (issue #48). */
data class WearAssistantUiState(
    val hasConfig: Boolean = false,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val transcript: String? = null,
    val replyText: String? = null,
    val error: String? = null,
    val warning: String? = null,
    val waitingForConnection: Boolean = false,
)

/**
 * The watch assistant session screen (issue #48): full-screen on invocation,
 * starts listening immediately (like the phone since #35), with cancel
 * reachable in every active state (spec 01 § State machine). No chat thread
 * and no typed input — the watch gets a separate minimal Compose UI (SPEC.md).
 *
 * The HA connection is shared process-wide through [WearHaConnection], the
 * same instance the main screen uses (spec 01: one connection, one login).
 * The session holds its own owner token for run retraction, so it never
 * cancels the main screen's run (issue #33 pattern, spec 01 § State machine).
 *
 * Every platform feature sits behind a core interface and is injected, so
 * the ViewModel unit tests run on the JVM with fakes; [create] is the
 * Android wiring.
 */
class WearAssistantViewModel(
    private val store: SecureStore,
    private val connection: WearHaConnection,
    private val audioInputFactory: () -> AudioInput,
    private val audioOutputFactory: () -> AudioOutput,
    /** True when the microphone permission is granted; injected so the
     * unit tests run on the JVM with fakes. */
    private val micPermissionGranted: () -> Boolean,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WearAssistantUiState())
    val uiState: StateFlow<WearAssistantUiState> = _uiState.asStateFlow()

    /** This session's owner token for run retraction (issue #33 pattern). */
    private val runOwner = Any()

    /** The microphone of the currently active voice run, or null. */
    private var currentInput: AudioInput? = null

    /** Collector of the active voice run. */
    private var voiceRunJob: Job? = null

    /** Token of the run waiting for the connection, or null. */
    private var waitingRunToken: Any? = null

    /** True while this session holds the shared connection. */
    private var connectionHeld = false

    /**
     * The pending auto-listen of the current invocation, or null when no
     * invocation waits for the connection. Cancelled on hide, so a hidden
     * session never starts a run when the connection recovers.
     */
    private var autoListenJob: Job? = null

    init {
        refreshConfig()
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
                if (state.status == AssistStatus.LISTENING ||
                    state.status == AssistStatus.PROCESSING ||
                    state.status == AssistStatus.SPEAKING
                ) {
                    clearWaiting()
                }
            }
        }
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

    /** Hold the shared connection while the session is shown. Idempotent. */
    fun onShown() {
        if (connectionHeld) return
        connectionHeld = true
        connection.acquire()
        refreshConfig()
    }

    /**
     * The system assistant gesture invoked the session (issue #48): hold the
     * shared connection, then start a voice run right away instead of waiting
     * for a button press. Auto-listen is skipped when no valid HA profile is
     * stored or the microphone permission is missing. On a cold start the run
     * starts once the connection leaves DISCONNECTED. One attempt only: while
     * any run is active or a reply plays, admission refuses and the user
     * talks via the main app (spec 01: one run at a time).
     */
    fun onInvocation() {
        onShown()
        autoListenJob?.cancel()
        autoListenJob = viewModelScope.launch {
            if (!hasValidProfile()) return@launch
            if (!micPermissionGranted()) return@launch
            connection.state.first { it.status != AssistStatus.DISCONNECTED }
            startTalking(allowInterrupt = false)
        }
    }

    /**
     * The session hides. Hiding counts as closing: retract this session's own
     * run and release the hold on the shared connection, so a hidden session
     * never dispatches a command and the next invocation starts fresh.
     */
    fun onHidden() {
        autoListenJob?.cancel()
        autoListenJob = null
        cancel()
        if (!connectionHeld) return
        connectionHeld = false
        connection.release()
    }

    /**
     * Starts a voice run and returns true when one started. [allowInterrupt]
     * is false for auto-listen on invocation (never cuts off another screen's
     * reply) and true for an explicit action.
     */
    fun startTalking(allowInterrupt: Boolean = true): Boolean {
        val c = connection.currentClient() ?: return false
        val status = connection.state.value.status
        when (status) {
            AssistStatus.DISCONNECTED,
            AssistStatus.LISTENING,
            AssistStatus.PROCESSING,
            -> return false
            else -> Unit
        }
        if (!allowInterrupt && status == AssistStatus.SPEAKING) return false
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

    /** Stop the audio input (end of speech). */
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

    /** True when a valid HA URL and token are stored. */
    private suspend fun hasValidProfile(): Boolean {
        val url = store.get(ProfileKeys.URL)
        val token = store.get(ProfileKeys.TOKEN)
        if (url.isNullOrBlank() || token.isNullOrBlank()) return false
        return try {
            HaConfig(url, token)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    override fun onCleared() {
        onHidden()
        super.onCleared()
    }

    companion object {
        /** Android wiring: platform features behind core interfaces. */
        fun create(context: Context): WearAssistantViewModel {
            val store = WearSecureStore(context)
            return WearAssistantViewModel(
                store = store,
                connection = WearHaConnections.process(context, store),
                audioInputFactory = { WearAudioInput(context) },
                audioOutputFactory = { WearAudioOutput() },
                micPermissionGranted = {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.RECORD_AUDIO,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                },
            )
        }
    }
}
