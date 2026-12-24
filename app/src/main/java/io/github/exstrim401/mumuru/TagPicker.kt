package io.github.exstrim401.mumuru

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun ActiveTags(filter: TagFilter, names: Map<String, String>, change: (TagFilter) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (filter.count > 1) TextButton({ change(TagFilter()) }) { Text(stringResource(R.string.reset_filters)) }
        if (filter.included.size > 1) Text(stringResource(if (filter.any) R.string.any_tag else R.string.all_tags),
            style = MaterialTheme.typography.labelMedium)
        if (filter.favorites) SelectedTag(stringResource(R.string.favorites)) { change(filter.copy(favorites = false)) }
        if (filter.downloaded) SelectedTag(stringResource(R.string.offline_only)) { change(filter.copy(downloaded = false)) }
        for (key in filter.included + filter.excluded) {
            val label = names[key] ?: key
            SelectedTag(if (key in filter.excluded) stringResource(R.string.without_tag, label) else label) {
                change(filter.remove(key))
            }
        }
    }
}

@Composable
private fun SelectedTag(label: String, remove: () -> Unit) {
    InputChip(true, remove, { Text(label) }, trailingIcon = {
        Icon(Icons.Rounded.Close, stringResource(R.string.remove_filter), Modifier.size(16.dp))
    })
}

internal fun tagKeys(counts: Map<String, Int>, pinned: Set<String>, query: String): List<String> {
    val term = searchKey(query)
    return (counts.keys + pinned).filter { term in it }
        .sortedWith(compareByDescending<String> { it in pinned }
            .thenByDescending { counts[it] ?: 0 }.thenBy { it })
}

@Composable
internal fun TagSearch(query: String, change: (String) -> Unit) {
    OutlinedTextField(query, change, singleLine = true, modifier = Modifier.fillMaxWidth(),
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        placeholder = { Text(stringResource(R.string.find_tag)) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton({ change("") }) {
                Icon(Icons.Rounded.Close, stringResource(R.string.close))
            }
        })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TagPicker(initial: TagFilter, names: Map<String, String>, counts: Map<String, Int>,
                       showFavorites: Boolean, showDownloads: Boolean, close: () -> Unit, apply: (TagFilter) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    val keys = remember(counts, initial, query) {
        tagKeys(counts, initial.included + initial.excluded, query)
    }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.filters), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                TextButton({ draft = TagFilter(); query = "" }) { Text(stringResource(R.string.reset_filters)) }
                Button({ apply(draft) }) { Text(stringResource(R.string.apply_filters)) }
            }
            TagSearch(query) { query = it }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showFavorites) FilterChip(draft.favorites,
                            { draft = draft.copy(favorites = !draft.favorites) }, { Text(stringResource(R.string.favorites)) })
                        if (showDownloads) FilterChip(draft.downloaded,
                            { draft = draft.copy(downloaded = !draft.downloaded) }, { Text(stringResource(R.string.offline_only)) })
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.Center) {
                        FilterChip(!draft.any, { draft = draft.copy(any = false) }, { Text(stringResource(R.string.all_tags)) })
                        FilterChip(draft.any, { draft = draft.copy(any = true) }, { Text(stringResource(R.string.any_tag)) })
                    }
                    Text(stringResource(R.string.tag_hint), style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 8.dp))
                    if (keys.isEmpty()) Text(stringResource(R.string.no_tags))
                }
                items(keys, key = { it }) { key ->
                    val label = names[key] ?: key
                    val included = key in draft.included
                    val excluded = key in draft.excluded
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f))
                        Text((counts[key] ?: 0).toString(), style = MaterialTheme.typography.labelMedium)
                        FilledTonalIconToggleButton(included, {
                            draft = if (it) draft.include(key) else draft.remove(key)
                        }) {
                            Icon(Icons.Rounded.Add, stringResource(R.string.include_tag, label))
                        }
                        FilledTonalIconToggleButton(excluded, {
                            draft = if (it) draft.exclude(key) else draft.remove(key)
                        }, colors = IconButtonDefaults.filledTonalIconToggleButtonColors(
                            checkedContainerColor = MaterialTheme.colorScheme.errorContainer,
                            checkedContentColor = MaterialTheme.colorScheme.onErrorContainer)) {
                            Icon(Icons.Rounded.Remove, stringResource(R.string.exclude_tag, label))
                        }
                    }
                }
            }
        }
    }
}
