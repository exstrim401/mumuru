package io.github.exstrim401.mumuru

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.clickable
import androidx.compose.runtime.saveable.rememberSaveable
import java.text.DateFormat
import java.util.Date
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Modifier.libraryScroll(header: TopAppBarState, list: LazyListState): Modifier {
    val behavior = TopAppBarDefaults.enterAlwaysScrollBehavior(header, canScroll = {
        header.heightOffset < 0f || list.canScrollForward || list.canScrollBackward
    })
    return nestedScroll(behavior.nestedScrollConnection)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryHeader(header: TopAppBarState, content: @Composable ColumnScope.() -> Unit) {
    // Move all rows together, giving the list exactly the space exposed by the drag.
    Column(Modifier.clipToBounds().layout { measurable, constraints ->
        val rows = measurable.measure(constraints)
        header.heightOffsetLimit = -rows.height.toFloat()
        val offset = header.heightOffset.roundToInt().coerceIn(-rows.height, 0)
        layout(rows.width, rows.height + offset) { rows.placeRelative(0, offset) }
    }, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshArea(enabled: Boolean, busy: Boolean, refresh: () -> Unit, modifier: Modifier,
                         content: @Composable BoxScope.() -> Unit) {
    if (enabled) PullToRefreshBox(isRefreshing = busy, onRefresh = refresh, modifier = modifier, content = content)
    else Box(modifier, content = content)
}

@Composable
private fun intervalLabel(hours: Int) = if (hours == 0) stringResource(R.string.sync_off)
    else pluralStringResource(R.plurals.sync_hours, hours, hours)

@Composable
internal fun SyncIntervalSetting(hours: Int, change: (Int) -> Unit) {
    var show by rememberSaveable { mutableStateOf(false) }
    ListItem(headlineContent = { Text(stringResource(R.string.background_sync)) },
        supportingContent = { Text(intervalLabel(hours)) }, modifier = Modifier.clickable { show = true })
    if (show) AlertDialog(onDismissRequest = { show = false },
        title = { Text(stringResource(R.string.background_sync)) },
        text = {
            LazyColumn {
                items(syncIntervals.size) { index ->
                    val value = syncIntervals[index]
                    Row(Modifier.fillMaxWidth().clickable { change(value); show = false }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(value == hours, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Text(intervalLabel(value))
                    }
                }
            }
        }, confirmButton = { TextButton({ show = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun SubscriptionRow(feed: Subscription, busy: Boolean, open: () -> Unit,
                             refresh: () -> Unit, unsubscribe: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf(false) }
    val date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
    ListItem(headlineContent = { Text(feed.title) },
        leadingContent = { Cover(feed.artwork, null, Modifier.size(48.dp)) },
        supportingContent = {
            Column {
                feed.refreshed?.let { Text(stringResource(R.string.last_sync, date.format(Date(it)))) }
                feed.failure?.let {
                    Text(if (it == 0) stringResource(R.string.sync_failed) else stringResource(R.string.sync_http, it),
                        color = MaterialTheme.colorScheme.error)
                }
                feed.retryAfter?.takeIf { it > System.currentTimeMillis() }?.let {
                    Text(stringResource(R.string.sync_after, date.format(Date(it))))
                }
            }
        },
        trailingContent = {
            Box {
                IconButton({ menu = true }) {
                    Icon(Icons.Rounded.MoreVert, stringResource(R.string.manage_feed, feed.title))
                }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(stringResource(R.string.refresh)) },
                        { menu = false; refresh() }, enabled = !busy)
                    DropdownMenuItem({ Text(stringResource(R.string.unsubscribe)) },
                        { menu = false; confirm = true })
                }
            }
        }, modifier = Modifier.clickable(onClick = open))
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.unsubscribe_title, feed.title)) },
        text = { Text(stringResource(R.string.unsubscribe_info)) },
        confirmButton = {
            TextButton({ confirm = false; unsubscribe() }) { Text(stringResource(R.string.unsubscribe)) }
        },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
}

internal enum class FavoriteOrder(val label: Int) {
    ADDED(R.string.recent_favorites),
    RECENT(R.string.recent_plays),
    PLAYS(R.string.most_plays),
    SHORTEST(R.string.shortest),
    LONGEST(R.string.longest);

    fun sorted(rows: List<Entry>) = when (this) {
        ADDED -> rows.sortedByDescending { it.favoriteSince }
        RECENT -> rows.sortedByDescending { it.lastPlayed }
        PLAYS -> rows.sortedByDescending { it.completedCount }
        SHORTEST -> rows.sortedBy { it.duration ?: Long.MAX_VALUE }
        LONGEST -> rows.sortedByDescending { it.duration }
    }
}

@Composable
internal fun FavoriteControls(order: FavoriteOrder, offline: Boolean, onOrder: (FavoriteOrder) -> Unit,
                              onOffline: (Boolean) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.weight(1f)) {
            TextButton({ open = true }) {
                Icon(Icons.AutoMirrored.Rounded.Sort, null)
                Spacer(Modifier.width(6.dp))
                Text(stringResource(order.label))
            }
            DropdownMenu(open, { open = false }) {
                FavoriteOrder.entries.forEach { item ->
                    DropdownMenuItem(text = { Text(stringResource(item.label)) }, onClick = {
                        onOrder(item)
                        open = false
                    }, trailingIcon = { if (order == item) Icon(Icons.Rounded.Check, null) })
                }
            }
        }
        FilterChip(offline, { onOffline(!offline) }, { Text(stringResource(R.string.offline_only)) },
            leadingIcon = { Icon(Icons.Rounded.DownloadDone, null, Modifier.size(18.dp)) })
    }
}
