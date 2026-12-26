package hassava.app

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaConfig
import hassava.core.SecureStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state of the assistant sheet (issue #33, spec 06 § Assistant sheet). */
data class AssistantUiState(
    /** False when the shared connection has no client: no valid HA profile is stored. */
    val configured: Boolean = false,
    /** Cleartext-transport warning of the saved profile (spec 01: ws:// is
     * allowed only for local addresses, with a warning), null when the
     * profile is missing, invalid or encrypted. */
    val warning: String? = null,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val thread: List<ThreadItem> = emptyList(),
    val error: String? = null,
    val waitingForConnection: Boolean = false,
    /** True while a voice run is active in tap mode (issue #38). */
    val tapModeActive: Boolean = false,
)

/**
 * The assistant sheet screen (issue #33): the chat thread and hold-to-talk of
 * one assistant session, without settings, clear or typed input. Its thread
 * is session-only and separate from the main app's thread (owner decision
 * 2026-12-25); both screens run through the one shared [HaConnection].
 *
 * Every platform feature sits behind a core interface and is injected, so
 * the ViewModel unit tests run on the JVM with fakes; [create] is the
 * Android wiring.
 */
class AssistantViewModel(
    private val store: SecureStore,
    private val connection: HaConnection,
    audioInputFactory: () -> AudioInput,
    audioOutputFactory: () -> AudioOutput,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AssistantUiState())
    val uiState: StateFlow<AssistantUiState> = _uiState.asStateFlow()

    /** The session-only thread of this sheet session (spec 06). */
    private val chatThread = ChatThread()

    /** The run mechanics of this screen; the main app has its own (issue #33). */
    private val runHost = RunHost(
        connection,
        chatThread,
        audioInputFactory,
        audioOutputFactory,
        viewModelScope,
    )

    /** True while this session holds the shared connection (spec 06). */
    private var connectionHeld = false

    init {
        onShown()
        // Configured means: the shared connection has a client, so a valid
        // HA URL and token are stored (issue #33). Deriving it from the
        // connection keeps the flag correct when settings are saved while
        // the sheet is open; the same read picks up the transport warning.
        viewModelScope.launch {
            connection.client.collect { c ->
                val warning = if (c != null) loadWarning() else null
                _uiState.update { it.copy(configured = c != null, warning = warning) }
            }
        }
        viewModelScope.launch {
            chatThread.items.collect { items ->
                _uiState.update { it.copy(thread = items) }
            }
        }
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
        viewModelScope.launch {
            runHost.waitingForConnection.collect { waiting ->
                _uiState.update { it.copy(waitingForConnection = waiting) }
            }
        }
        viewModelScope.launch {
            runHost.tapModeActive.collect { active ->
                _uiState.update { it.copy(tapModeActive = active) }
            }
        }
    }

    /** Hold-to-talk (spec 01); the run mechanics live in [RunHost]. */
    fun startTalking(): Boolean = runHost.startTalking()

    fun stopTalking() = runHost.stopTalking()

    /** The hold gesture crossed the threshold (issue #38); the run mechanics
     * live in [RunHost]. */
    fun onHoldThresholdCrossed() = runHost.onHoldThresholdCrossed()

    /** Cancel (spec 01, issue #30); the run mechanics live in [RunHost]. */
    fun cancel() = runHost.cancel()

    /**
     * The session shows the sheet: hold the shared connection (spec 06 §
     * Assistant sheet). Idempotent, so the init call and the session's
     * onShow do not double-count the hold.
     */
    fun onShown() {
        if (connectionHeld) return
        connectionHeld = true
        connection.acquire()
    }

    /**
     * The session hides the sheet. Hiding counts as closing (spec 06, owner
     * decision 2026-12-25): retract this session's own run, delete the
     * session thread and release the hold on the shared connection, so a
     * hidden session never dispatches a command and the next invocation
     * starts a fresh thread.
     */
    fun onHidden() {
        runHost.retractOwnRun()
        runHost.resetThread()
        if (!connectionHeld) return
        connectionHeld = false
        connection.release()
    }

    override fun onCleared() {
        // Backstop for a session destroyed without onHide (issue #33).
        onHidden()
        super.onCleared()
    }

    /** The cleartext-transport warning of the saved profile (spec 01), null
     * when the profile is missing, invalid or encrypted. */
    private suspend fun loadWarning(): String? {
        val url = store.get(ProfileKeys.URL)
        val token = store.get(ProfileKeys.TOKEN)
        if (url.isNullOrBlank() || token.isNullOrBlank()) return null
        return try {
            HaConfig(url, token).insecureWarning
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    companion object {
        /** Android wiring, mirroring [AppViewModel.create]. */
        fun create(context: Context): AssistantViewModel {
            val store = AndroidSecureStore(context)
            return AssistantViewModel(
                store = store,
                connection = HaConnections.process(context, store),
                audioInputFactory = {
                    VadAudioInput(AndroidAudioInput(context), SileroVadDetector(context))
                },
                audioOutputFactory = { AndroidAudioOutput() },
            )
        }
    }
}
