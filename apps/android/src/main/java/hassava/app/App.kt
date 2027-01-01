package hassava.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import hassava.core.AssistStatus

@Composable
fun HassavaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = lightColorScheme(), content = content)
}

@Composable
fun App(viewModel: AppViewModel) {
    val state by viewModel.uiState.collectAsState()
    // The draft lives above the screen switch and is saveable, so it
    // survives rotation and a trip to the settings screen (spec 06).
    var typedText by rememberSaveable { mutableStateOf("") }
    when (state.screen) {
        Screen.SETTINGS -> SettingsScreen(state, viewModel)
        Screen.TALK -> TalkScreen(state, viewModel, typedText) { typedText = it }
    }
}

@Composable
private fun SettingsScreen(state: UiState, viewModel: AppViewModel) {
    // SecureTextField is state-based in this Compose version; the field is
    // seeded from the stored token and read when saving.
    val tokenField = rememberTextFieldState(state.token)
    Scaffold { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(24.dp).imePadding().fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Connect to Home Assistant", style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(
                value = state.url,
                onValueChange = viewModel::updateUrl,
                label = { Text("HA URL") },
                placeholder = { Text("homeassistant.local:8123") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            SecureTextField(
                state = tokenField,
                label = { Text("Long-lived access token") },
                modifier = Modifier.fillMaxWidth(),
            )
            state.settingsError?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            Text(
                "Early development: a long-lived token from your HA profile is kept in " +
                    "Android's encrypted storage. OAuth sign-in replaces it later (spec 01).",
            )
            Button(
                onClick = { viewModel.saveSettings(state.url, tokenField.text.toString()) },
                enabled = state.url.isNotBlank() && tokenField.text.isNotBlank(),
            ) {
                Text("Save and connect")
            }
            // Send the stored profile to the paired watch over the data layer
            // (issue #46). Reads from the committed profile in the secure
            // store, never from the editable fields (CodeRabbit review).
            var sendToWatchResult by rememberSaveable { mutableStateOf<String?>(null) }
            val context = LocalContext.current
            Button(
                onClick = {
                    viewModel.sendToWatch(context) { result ->
                        sendToWatchResult = result
                    }
                },
                enabled = state.url.isNotBlank() && state.token.isNotBlank(),
            ) {
                Text("Send to watch")
            }
            sendToWatchResult?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/**
 * Asks once, on Android 17 and later, for the local network permission the
 * app needs to reach a Home Assistant on the LAN (spec 01 § Connection).
 *
 * targetSdk 37 puts the app under local network protection: every connection
 * to a private address is dropped until this runtime permission is granted,
 * which the client reports as an unreachable HA. The connection retries with
 * backoff, so granting it later is enough; nothing has to be restarted.
 */
@Composable
private fun RequestLocalNetworkPermission() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_LOCAL_NETWORK,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }
}

@Composable
private fun TalkScreen(
    state: UiState,
    viewModel: AppViewModel,
    typedText: String,
    onTypedTextChange: (String) -> Unit,
) {
    val context = LocalContext.current
    // The system permission dialog; the user presses and holds again after granting.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    // The LAN permission this screen's connection depends on (Android 17).
    RequestLocalNetworkPermission()
    val busy = state.status == AssistStatus.LISTENING ||
        state.status == AssistStatus.PROCESSING ||
        state.status == AssistStatus.SPEAKING
    // A run accepted while the connection was down waits for it to recover
    // (issue #30); Cancel stays visible while one waits.
    val waiting = state.waitingForConnection
    // Send admission mirrors AppViewModel.sendTyped: refused while
    // disconnected, listening or processing, and while a run waits for the
    // connection (at most one waiting run); allowed while a reply plays,
    // where sending interrupts the playback (spec 01).
    val sendEnabled = typedText.isNotBlank() &&
        !waiting &&
        state.status != AssistStatus.DISCONNECTED &&
        state.status != AssistStatus.LISTENING &&
        state.status != AssistStatus.PROCESSING

    Scaffold { padding ->
        Column(modifier = Modifier.padding(padding).imePadding().fillMaxSize()) {
            // Top bar: title, clear and settings actions.
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("hassava", style = MaterialTheme.typography.headlineSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = viewModel::clearThread) {
                        Text("Clear")
                    }
                    TextButton(onClick = viewModel::showSettings) {
                        Text("Settings")
                    }
                }
            }
            state.warning?.let {
                Text(it, modifier = Modifier.padding(horizontal = 16.dp))
            }

            // The chat thread: one continuous session-only list (spec 06).
            ThreadList(
                thread = state.thread,
                onCancel = viewModel::cancel,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            )

            // Transient run status line (spec 06): Waiting for connection, Listening,
            // Processing, Speaking.
            if (waiting) {
                Text(
                    text = "Waiting for connection…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            } else if (busy) {
                Text(
                    text = statusText(state.status, state.status.name),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            state.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            // Cancel lives on the in-progress message bubbles themselves
            // (issue #30), not in a button down here: the hold button is
            // anchored to the bottom of the screen, so nothing down here may
            // move it out from under the user's finger mid-gesture.

            // Input bar (spec 06): text field with send action, then the
            // hold-to-talk button anchored at the very bottom. Both stay
            // mounted while a run is active so the hold button does not move
            // mid-gesture (the milestone 2 lesson).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = typedText,
                    onValueChange = onTypedTextChange,
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Type a message…") },
                    singleLine = true,
                )
                Button(
                    onClick = {
                        // Clear the draft only when the send was accepted,
                        // so a refused send never loses the typed text.
                        if (viewModel.sendTyped(typedText)) onTypedTextChange("")
                    },
                    enabled = sendEnabled,
                ) {
                    Text("Send")
                }
            }
            HoldToTalkButton(
                label = statusText(
                    state.status,
                    "Hold to talk",
                    state.tapModeActive,
                    state.waitingForConnection,
                ),
                onPress = {
                    if (ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        // Admission (idle, speaking-interrupt, disconnected)
                        // is decided in the ViewModel, which owns the run
                        // identity.
                        viewModel.startTalking()
                    } else {
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        false
                    }
                },
                onRelease = viewModel::stopTalking,
                onTapCancel = viewModel::cancel,
                onHoldThresholdCrossed = viewModel::onHoldThresholdCrossed,
                tapModeActive = state.tapModeActive,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}
