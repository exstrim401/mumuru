package io.github.exstrim401.mumuru

import android.content.ActivityNotFoundException
import android.content.Intent
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
private fun PlayButton(playing: Boolean, enabled: Boolean, play: () -> Unit) {
    FilledIconButton(play, enabled = enabled) {
        if (playing) Icon(Icons.Rounded.Pause, stringResource(R.string.pause))
        else Icon(Icons.Rounded.PlayArrow, stringResource(R.string.play))
    }
}

@Composable
fun EpisodeCard(entry: Entry, playing: Boolean, ready: Boolean, transfer: Transfer?,
                play: () -> Unit, favorite: () -> Unit, download: () -> Unit, filter: (String) -> Unit,
                addToFolder: (String) -> Unit, history: Boolean, cancel: () -> Unit, retry: () -> Unit, remove: () -> Unit,
                queued: Boolean, current: Boolean, toggleQueue: () -> Unit, onCollapse: () -> Unit) {
    val ep = entry.episode
    val info = remember(ep.title, ep.body) { labels(ep.title, ep.body) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().testTag("episode:${ep.id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (history) {
                val date = entry.lastPlayed?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) }
                Text(date ?: stringResource(R.string.earlier), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ep.author, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelLarge)
                if (ep.published > 0) Text(DateFormat.getDateInstance().format(Date(ep.published)),
                    style = MaterialTheme.typography.labelMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Cover(ep.artwork, entry.feedArtwork, Modifier.size(88.dp))
                Text(info.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), maxLines = if (expanded) Int.MAX_VALUE else 2) {
                info.tags.forEach { tag ->
                    Surface(Modifier.padding(vertical = 8.dp), shape = MaterialTheme.shapes.small,
                        color = androidx.compose.ui.graphics.Color.Transparent,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Text(tag, Modifier.combinedClickable(onClick = { filter(tag) },
                            onLongClickLabel = stringResource(R.string.folder_add_tag, tag),
                            onLongClick = { addToFolder(tag) }).padding(horizontal = 16.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            if (ep.body.isNotBlank()) Text(ep.body, maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (expanded && info.title != ep.title) Text(ep.title, style = MaterialTheme.typography.labelMedium)
            ListeningProgress(entry)
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlayButton(playing, ready, play)
                val time = entry.duration?.let { DateUtils.formatElapsedTime(it / 1000) }.orEmpty()
                Text(time, Modifier.weight(1f).padding(start = 6.dp), style = MaterialTheme.typography.labelLarge)
                IconButton(toggleQueue) {
                    when {
                        queued -> Icon(Icons.Rounded.PlaylistAddCheck, stringResource(R.string.queue_remove),
                            tint = MaterialTheme.colorScheme.primary)
                        current -> Icon(Icons.Rounded.QueueMusic, stringResource(R.string.play_queue))
                        else -> Icon(Icons.Rounded.PlaylistAdd, stringResource(R.string.queue_add))
                    }
                }
                EpisodeActions(entry, transfer, favorite, if (entry.local != null) remove else download, cancel)
                IconButton({
                    if (expanded) onCollapse()
                    expanded = !expanded
                }) {
                    if (expanded) Icon(Icons.Rounded.ExpandLess, stringResource(R.string.collapse))
                    else Icon(Icons.Rounded.ExpandMore, stringResource(R.string.expand))
                }
            }
            if (transfer != null && entry.local == null) TransferProgress(transfer, retry)
        }
    }
}

@Composable
private fun EpisodeActions(entry: Entry, transfer: Transfer?, favorite: () -> Unit,
                           download: () -> Unit, cancel: () -> Unit) {
    IconButton(favorite) {
        if (entry.favorite) Icon(Icons.Rounded.Favorite, stringResource(R.string.unfavorite),
            tint = MaterialTheme.colorScheme.primary)
        else Icon(Icons.Rounded.FavoriteBorder, stringResource(R.string.favorite))
    }
    when {
        entry.local != null -> IconButton(download) {
            Icon(Icons.Rounded.DownloadDone, stringResource(R.string.remove_download),
                tint = MaterialTheme.colorScheme.primary)
        }
        transfer != null -> IconButton(cancel) {
            Icon(Icons.Rounded.Close, stringResource(R.string.cancel_download))
        }
        else -> IconButton(download) {
            Icon(Icons.Rounded.Download, stringResource(R.string.download))
        }
    }
}

@Composable
private fun ListeningProgress(entry: Entry) {
    if (entry.position <= 0 && entry.completedCount == 0) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (entry.position > 0) {
            Text(stringResource(R.string.saved_position, DateUtils.formatElapsedTime(entry.position / 1000)),
                style = MaterialTheme.typography.labelMedium)
        }
        if (entry.completedCount > 0) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(4.dp))
                Text(pluralStringResource(R.plurals.completed, entry.completedCount, entry.completedCount),
                    style = MaterialTheme.typography.labelMedium)
            }
        }
    }
    if (entry.position > 0 && entry.duration != null && entry.duration > 0) {
        LinearProgressIndicator(progress = { (entry.position.toFloat() / entry.duration).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun TransferProgress(transfer: Transfer, retry: () -> Unit) {
    val context = LocalContext.current
    if (transfer.failed) {
        val reason = when {
            transfer.error == "format" -> stringResource(R.string.download_format)
            transfer.error == "space" -> stringResource(R.string.download_space)
            transfer.error == "access" -> stringResource(R.string.download_access)
            transfer.error?.startsWith("http:") == true ->
                stringResource(R.string.download_http, transfer.error.substringAfter(':'))
            else -> stringResource(R.string.download_error)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(reason, Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton(retry) { Text(stringResource(R.string.retry)) }
        }
    } else if (!transfer.running) {
        Text(stringResource(R.string.queued), style = MaterialTheme.typography.labelMedium)
    } else {
        val done = Formatter.formatShortFileSize(context, transfer.bytes)
        if (transfer.encoding) Text(stringResource(R.string.encoding_flac), style = MaterialTheme.typography.labelMedium)
        if (transfer.total > 0) {
            val progress = (transfer.bytes.toFloat() / transfer.total).coerceIn(0f, 1f)
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            val total = Formatter.formatShortFileSize(context, transfer.total)
            Text("${(progress * 100).toInt()}%  ·  $done / $total", style = MaterialTheme.typography.labelMedium)
        } else {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(done, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
fun PlayerBar(entry: Entry, playing: Boolean, play: () -> Unit, expand: () -> Unit) {
    Surface(Modifier.testTag("mini-player"), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().clickable(onClick = expand).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Cover(entry.episode.artwork, entry.feedArtwork, Modifier.size(48.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(remember(entry.episode.title) { labels(entry.episode.title, "").title }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(entry.episode.author, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!playing && entry.position > 0) {
                        Text(DateUtils.formatElapsedTime(entry.position / 1000), Modifier.padding(start = 8.dp),
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            PlayButton(playing, true, play)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerSheet(player: Player, entry: Entry, playing: Boolean, play: () -> Unit, close: () -> Unit,
                favorite: () -> Unit, download: () -> Unit, transfer: Transfer?, cancel: () -> Unit, retry: () -> Unit,
                fileFormat: SourceAudio? = AudioDiagnostics.sourceFor(entry.episode.id),
                queueSize: Int = 0, openQueue: () -> Unit = {}, openAuthor: (() -> Unit)? = null,
                resume: (Long) -> Unit) {
    var commands by remember(player) { mutableStateOf(player.availableCommands) }
    val canSkip = commands.contains(Player.COMMAND_SEEK_TO_NEXT)
    val canGoBack = commands.contains(Player.COMMAND_SEEK_TO_PREVIOUS)
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                commands = availableCommands
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    if (diagnostics) DiagnosticsDialog { diagnostics = false }
    var timerOpen by rememberSaveable { mutableStateOf(false) }
    if (timerOpen) SleepTimerDialog { timerOpen = false }
    var position by remember(entry.episode.id) { mutableLongStateOf(player.currentPosition.coerceAtLeast(0)) }
    val resumeAt = player.currentMediaItem?.resumePoint(entry) ?: 0L
    var duration by remember(entry.episode.id) { mutableLongStateOf(entry.duration ?: 0L) }
    var drag by remember(entry.episode.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(player, entry.episode.id, entry.duration) {
        while (true) {
            position = player.currentPosition.coerceAtLeast(0)
            duration = player.duration.takeIf { it > 0 } ?: entry.duration ?: 0L
            delay(500)
        }
    }
    val info = remember(entry.episode.title, entry.episode.body) { labels(entry.episode.title, entry.episode.body) }
    val seekable = duration > 0 && (player.isCurrentMediaItemSeekable ||
        (player.playbackState == Player.STATE_IDLE && player.currentMediaItem != null))
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = androidx.compose.ui.graphics.RectangleShape,
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom) },
        properties = ModalBottomSheetProperties(isAppearanceLightStatusBars = false,
            isAppearanceLightNavigationBars = MaterialTheme.colorScheme.surfaceContainerLow.luminance() > 0.5f),
        dragHandle = null, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        PlayerBackdrop(entry) { bitmap, controlsModifier ->
        Column(Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .testTag("player-scroll").verticalScroll(rememberScrollState())) {
            PlayerArtwork(bitmap, controlsModifier) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(close) { Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.collapse)) }
                QueueButton(queueSize, openQueue)
                Text(stringResource(R.string.now_playing), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                SleepTimerButton { timerOpen = true }
                IconButton({ diagnostics = true }) {
                    Icon(Icons.Rounded.GraphicEq, stringResource(R.string.diagnostics))
                }
            }
            CoverImage(bitmap, Modifier.widthIn(max = 300.dp).fillMaxWidth(0.84f).aspectRatio(1f)
                .testTag("player-cover"))
            Spacer(Modifier.height(4.dp))
            Text(info.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            val authorModifier = if (openAuthor == null) Modifier else Modifier.clip(CircleShape)
                .clickable(onClickLabel = stringResource(R.string.open_author_feed), onClick = openAuthor)
                .padding(horizontal = 12.dp, vertical = 6.dp)
            Text(entry.episode.author, authorModifier, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
            var output by remember(entry.episode.id, playing) { mutableStateOf(AudioDiagnostics.Snapshot()) }
            LaunchedEffect(entry.episode.id, playing) {
                while (playing) {
                    output = withContext(Dispatchers.IO) { AudioDiagnostics.snapshot() }
                    delay(1000)
                }
            }
            FormatBadge(fileFormat, output) { diagnostics = true }
            val seekLabel = stringResource(R.string.seek)
            Slider(value = drag ?: position.toFloat(), onValueChange = { drag = it },
                modifier = Modifier.semantics { contentDescription = seekLabel }, enabled = seekable,
                valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                onValueChangeFinished = { drag?.let { position = it.toLong(); player.seekTo(position) }; drag = null })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(DateUtils.formatElapsedTime((drag?.toLong() ?: position) / 1000))
                if (duration > 0) {
                    val context = LocalContext.current
                    val prefs = remember(context) { context.getSharedPreferences("library", 0) }
                    var total by remember(prefs) { mutableStateOf(prefs.getBoolean("showTotal", false)) }
                    DurationToggle(duration, drag?.toLong() ?: position, total) {
                        total = !total
                        prefs.edit { putBoolean("showTotal", total) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                if (canGoBack) IconButton(player::seekToPrevious) {
                    Icon(Icons.Rounded.SkipPrevious, stringResource(R.string.previous_recording), Modifier.size(32.dp))
                } else if (canSkip) Spacer(Modifier.width(48.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    SeekButton(false, seekable) { player.seekTo((player.currentPosition - 15_000).coerceAtLeast(0)) }
                }
                FilledIconButton(play, Modifier.size(80.dp), shape = CircleShape) {
                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        stringResource(if (playing) R.string.pause else R.string.play), Modifier.size(44.dp))
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    SeekButton(true, seekable) { player.seekTo((player.currentPosition + 15_000).coerceAtMost(duration)) }
                }
                if (canSkip) IconButton(player::seekToNext) {
                    Icon(Icons.Rounded.SkipNext, stringResource(R.string.next_in_queue), Modifier.size(32.dp))
                } else if (canGoBack) Spacer(Modifier.width(48.dp))
            }
            }
            Column(Modifier.fillMaxWidth().testTag("player-details").background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(start = 24.dp, end = 24.dp, top = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (resumeAt >= 1000 && resumeAt > position && (duration <= 0 || resumeAt < duration)) {
                    TextButton({ resume(resumeAt) }, Modifier.weight(1f).wrapContentWidth(Alignment.Start),
                        contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(stringResource(R.string.resume_at, DateUtils.formatElapsedTime(resumeAt / 1000)))
                    }
                } else Spacer(Modifier.weight(1f))
                OpenPostButton(entry.episode)
                EpisodeActions(entry, transfer, favorite, download, cancel)
            }
            if (transfer != null && entry.local == null) TransferProgress(transfer, retry)
            HorizontalDivider()
            if (entry.completedCount > 0) Text(pluralStringResource(R.plurals.completed, entry.completedCount,
                entry.completedCount), style = MaterialTheme.typography.labelLarge)
            if (info.tags.isNotEmpty()) FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                info.tags.forEach { tag ->
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        modifier = Modifier.padding(vertical = 3.dp)) {
                        Text(tag, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Text(entry.episode.body, Modifier.fillMaxWidth().padding(bottom = 32.dp))
            }
        }
        }
    }
}

internal fun Episode.postIntent(): Intent? {
    val page = when {
        source.startsWith(PATREON) -> patreonPostUrl(Addresses.open(audio))
        postUrl != null -> Addresses.open(postUrl)
        else -> null
    } ?: return null
    val url = webUrl(page) ?: return null
    return Intent(Intent.ACTION_VIEW, url.toString().toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
}

@Composable
private fun OpenPostButton(episode: Episode) {
    if (episode.postUrl == null && !episode.source.startsWith(PATREON)) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var opening by remember(episode.id) { mutableStateOf(false) }
    IconButton(enabled = !opening, onClick = {
        opening = true
        scope.launch {
            try {
                val intent = withContext(Dispatchers.IO) { runCatching { episode.postIntent() }.getOrNull() }
                if (intent != null) {
                    try {
                        context.startActivity(intent)
                        return@launch
                    } catch (_: ActivityNotFoundException) {
                        // No installed app handles this link.
                    } catch (_: SecurityException) {
                        // The system blocked the handler.
                    }
                }
                Toast.makeText(context, R.string.open_post_failed, Toast.LENGTH_SHORT).show()
            } finally {
                opening = false
            }
        }
    }) {
        Icon(Icons.Rounded.OpenInNew, stringResource(R.string.open_post))
    }
}

@Composable
internal fun DurationToggle(duration: Long, position: Long, total: Boolean, toggle: () -> Unit) {
    val time = if (total) DateUtils.formatElapsedTime(duration / 1000)
        else "−" + DateUtils.formatElapsedTime((duration - position).coerceAtLeast(0) / 1000)
    val action = stringResource(if (total) R.string.show_remaining else R.string.show_duration)
    val inset = 12.dp
    Box(Modifier.offset(x = inset).minimumInteractiveComponentSize()
        .clip(CircleShape)
        .clickable(onClickLabel = action, onClick = toggle)
        .padding(horizontal = inset, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Text(time)
    }
}

@Composable
internal fun FormatBadge(source: SourceAudio?, output: AudioDiagnostics.Snapshot, open: () -> Unit) {
    val status = output.badge()
    if (source == null && status == null) return
    Surface(onClick = open, shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (source != null) Text(source.label(), style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center)
            if (status != null) Text(status, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun SeekButton(forward: Boolean, enabled: Boolean, seek: () -> Unit) {
    val description = stringResource(if (forward) R.string.forward_15 else R.string.back_15)
    FilledTonalButton(seek, enabled = enabled, modifier = Modifier.heightIn(min = 52.dp)
        .semantics { contentDescription = description }, contentPadding = PaddingValues(horizontal = 14.dp)) {
        Text(if (forward) "+15" else "−15", style = MaterialTheme.typography.titleMedium)
    }
}
