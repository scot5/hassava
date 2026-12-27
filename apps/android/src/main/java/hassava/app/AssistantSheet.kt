package hassava.app

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import hassava.core.AssistStatus
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The height of the assistant sheet as a fraction of the display height.
 * Shared by the sheet layout and the session's touchable insets, so the
 * visible sheet and the touchable area always match (issue #33).
 */
internal const val ASSISTANT_SHEET_FRACTION = 0.6f

/** Drag distance on the sheet handle past which the session is dismissed. */
internal val DISMISS_DRAG_THRESHOLD = 120.dp

/**
 * The assistant sheet (issue #33, spec 06 § Assistant sheet): a partial
 * bottom sheet over the current app with the session's chat thread, the run
 * status and a hold-to-talk button — no settings, clear or typed input.
 * Invoked with the system assistant gesture, it starts listening right away
 * (issue #35). When hassava is not configured yet, or the microphone
 * permission is missing, the sheet says so and offers to open the main app.
 * A saved ws:// profile shows its cleartext warning here too (spec 01), as on
 * the main screen.
 *
 * The handle at the top is draggable: dragging the sheet down past
 * [DISMISS_DRAG_THRESHOLD] dismisses the session ([onDismiss]); below the
 * threshold it springs back. Touches above the sheet pass through to the
 * current app, so the handle is the way to dismiss (spec 06 § Assistant
 * sheet).
 */
@Composable
internal fun AssistantSheet(
    viewModel: AssistantViewModel,
    onOpenMainApp: () -> Unit,
    onDismiss: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    // The session window cannot show the system permission dialog; the main
    // app requests the permission on its own hold-to-talk press.
    var permissionMissing by remember { mutableStateOf(false) }
    val busy = state.status == AssistStatus.LISTENING ||
        state.status == AssistStatus.PROCESSING ||
        state.status == AssistStatus.SPEAKING

    // Drag-to-dismiss (spec 06 § Assistant sheet): the sheet follows the
    // finger on the handle, springs back below the threshold and dismisses
    // the session past it.
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { DISMISS_DRAG_THRESHOLD.toPx() }
    val dragOffset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(ASSISTANT_SHEET_FRACTION)
                .offset { IntOffset(0, dragOffset.value.roundToInt()) }
                .background(
                    MaterialTheme.colorScheme.surface,
                    RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                )
                .padding(horizontal = 16.dp),
        ) {
            // Drag handle: drag down past the threshold to dismiss the sheet.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .pointerInput(dismissThresholdPx) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                if (dragOffset.value > dismissThresholdPx) {
                                    onDismiss()
                                } else {
                                    scope.launch { dragOffset.animateTo(0f) }
                                }
                            },
                            onDragCancel = {
                                scope.launch { dragOffset.animateTo(0f) }
                            },
                            onVerticalDrag = { _, dragAmount ->
                                scope.launch {
                                    // Only downwards: the sheet cannot be
                                    // dragged up over the current app.
                                    dragOffset.snapTo(
                                        (dragOffset.value + dragAmount).coerceAtLeast(0f),
                                    )
                                }
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .background(
                            MaterialTheme.colorScheme.onSurfaceVariant,
                            CircleShape,
                        ),
                )
            }
            if (!state.configured) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(
                        "hassava is not connected to Home Assistant yet. " +
                            "Open the app to enter the URL and token.",
                    )
                    Button(onClick = onOpenMainApp) {
                        Text("Open hassava")
                    }
                }
            } else {
                // The cleartext-transport warning of the saved profile
                // (spec 01: ws:// is allowed only with a warning), as on
                // the main screen.
                state.warning?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                ThreadList(
                    thread = state.thread,
                    onCancel = viewModel::cancel,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                // Transient run status line (spec 06), as on the main screen.
                if (state.waitingForConnection) {
                    Text(
                        text = "Waiting for connection…",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                } else if (busy) {
                    Text(
                        text = statusText(state.status, state.status.name),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                state.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                }
                if (permissionMissing) {
                    Text(
                        text = "Microphone permission missing. Open hassava to grant it.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = onOpenMainApp) {
                        Text("Open hassava")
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
                            permissionMissing = false
                            viewModel.startTalking()
                        } else {
                            permissionMissing = true
                            false
                        }
                    },
                    onRelease = viewModel::stopTalking,
                    onTapCancel = viewModel::cancel,
                    onHoldThresholdCrossed = viewModel::onHoldThresholdCrossed,
                    tapModeActive = state.tapModeActive,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                )
            }
        }
    }
}
