package hassava.wear

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import hassava.core.AssistStatus

/**
 * The watch app UI (issue #46): one minimal screen — hold-to-talk button,
 * status, transcript and reply text, cancel. No chat thread (spec 06 covers
 * phone, tablet and desktop; SPEC.md decides a separate Compose UI for
 * Wear OS).
 */
@Composable
fun WearApp(viewModel: WearViewModel) {
    val state by viewModel.uiState.collectAsState()
    MaterialTheme {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            if (!state.hasConfig) {
                NoConfigScreen()
            } else {
                TalkScreen(state, viewModel)
            }
        }
    }
}

@Composable
private fun NoConfigScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Open the phone app and send the HA settings to this watch.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.body2,
        )
    }
}

@Composable
private fun TalkScreen(state: WearUiState, viewModel: WearViewModel) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    val busy = state.status == AssistStatus.LISTENING ||
        state.status == AssistStatus.PROCESSING ||
        state.status == AssistStatus.SPEAKING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "hassava",
            style = MaterialTheme.typography.title3,
        )

        state.warning?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.secondary,
            )
        }

        // Status line
        val statusLabel = when {
            state.waitingForConnection -> "Waiting for connection…"
            state.status == AssistStatus.LISTENING -> "Listening…"
            state.status == AssistStatus.PROCESSING -> "Processing…"
            state.status == AssistStatus.SPEAKING -> "Speaking…"
            state.status == AssistStatus.ERROR -> "Error"
            state.status == AssistStatus.DISCONNECTED -> "Disconnected"
            else -> "Hold to talk"
        }
        Text(
            text = statusLabel,
            style = MaterialTheme.typography.caption1,
            color = if (state.status == AssistStatus.ERROR) {
                MaterialTheme.colors.error
            } else {
                MaterialTheme.colors.onBackground
            },
        )

        // Transcript
        state.transcript?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.body2,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Reply text
        state.replyText?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.body2,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Error
        state.error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.caption2,
                color = MaterialTheme.colors.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Hold-to-talk button
        HoldToTalkButton(
            label = if (busy) "Release to send" else "Hold to talk",
            onPress = {
                if (ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    viewModel.startTalking()
                } else {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    false
                }
            },
            onRelease = viewModel::stopTalking,
            modifier = Modifier.fillMaxWidth(),
        )

        // Cancel button (visible while a run is active)
        if (busy || state.waitingForConnection) {
            Button(
                onClick = viewModel::cancel,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.secondaryButtonColors(),
            ) {
                Text("Cancel")
            }
        }

        // Device assistant hint (issue #48): explains the role and opens the
        // system's voice input settings so the user can pick hassava.
        Button(
            onClick = {
                try {
                    context.startActivity(
                        Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (_: ActivityNotFoundException) {
                    // Wear OS may not expose this settings screen; D5 on the
                    // real watch records which intent works (spec 00).
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.secondaryButtonColors(),
        ) {
            Text("Set as device assistant")
        }
    }
}

/**
 * A hold-to-talk button for Wear OS (issue #46). Finger down starts a voice
 * run; finger up stops the audio input (push-to-talk, no VAD in this issue).
 * No tap-mode: hold-to-talk ends on release; Silero VAD (#37) belongs to #49.
 *
 * Built on a plain [Box], not a Wear Compose [Button]: the Button's internal
 * clickable consumes the pointer-down in the Main pass before an outer
 * pointerInput sees it, so [awaitFirstDown] (which waits for an unconsumed
 * down) never returns and the press is dead — found on the Pixel Watch 5,
 * where the button rendered but no press ever reached the app. The phone
 * app's HoldToTalkButton uses the same Box pattern for this reason. The
 * Cancel button keeps using a Wear [Button]: its own onClick works fine.
 */
@Composable
private fun HoldToTalkButton(
    label: String,
    onPress: () -> Boolean,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pressState by rememberUpdatedState(onPress)
    val releaseState by rememberUpdatedState(onRelease)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .background(MaterialTheme.colors.primary, RoundedCornerShape(32.dp))
            .semantics {
                role = Role.Button
                contentDescription = label
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    val started = pressState()
                    if (!started) return@awaitEachGesture
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        releaseState()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = MaterialTheme.colors.onPrimary,
            style = MaterialTheme.typography.title3,
        )
    }
}
