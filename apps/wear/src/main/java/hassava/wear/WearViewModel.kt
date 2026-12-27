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

/** UI state of the watch app (issue #46: minimal single screen). */
data class WearUiState(
    val hasConfig: Boolean = false,
    val status: AssistStatus = AssistStatus.DISCONNECTED,
    val transcript: String? = null,
    val replyText: String? = null,
    val error: String? = null,
    val warning: String? = null,
    val waitingForConnection: Boolean = false,
    /** Raise to talk (issue #49): the toggle is shown when the control is
     * wired; enabled mirrors the stored setting, including the automatic
     * battery cutoff. */
    val raiseToTalkAvailable: Boolean = false,
    val raiseToTalkEnabled: Boolean = false,
    /** True while an assistant invocation waits for the connection before
     * auto-listening (CodeRabbit review, PR #52: the wait must be visible
     * and cancellable). */
    val autoListenPending: Boolean = false,
    /** True while a raise-to-talk session is active (the service owns the
     * microphone or a run): the Cancel button shows and cancels it, and
     * the stop tap ends its capture (spec 01 § Later: raise to talk §
     * Rules: cancelling is one tap; CodeRabbit review, PR #56). */
    val raiseSessionActive: Boolean = false,
)

/**
 * The watch app screen (issue #46): tap-to-talk toggle, status, transcript
 * and reply text, cancel. No chat thread and no typed input — spec 06 covers
 * phone, tablet and desktop; the watch gets a separate minimal Compose UI.
 *
 * Tap-to-toggle (owner decision 2026-12-27, issue #48): a tap starts
 * listening, a second tap stops and sends the audio. Hold-to-talk felt
 * awkward on the watch; the second tap stays the end-of-speech signal (the
 * on-device VAD of issue #49 serves raise to talk, not tap mode). The
 * assistant invocation (ASSIST intent) starts listening immediately — the
 * first tap is already done. The button sends an explicit start or stop
 * decided from the rendered state, not a toggle re-decided from the live
 * connection state, so a tap meant to stop a run that already ended cannot
 * start a new recording (CodeRabbit review, PR #52).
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
    /** True when the microphone permission is granted; injected so the
     * unit tests run on the JVM with fakes (issue #48). */
    private val micPermissionGranted: () -> Boolean = { true },
    /** Raise to talk (issue #49); null in tests that do not cover it. */
    private val raiseToTalk: RaiseToTalkControl? = null,
    /** True when the user picked hassava as the device assistant; injected
     * so the unit tests run on the JVM with fakes (CodeRabbit review,
     * PR #52: an ASSIST intent is only honoured while the app holds the
     * assistant role). */
    private val assistantRoleHeld: () -> Boolean = { true },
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

    /**
     * The pending auto-listen of the current assistant invocation (issue
     * #48), or null when no invocation waits for the connection. Cancelled
     * by [cancel] (screen stop or the Cancel button), so a hidden app never
     * starts a run when the connection recovers and the user can withdraw
     * the queued invocation (CodeRabbit review, PR #52).
     */
    private var autoListenJob: Job? = null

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
        // Raise to talk (issue #49): mirror the stored setting, so the
        // automatic battery cutoff shows up in the toggle too.
        raiseToTalk?.let { control ->
            _uiState.update { it.copy(raiseToTalkAvailable = true) }
            viewModelScope.launch {
                control.enabled.collect { on ->
                    _uiState.update { it.copy(raiseToTalkEnabled = on) }
                }
            }
        }
        // A raise session started while the app was closed is still
        // visible and cancellable from this screen (spec 01 § Later:
        // raise to talk § Rules: cancelling is one tap).
        viewModelScope.launch {
            ActiveRaiseSession.active.collect { active ->
                _uiState.update { it.copy(raiseSessionActive = active) }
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
     * pending auto-listen, and releases the shared connection (spec 01 §
     * Connection: connect on demand while the app is visible).
     */
    fun onScreenStop() {
        // A hidden app never starts a run when the connection recovers
        // (issue #48, mirrors the phone's issue #35).
        cancel()
        connection.release()
    }

    /**
     * The system assistant gesture invoked the app (issue #48): the activity
     * was launched through the ASSIST intent (long-press of the hardware
     * button, once the user picks hassava as the device assistant). Start a
     * voice run right away instead of waiting for a button tap, like the
     * phone since #35. The user speaks and taps the button to stop and send
     * (tap-to-toggle, owner decision 2026-12-27).
     *
     * Auto-listen is skipped when no valid HA profile is stored, the
     * microphone permission is missing, or the app does not hold the
     * device-assistant role (CodeRabbit review, PR #52: any app can fire
     * an explicit ASSIST intent at the exported activity, so the intent
     * is only honoured while the user picked hassava as the assistant;
     * verifying the sender is the system is tracked in a follow-up
     * issue). On a cold start the run starts once the connection leaves
     * DISCONNECTED; the wait shows in the UI and Cancel withdraws it.
     * One attempt only: while any run is active or a reply plays,
     * admission refuses and the user talks via the button (spec 01: one
     * run at a time).
     */
    fun onAssistantInvocation() {
        autoListenJob?.cancel()
        autoListenJob = viewModelScope.launch {
            if (!assistantRoleHeld()) return@launch
            if (!hasValidProfile()) return@launch
            if (!micPermissionGranted()) return@launch
            if (connection.state.value.status == AssistStatus.DISCONNECTED) {
                _uiState.update { it.copy(autoListenPending = true) }
            }
            try {
                connection.state.first { it.status != AssistStatus.DISCONNECTED }
                // No interrupt: an invocation never cuts off a playing reply
                // (spec 06, CodeRabbit review of PR #44). An explicit button
                // press still interrupts.
                startTalking(allowInterrupt = false)
            } finally {
                _uiState.update { it.copy(autoListenPending = false) }
            }
        }
    }

    /** True when a valid HA URL and token are stored (issue #48). */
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
     * Starts a voice run and returns true when one started. [stopTalking]
     * (the second tap) completes the audio flow; the run then continues to
     * the spoken reply. Starting while a reply plays interrupts it
     * (spec 01); starting while disconnected or while another run is active
     * is refused.
     *
     * [allowInterrupt] is false for auto-listen on assistant invocation
     * (issue #48: never cuts off a playing reply) and true for an explicit
     * button tap.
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

    /** Second tap: stop the audio input, sending the speech (spec 01).
     * When this screen has no input of its own, a raise session owns the
     * displayed run and the tap ends its capture so the run completes
     * with the audio captured so far (CodeRabbit review, PR #56). */
    fun stopTalking() {
        val input = currentInput
        if (input != null) {
            input.stop()
        } else {
            ActiveRaiseSession.stopCapture()
        }
    }

    /** Cancel (spec 01): works from every active state, and withdraws a
     * pending auto-listen (CodeRabbit review, PR #52). Cancels this
     * screen's run; a raise-to-talk session started while the app was
     * closed keeps running (it is not this screen's run). */
    fun cancel() {
        autoListenJob?.cancel()
        autoListenJob = null
        voiceRunJob?.cancel()
        voiceRunJob = null
        currentInput?.stop()
        currentInput = null
        clearWaiting()
        _uiState.update { it.copy(autoListenPending = false) }
        connection.currentClient()?.cancelActiveRun(runOwner)
    }

    /**
     * The Cancel button: cancels this screen's run and any active
     * raise-to-talk session (issue #49, spec 01 § Later: raise to talk §
     * Rules: cancelling is one tap). [onScreenStop] keeps calling [cancel]
     * only, so closing the app does not kill a raise session.
     */
    fun cancelEverything() {
        cancel()
        ActiveRaiseSession.cancel()
    }

    /** Raise to talk toggle (issue #49). The UI asks for the microphone
     * and notification permissions before enabling. */
    fun setRaiseToTalkEnabled(on: Boolean) {
        raiseToTalk?.setEnabled(on)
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
                micPermissionGranted = {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context,
                        android.Manifest.permission.RECORD_AUDIO,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                },
                raiseToTalk = AndroidRaiseToTalkControl(context),
                assistantRoleHeld = {
                    val roleManager =
                        context.getSystemService(android.app.role.RoleManager::class.java)
                    roleManager.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
                },
            )
        }
    }
}
