package hassava.app

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import hassava.core.AssistStatus
import hassava.core.AudioInput
import hassava.core.AudioOutput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state of the assistant sheet (issue #33, spec 06 § Assistant sheet). */
data class AssistantUiState(
    /** False when the shared connection has no client: no valid HA profile is stored. */
    val configured: Boolean = false,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val thread: List<ThreadItem> = emptyList(),
    val error: String? = null,
    val waitingForConnection: Boolean = false,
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

    init {
        connection.acquire()
        // Configured means: the shared connection has a client, so a valid
        // HA URL and token are stored (issue #33). Deriving it from the
        // connection keeps the flag correct when settings are saved while
        // the sheet is open.
        viewModelScope.launch {
            connection.client.collect { c ->
                _uiState.update { it.copy(configured = c != null) }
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
    }

    /** Hold-to-talk (spec 01); the run mechanics live in [RunHost]. */
    fun startTalking(): Boolean = runHost.startTalking()

    fun stopTalking() = runHost.stopTalking()

    /** Cancel (spec 01, issue #30); the run mechanics live in [RunHost]. */
    fun cancel() = runHost.cancel()

    override fun onCleared() {
        // Retract only this session's own run, then close this session's hold
        // on the shared connection (issue #33).
        runHost.retractOwnRun()
        connection.release()
        super.onCleared()
    }

    companion object {
        /** Android wiring, mirroring [AppViewModel.create]. */
        fun create(context: Context): AssistantViewModel {
            val store = AndroidSecureStore(context)
            return AssistantViewModel(
                connection = HaConnections.process(context, store),
                audioInputFactory = { AndroidAudioInput(context) },
                audioOutputFactory = { AndroidAudioOutput() },
            )
        }
    }
}
