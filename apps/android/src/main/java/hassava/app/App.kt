package hassava.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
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
    when (state.screen) {
        Screen.SETTINGS -> SettingsScreen(state, viewModel)
        Screen.TALK -> TalkScreen(state, viewModel)
    }
}

@Composable
private fun SettingsScreen(state: UiState, viewModel: AppViewModel) {
    // SecureTextField is state-based in this Compose version; the field is
    // seeded from the stored token and read when saving.
    val tokenField = rememberTextFieldState(state.token)
    Scaffold { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(24.dp).fillMaxSize(),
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
        }
    }
}

@Composable
private fun TalkScreen(state: UiState, viewModel: AppViewModel) {
    val context = LocalContext.current
    // The system permission dialog; the user presses and holds again after granting.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    val busy = state.status == AssistStatus.LISTENING ||
        state.status == AssistStatus.PROCESSING ||
        state.status == AssistStatus.SPEAKING

    Scaffold { padding ->
        Column(
            modifier = Modifier.padding(padding).padding(24.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("hassava", style = MaterialTheme.typography.headlineSmall)
            Text("Status: ${state.status.name}")
            state.warning?.let { Text(it) }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.transcript?.let { Text("You: $it") }
            state.replyText?.let { Text("HA: $it") }
            Spacer(Modifier.weight(1f))
            // Cancel sits above the hold button: the button is anchored to the
            // bottom of the screen, so adding or removing Cancel here never
            // moves it out from under the user's finger mid-gesture.
            if (busy) {
                Button(
                    onClick = viewModel::cancel,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Cancel")
                }
            }
            // The hold button stays mounted while a run is active: swapping it
            // for another composable mid-gesture would cancel the pointer
            // input and release the microphone immediately.
            HoldToTalkButton(
                label = when (state.status) {
                    AssistStatus.LISTENING -> "Listening…"
                    AssistStatus.PROCESSING -> "Processing…"
                    AssistStatus.SPEAKING -> "Speaking…"
                    else -> "Hold to talk"
                },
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
            )
            TextButton(onClick = viewModel::showSettings) {
                Text("Settings")
            }
        }
    }
}

/** A press-and-hold button: [onPress] on finger down, [onRelease] on finger up.
 * The callbacks are read through [rememberUpdatedState] so an ongoing gesture
 * always uses the latest lambdas without restarting the pointer input. */
@Composable
private fun HoldToTalkButton(label: String, onPress: () -> Boolean, onRelease: () -> Unit) {
    val pressState by rememberUpdatedState(onPress)
    val releaseState by rememberUpdatedState(onRelease)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(80.dp)
            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    val started = pressState()
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        // Also on cancellation (for example the screen leaving
                        // composition): the microphone must not keep recording.
                        if (started) releaseState()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onPrimary)
    }
}
