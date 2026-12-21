package io.github.exstrim401.mumuru

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
                        play: (Entry) -> Unit, close: () -> Unit) {
    val ids by queue.ids.collectAsStateWithLifecycle()
    val byId = remember(entries) { entries.associateBy { it.episode.id } }
    ModalBottomSheet(onDismissRequest = close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.play_queue), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            if (ids.isNotEmpty()) TextButton(queue::clear) { Text(stringResource(R.string.queue_clear)) }
            IconButton(close) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
        }
        if (ids.isEmpty()) Text(stringResource(R.string.queue_empty), Modifier.padding(24.dp))
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
            itemsIndexed(ids, key = { _, id -> id }) { index, id ->
                val entry = byId[id]
                Column(Modifier.animateItem().padding(vertical = 8.dp)) {
                    Text(entry?.let { labels(it.episode.title, it.episode.body).title }
                        ?: stringResource(R.string.play_error), maxLines = 2,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    if (entry != null) Text(entry.episode.author, style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton({ entry?.let(play) }, enabled = ready && entry != null) {
                            Icon(Icons.Rounded.PlayArrow, stringResource(R.string.play))
                        }
                        Spacer(Modifier.weight(1f))
                        IconButton({ queue.move(id, -1) }, enabled = index > 0) {
                            Icon(Icons.Rounded.ArrowUpward, stringResource(R.string.queue_up))
                        }
                        IconButton({ queue.move(id, 1) }, enabled = index < ids.lastIndex) {
                            Icon(Icons.Rounded.ArrowDownward, stringResource(R.string.queue_down))
                        }
                        IconButton({ queue.remove(id) }) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.queue_remove))
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
