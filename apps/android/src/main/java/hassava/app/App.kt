package hassava.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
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

    // The message list follows appended messages while the reader sits at
    // the end of the thread; a reader reviewing older messages keeps their
    // position (spec 06). rememberLazyListState also restores the scroll
    // position across rotation.
    val listState = rememberLazyListState()
    var previousCount by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(state.thread.size) {
        val count = state.thread.size
        val before = previousCount
        previousCount = count
        // The first layout keeps the position the list state restored.
        if (count == 0 || before == null || count <= before) return@LaunchedEffect
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        val wasAtEnd = before == 0 || lastVisible == null || lastVisible >= before - 1
        if (wasAtEnd) listState.animateScrollToItem(count - 1)
    }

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
            // Cards (milestone 5, spec 03) render as thread items here later.
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.thread) { item -> ThreadItemBubble(item, onCancel = viewModel::cancel) }
            }

            // Transient run status line (spec 06): Waiting for connection, Listening,
            // Processing, Speaking.
            if (waiting) {
                Text(
                    text = "Waiting for connection…",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            } else if (busy) {
                val statusText = when (state.status) {
                    AssistStatus.LISTENING -> "Listening…"
                    AssistStatus.PROCESSING -> "Processing…"
                    AssistStatus.SPEAKING -> "Speaking…"
                    else -> state.status.name
                }
                Text(
                    text = statusText,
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
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

/** One chat bubble in the thread (spec 06). Cards join this in milestone 5.
 * A pending user bubble shows the busy animation and a cancel button;
 * cancelling removes the bubble (issue #30). A playing reply bubble offers
 * a stop button (spec 01: cancel works from every active state). */
@Composable
private fun ThreadItemBubble(item: ThreadItem, onCancel: () -> Unit) {
    when (item) {
        is ThreadItem.UserMessage -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                modifier = Modifier
                    .width(280.dp)
                    .background(
                        MaterialTheme.colorScheme.primaryContainer,
                        RoundedCornerShape(16.dp),
                    )
                    .padding(12.dp),
            ) {
                Column {
                    // A voice placeholder has no text yet: the busy animation
                    // is its content until the transcript fills it in place.
                    if (item.text.isNotEmpty()) {
                        Text(
                            text = item.text,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    if (item.pending) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BusyDots(color = MaterialTheme.colorScheme.onPrimaryContainer)
                            Spacer(Modifier.weight(1f))
                            CancelGlyph(
                                onClick = onCancel,
                                contentDescription = "Cancel message",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }
            }
        }
        is ThreadItem.AssistantReply -> Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Start,
        ) {
            Box(
                modifier = Modifier
                    .width(280.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(16.dp),
                    )
                    .padding(12.dp),
            ) {
                Column {
                    Text(
                        text = item.text,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (item.playing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.End,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            CancelGlyph(
                                onClick = onCancel,
                                contentDescription = "Stop playback",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        is ThreadItem.ErrorMessage -> Text(
            text = item.text,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    MaterialTheme.colorScheme.errorContainer,
                    RoundedCornerShape(8.dp),
                )
                .padding(12.dp),
        )
    }
}

/** A small "✕" button on a bubble: cancels the run behind a pending message
 * or stops a playing reply (issue #30). A text glyph rather than a material
 * icon, so the app needs no icons dependency. */
@Composable
private fun CancelGlyph(onClick: () -> Unit, contentDescription: String, color: Color) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clickable(onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "✕", color = color, style = MaterialTheme.typography.titleMedium)
    }
}

/** The animated "…" of an in-progress run (issue #30): three dots pulsing
 * out of phase, so a waiting or processing run is visibly alive. */
@Composable
private fun BusyDots(color: Color) {
    val transition = rememberInfiniteTransition(label = "busy-dots")
    Row(verticalAlignment = Alignment.CenterVertically) {
        repeat(3) { index ->
            val alpha by transition.animateFloat(
                initialValue = 0.2f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 600, delayMillis = index * 150),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "dot-$index",
            )
            Text(
                text = "•",
                color = color.copy(alpha = alpha),
                style = MaterialTheme.typography.titleLarge,
            )
        }
    }
}

/** A press-and-hold button: [onPress] on finger down, [onRelease] on finger up.
 * The callbacks are read through [rememberUpdatedState] so an ongoing gesture
 * always uses the latest lambdas without restarting the pointer input. */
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
