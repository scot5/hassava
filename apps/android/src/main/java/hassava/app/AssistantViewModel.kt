package hassava.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import hassava.core.HaConfig
import hassava.core.SecureStore
import hassava.vad.SileroVadDetector
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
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
 * one assistant session, without settings, clear or typed input. Since issue
 * #35 the session also starts listening immediately when the system assistant
 * gesture invokes it ([onInvocation]). Its thread is session-only and separate
 * from the main app's thread (owner decision 2026-12-25); both screens run
 * through the one shared [HaConnection].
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
    /** True when the microphone permission is granted; injected so the
    * unit tests run on the JVM with fakes (issue #35). */
    private val micPermissionGranted: () -> Boolean,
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

    /**
     * The pending auto-listen of the current invocation (issue #35), or null
     * when no invocation waits for the connection. Cancelled on hide, so a
     * hidden session never starts a run when the connection recovers.
     */
    private var autoListenJob: Job? = null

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
     * The system assistant gesture invoked the sheet (issue #35, spec 06 §
     * Assistant sheet): hold the shared connection like [onShown], then
     * start a voice run right away instead of waiting for the talk button.
     * The run starts in tap mode (issue #38), so the on-device VAD
     * (issue #37) ends speech on silence and a second tap on the button
     * cancels; Cancel stays reachable in every active state (spec 01 §
     * State machine).
     *
     * Auto-listen is skipped when no valid HA profile is stored or the
     * microphone permission is missing — the sheet shows its warning and
     * the button keeps its permission hint. On a cold start the client is
     * still connecting (status DISCONNECTED), so the run starts once the
     * connection leaves DISCONNECTED: authenticated (IDLE) or failed
     * (ERROR, where the run waits for the connection like a button press
     * does, issue #30). One attempt only: while any run is active or a reply
     * plays (spec 01: one run at a time) admission refuses and the user talks
     * via the button; an explicit press still interrupts a playing reply.
     */
    fun onInvocation() {
        onShown()
        autoListenJob?.cancel()
        autoListenJob = viewModelScope.launch {
            if (!hasValidProfile()) return@launch
            if (!micPermissionGranted()) return@launch
            connection.state.first { it.status != AssistStatus.DISCONNECTED }
            // No interrupt: an invocation never cuts off another screen's
            // reply (spec 06, CodeRabbit review of PR #44).
            runHost.startTalking(allowInterrupt = false)
        }
    }

    /**
     * The session hides the sheet. Hiding counts as closing (spec 06, owner
     * decision 2026-12-25): retract this session's own run, delete the
     * session thread and release the hold on the shared connection, so a
     * hidden session never dispatches a command and the next invocation
     * starts a fresh thread.
     */
    fun onHidden() {
        // A hidden session never starts a run when the connection recovers
        // (issue #35).
        autoListenJob?.cancel()
        autoListenJob = null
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

    /** True when a valid HA URL and token are stored (issue #35): the same
     * check [HaConnection] does before it starts a client, so auto-listen
     * never waits for a connection that cannot come up. */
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
                micPermissionGranted = {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                },
            )
        }
    }
}
