package hassava.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import hassava.core.AssistStatus

/**
 * The watch app UI (issue #46): one minimal screen — tap-to-talk toggle
 * button, status, transcript and reply text, cancel. No chat thread
 * (spec 06 covers phone, tablet and desktop; SPEC.md decides a separate
 * Compose UI for Wear OS).
 *
 * Tap-to-toggle (issue #48, owner decision 2026-12-27): a tap starts
 * listening, a second tap stops and sends. Hold-to-talk felt awkward on
 * the watch. The second tap stays the end-of-speech signal; on-device VAD
 * arrived with raise to talk (issue #49) but does not change tap mode.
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

/**
 * Asks once, on Android 17 and later, for the local network permission the
 * watch needs to reach a Home Assistant on the LAN (spec 01 § Connection).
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
private fun TalkScreen(state: WearUiState, viewModel: WearViewModel) {
    val context = LocalContext.current
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }
    // Raise to talk (issue #49): enabling needs the microphone permission
    // and, on Android 13+, the notification permission for the foreground
    // service's notification.
    val raisePermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        // An explicit microphone grant is required: all{} is true for an
        // empty map, so a cancelled request must not enable the feature
        // (CodeRabbit review, PR #56).
        if (granted[Manifest.permission.RECORD_AUDIO] == true && granted.all { it.value }) {
            viewModel.setRaiseToTalkEnabled(true)
        }
    }
    val listening = state.status == AssistStatus.LISTENING
    // The LAN permission this screen's connection depends on (Android 17).
    RequestLocalNetworkPermission()
    val busy = listening ||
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
            state.waitingForConnection || state.autoListenPending -> "Waiting for connection…"
            state.status == AssistStatus.LISTENING -> "Listening…"
            state.status == AssistStatus.PROCESSING -> "Processing…"
            state.status == AssistStatus.SPEAKING -> "Speaking…"
            state.status == AssistStatus.ERROR -> "Error"
            state.status == AssistStatus.DISCONNECTED -> "Disconnected"
            else -> "Tap to talk"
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

        // Tap-to-toggle talk button (issue #48, owner decision 2026-12-27):
        // a tap starts listening, a second tap stops and sends. Replaces the
        // hold-to-talk button of issue #46 — holding felt awkward on the
        // watch. The second tap stays the end-of-speech signal; on-device
        // VAD (issue #49) serves raise to talk, not tap mode. The tap sends
        // an explicit start or stop decided from this rendered state, so a
        // tap meant to stop a run that already ended cannot start a new
        // recording (CodeRabbit review, PR #52).
        val waiting = state.waitingForConnection || state.autoListenPending
        val talkLabel = when {
            listening -> "Listening… (tap to stop)"
            waiting -> "Waiting for connection…"
            state.status == AssistStatus.SPEAKING -> "Tap to interrupt"
            busy -> "Processing…"
            else -> "Tap to talk"
        }
        Button(
            onClick = { onTalkClick(context, listening, viewModel, permissionLauncher) },
            modifier = Modifier.fillMaxWidth(),
            enabled = !waiting && (!busy || listening || state.status == AssistStatus.SPEAKING),
        ) {
            Text(talkLabel)
        }

        // Raise to talk (issue #49): off by default; raising the wrist and
        // speaking runs a command with no button. Needs the watch setting
        // Tilt to wake turned off (spec 00 B1).
        RaiseToTalkSection(
            state = state,
            onToggle = { toggleRaiseToTalk(state, viewModel, raisePermissionsLauncher) },
        )

        // Cancel button (visible while a run is active, an invocation
        // waits for the connection or a raise session is active)
        if (busy || waiting || state.raiseSessionActive) {
            Button(
                onClick = viewModel::cancelEverything,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.secondaryButtonColors(),
            ) {
                Text("Cancel")
            }
        }
    }
}

/**
 * The raise-to-talk toggle and its hint (issue #49), extracted from
 * [TalkScreen] to keep that composable's cognitive complexity under the
 * detekt/Sonar limit. Hidden when raise to talk is unavailable.
 */
@Composable
private fun RaiseToTalkSection(state: WearUiState, onToggle: () -> Unit) {
    if (!state.raiseToTalkAvailable) return
    Button(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth(),
        colors = if (state.raiseToTalkEnabled) {
            ButtonDefaults.primaryButtonColors()
        } else {
            ButtonDefaults.secondaryButtonColors()
        },
    ) {
        Text(if (state.raiseToTalkEnabled) "Raise to talk: on" else "Raise to talk: off")
    }
    if (state.raiseToTalkEnabled) {
        Text(
            text = "Keep Tilt to wake off in the watch settings.",
            style = MaterialTheme.typography.caption2,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** Off turns raise to talk off; on asks for the permissions, then enables. */
private fun toggleRaiseToTalk(
    state: WearUiState,
    viewModel: WearViewModel,
    permissionLauncher: ActivityResultLauncher<Array<String>>,
) {
    if (state.raiseToTalkEnabled) {
        viewModel.setRaiseToTalkEnabled(false)
        return
    }
    val permissions = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    permissionLauncher.launch(permissions.toTypedArray())
}

/** A tap starts or stops talking; without the microphone permission it asks first. */
private fun onTalkClick(
    context: Context,
    listening: Boolean,
    viewModel: WearViewModel,
    permissionLauncher: ActivityResultLauncher<String>,
) {
    if (ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    ) {
        if (listening) {
            viewModel.stopTalking()
        } else {
            viewModel.startTalking()
        }
    } else {
        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }
}
