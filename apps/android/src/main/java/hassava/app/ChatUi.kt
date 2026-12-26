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
 * A pending user bubble shows the busy animation and a cancel button;
 * cancelling removes the bubble (issue #30). A playing reply bubble offers
 * a stop button (spec 01: cancel works from every active state). */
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
                    if (item.pending) {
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
                    Text(
                        text = item.text,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (item.playing) {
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

/** A press-and-hold button: [onPress] on finger down, [onRelease] on finger up.
 * The callbacks are read through [rememberUpdatedState] so an ongoing gesture
 * always uses the latest lambdas without restarting the pointer input. */
@Composable
internal fun HoldToTalkButton(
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
