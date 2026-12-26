package hassava.app

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The chat thread list (spec 06), shared by the main app and the assistant
 * sheet (issue #33). The list follows appended messages while the reader sits
 * at the end; a reader reviewing older messages keeps their position.
 * rememberLazyListState also restores the scroll position across rotation.
 * Cards (milestone 5, spec 03) render as thread items here later.
 */
@Composable
internal fun ThreadList(
    thread: List<ThreadItem>,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    var previousCount by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(thread.size) {
        val count = thread.size
        val before = previousCount
        previousCount = count
        // The first layout keeps the position the list state restored.
        if (count == 0 || before == null || count <= before) return@LaunchedEffect
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        val wasAtEnd = before == 0 || lastVisible == null || lastVisible >= before - 1
        if (wasAtEnd) listState.animateScrollToItem(count - 1)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(thread) { item -> ThreadItemBubble(item, onCancel) }
    }
}

/** One chat bubble in the thread (spec 06). Cards join this in milestone 5.
 * A pending user bubble shows a cancel button; cancelling removes the bubble
 * (issue #30). The busy animation shows only while the message is still
 * being recorded or transmitted ([pending] && ![sent]); once the message is
 * sent — transcript arrived (voice) or HA accepted the run (typed) — the
 * animation stops and the cancel button stays until the run ends (issue #38
 * follow-up). A playing reply bubble offers a stop button (spec 01: cancel
 * works from every active state). */
@Composable
internal fun ThreadItemBubble(item: ThreadItem, onCancel: () -> Unit) {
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The busy animation sits left of the message, vertically
                    // centered; a voice placeholder has no text yet, so the
                    // animation is its content until the transcript fills in.
                    // It stops once the message is sent (issue #38 follow-up).
                    if (item.pending && !item.sent) {
                        BusyDots(color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Spacer(Modifier.width(8.dp))
                    }
                    if (item.text.isNotEmpty()) {
                        Text(
                            text = item.text,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (item.pending) {
                        CancelGlyph(
                            onClick = onCancel,
                            contentDescription = "Cancel message",
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // A pending reply shows the busy animation as a loading
                    // indicator until its text arrives (issue #38 follow-up).
                    if (item.pending) {
                        BusyDots(color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                    }
                    if (item.text.isNotEmpty()) {
                        Text(
                            text = item.text,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (item.playing && !item.pending) {
                        CancelGlyph(
                            onClick = onCancel,
                            contentDescription = "Stop playback",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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

/**
 * The hold threshold in milliseconds (issue #38): a finger released before
 * this converts the gesture to tap mode (the VAD ends the run); a finger
 * still down at this threshold is push-to-talk ([onRelease] on finger up).
 */
internal const val HOLD_THRESHOLD_MS = 300L

/**
 * A tap-to-talk / hold-to-talk button (issue #38). Finger down starts a
 * voice run immediately via [onPress]. If the finger is released before
 * [HOLD_THRESHOLD_MS], the run keeps listening in tap mode: the on-device
 * VAD (issue #37) sends the end-of-speech byte after silence. If the finger
 * is still down at the threshold, [onHoldThresholdCrossed] fires and the
 * gesture is push-to-talk: releasing calls [onRelease]. While a tap-mode
 * run is listening ([tapModeActive]), a second tap calls [onTapCancel]
 * instead of starting a new run.
 *
 * The threshold wait sits inside the cleanup guard: leaving composition or
 * a cancelled gesture during the first 300 ms still calls [onRelease], so
 * the microphone never keeps recording after the button disappears (issue
 * #38 review). A gesture cancellation (the pointer leaving the button) is
 * distinguished from a short release: only an actual pointer-up within the
 * threshold enters tap mode.
 *
 * The callbacks are read through [rememberUpdatedState] so an ongoing
 * gesture always uses the latest lambdas without restarting the pointer
 * input.
 */
@Composable
internal fun HoldToTalkButton(
    label: String,
    onPress: () -> Boolean,
    onRelease: () -> Unit,
    onTapCancel: () -> Unit,
    onHoldThresholdCrossed: () -> Unit,
    tapModeActive: Boolean,
    modifier: Modifier = Modifier,
) {
    val pressState by rememberUpdatedState(onPress)
    val releaseState by rememberUpdatedState(onRelease)
    val tapCancelState by rememberUpdatedState(onTapCancel)
    val holdThresholdState by rememberUpdatedState(onHoldThresholdCrossed)
    val tapModeState by rememberUpdatedState(tapModeActive)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(80.dp)
            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    // A second tap while a tap-mode run listens cancels it
                    // (issue #38: toggle off).
                    if (tapModeState) {
                        tapCancelState()
                        return@awaitEachGesture
                    }
                    val started = pressState()
                    if (!started) return@awaitEachGesture
                    // True only on a confirmed short release (pointer up
                    // within the threshold): tap mode, where the VAD ends
                    // the run and onRelease must not fire.
                    var tapMode = false
                    try {
                        var released = false
                        var gestureCancelled = false
                        withTimeoutOrNull(HOLD_THRESHOLD_MS) {
                            val change = waitForUpOrCancellation()
                            if (change != null) released = true
                            else gestureCancelled = true
                        }
                        if (released) {
                            // Finger up before the threshold: tap mode. The
                            // VAD ends the run; do not call onRelease.
                            tapMode = true
                            return@awaitEachGesture
                        }
                        if (gestureCancelled) {
                            // The pointer left the button before the
                            // threshold: not a tap. The finally block calls
                            // onRelease to stop the microphone.
                            return@awaitEachGesture
                        }
                        // Finger still down at the threshold: push-to-talk.
                        // Disable VAD auto-endpointing, then wait for the
                        // release.
                        holdThresholdState()
                        waitForUpOrCancellation()
                    } finally {
                        // On cancellation (for example the screen leaving
                        // composition), on a cancelled gesture, and after a
                        // completed hold: the microphone must not keep
                        // recording. Only a confirmed short release (tap
                        // mode) skips this.
                        if (!tapMode) releaseState()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onPrimary)
    }
}
