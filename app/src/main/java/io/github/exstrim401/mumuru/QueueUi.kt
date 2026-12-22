package io.github.exstrim401.mumuru

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun QueueButton(count: Int, open: () -> Unit) {
    IconButton(open) {
        BadgedBox(badge = { if (count > 0) Badge { Text(count.toString()) } }) {
            Icon(Icons.Rounded.QueueMusic, stringResource(R.string.play_queue))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QueueSheet(queue: PlaybackQueue, entries: List<Entry>, ready: Boolean,
                        current: String?, playing: Boolean,
                        play: (Entry) -> Unit, clear: () -> Unit, close: () -> Unit) {
    val queued by queue.ids.collectAsStateWithLifecycle()
    val previous by queue.previous.collectAsStateWithLifecycle()
    val byId = remember(entries) { entries.associateBy { it.episode.id } }
    val active = byId[current]
    val ids = queued.filterNot { it == active?.episode?.id }
    val past = remember(current, previous, queued, byId) {
        queue.historyBefore(current).mapNotNull { byId[it] }
    }
    val list = rememberLazyListState()
    val drag = remember(list, queue) { QueueDrag(list, queue) }
    val edge = with(LocalDensity.current) { 48.dp.toPx() }
    LaunchedEffect(drag.id) {
        while (drag.id != null) {
            withFrameNanos { }
            val delta = drag.scrollDelta(edge)
            if (delta != 0f && list.scrollBy(delta) != 0f) drag.move(0f)
        }
    }
    LaunchedEffect(current, active != null) {
        if (active != null) list.scrollToItem((past.size - 1).coerceAtLeast(0))
    }
    ModalBottomSheet(onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.play_queue), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            if (active != null || queued.isNotEmpty() || past.isNotEmpty()) {
                TextButton(clear, enabled = ready) { Text(stringResource(R.string.queue_clear)) }
            }
            IconButton(close) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
        }
        if (ids.isEmpty() && active == null && past.isEmpty())
            Text(stringResource(R.string.queue_empty), Modifier.padding(24.dp))
        LazyColumn(Modifier.fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp)) {
            itemsIndexed(past) { _, entry ->
                QueuePlaybackRow(entry, false, false, ready, play)
            }
            if (active != null) item("current") {
                QueuePlaybackRow(active, true, playing, ready, play)
            }
            if (ids.isNotEmpty()) item("up-next") {
                Text(stringResource(R.string.queue_up_next), Modifier.padding(top = 12.dp),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                val entry = byId[id]
                val modifier = if (drag.id == id) Modifier.zIndex(1f)
                    .graphicsLayer { translationY = drag.translation() }
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.medium)
                else Modifier.animateItem()
                Row(modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val up = stringResource(R.string.queue_up)
                    val down = stringResource(R.string.queue_down)
                    val handle = stringResource(R.string.queue_drag)
                    Box(Modifier.size(48.dp).semantics {
                        contentDescription = handle
                        customActions = buildList {
                            if (index > 0) add(CustomAccessibilityAction(up) { queue.move(id, -1); true })
                            if (index < ids.lastIndex) add(CustomAccessibilityAction(down) { queue.move(id, 1); true })
                        }
                    }.pointerInput(id, drag) {
                        try {
                            detectVerticalDragGestures(
                                onDragStart = { drag.start(id) },
                                onDragCancel = { drag.stop(id) },
                                onDragEnd = { drag.stop(id) }
                            ) { change, amount ->
                                change.consume()
                                drag.move(amount)
                            }
                        } finally {
                            drag.stop(id)
                        }
                    }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.DragHandle, null)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(entry?.let { labels(it.episode.title, it.episode.body).title }
                            ?: stringResource(R.string.play_error), maxLines = 2,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        if (entry != null) Text(entry.episode.author, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton({ entry?.let(play) }, enabled = ready && entry != null) {
                        Icon(Icons.Rounded.PlayArrow, stringResource(R.string.play))
                    }
                    IconButton({ queue.remove(id) }) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.queue_remove))
                    }
                }
            }
        }
    }
}

private class QueueDrag(private val list: LazyListState, private val queue: PlaybackQueue) {
    var id by mutableStateOf<String?>(null)
        private set
    private var center by mutableFloatStateOf(0f)
    private fun row() = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }

    fun start(key: String) {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        center = item.offset + item.size / 2f
        id = key
    }

    fun stop(key: String) {
        if (key == id) id = null
    }

    fun translation() = row()?.let { center - it.offset - it.size / 2f } ?: 0f

    fun move(amount: Float) {
        val key = id ?: return
        val item = row() ?: return
        center += amount
        val items = queue.ids.value
        val from = items.indexOf(key)
        if (from < 0) return
        val visible = list.layoutInfo.visibleItemsInfo
        val target = if (translation() > 0) visible.lastOrNull {
            it.index > item.index && it.offset + it.size / 2f <= center && it.key in items
        } else visible.firstOrNull {
            it.index < item.index && it.offset + it.size / 2f >= center && it.key in items
        }
        val to = target?.let { items.indexOf(it.key) } ?: return
        if (from != to) queue.move(key, to - from)
    }

    fun scrollDelta(edge: Float): Float {
        val item = row() ?: return 0f
        val layout = list.layoutInfo
        val top = center - layout.viewportStartOffset
        val bottom = layout.viewportEndOffset - center
        val index = queue.ids.value.indexOf(item.key)
        return when {
            top < edge && index > 0 -> (top - edge).coerceAtLeast(-edge) / 4
            bottom < edge && index in 0 until queue.ids.value.lastIndex -> (edge - bottom).coerceAtMost(edge) / 4
            else -> 0f
        }
    }
}

@Composable
private fun QueuePlaybackRow(entry: Entry, current: Boolean, playing: Boolean, ready: Boolean,
                             play: (Entry) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.medium,
        color = if (current) colors.secondaryContainer else colors.surfaceContainerLow,
        contentColor = if (current) colors.onSecondaryContainer else colors.onSurfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(if (current) R.string.queue_current else R.string.queue_previous),
                    style = MaterialTheme.typography.labelMedium)
                Text(labels(entry.episode.title, entry.episode.body).title, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                Text(entry.episode.author, style = MaterialTheme.typography.bodySmall)
            }
            IconButton({ play(entry) }, enabled = ready) {
                if (playing) Icon(Icons.Rounded.Pause, stringResource(R.string.pause))
                else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.play))
            }
        }
    }
}
