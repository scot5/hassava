package hassava.wear

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import hassava.core.AssistStatus

/**
 * The watch assistant session UI (issue #48): full-screen, starts listening
 * immediately on invocation, with cancel reachable in every active state.
 * No hold-to-talk button — the invocation itself starts the run; the user
 * speaks and the run proceeds through the pipeline. Cancel stays visible
 * while a run is active. No chat thread (spec 06 covers phone, tablet and
 * desktop; the watch gets a separate minimal Compose UI).
 */
@Composable
fun WearAssistantApp(
    viewModel: WearAssistantViewModel,
    onOpenMainApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    MaterialTheme {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            if (!state.hasConfig) {
                NoConfigScreen(onOpenMainApp)
            } else {
                AssistantScreen(state, viewModel, onDismiss)
            }
        }
    }
}

@Composable
private fun NoConfigScreen(onOpenMainApp: () -> Unit) {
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
        Button(
            onClick = onOpenMainApp,
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("Open app")
        }
    }
}

@Composable
private fun AssistantScreen(
    state: WearAssistantUiState,
    viewModel: WearAssistantViewModel,
    onDismiss: () -> Unit,
) {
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
            else -> "Listening…"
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

        // Cancel button (visible while a run is active or waiting)
        if (busy || state.waitingForConnection) {
            Button(
                onClick = viewModel::cancel,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.secondaryButtonColors(),
            ) {
                Text("Cancel")
            }
        }

        // Dismiss button (always available to close the session)
        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.secondaryButtonColors(),
        ) {
            Text("Close")
        }
    }
}
