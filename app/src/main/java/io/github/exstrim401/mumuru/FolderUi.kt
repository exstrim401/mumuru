package io.github.exstrim401.mumuru

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.Serializable

internal sealed interface FolderAction : Serializable {
    data class Manage(val id: Long) : FolderAction
    data class Delete(val id: Long) : FolderAction
    data class Edit(val id: Long = 0, val tag: String? = null) : FolderAction
    data class AddTag(val tag: String) : FolderAction
}

@Composable
internal fun FolderBar(folders: List<FolderWithTags>, current: Long, select: (Long) -> Unit,
                       open: (FolderAction) -> Unit) {
    val selectedChip = remember { BringIntoViewRequester() }
    val activeModifier = Modifier.bringIntoViewRequester(selectedChip)
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(current, folders) { selectedChip.bringIntoView() }
    Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(current == MAIN_FEED, { select(MAIN_FEED) }, { Text(stringResource(R.string.feed)) },
                Modifier.testTag("folder:feed").then(if (current == MAIN_FEED) activeModifier else Modifier))
            FilterChip(current == ALL_AUDIO, { select(ALL_AUDIO) }, { Text(stringResource(R.string.all_audio)) },
                if (current == ALL_AUDIO) activeModifier else Modifier)
            for ((folder) in folders) {
                val active = folder.id == current
                val manage = { open(FolderAction.Manage(folder.id)) }
                Surface(modifier = if (active) activeModifier else Modifier, shape = FilterChipDefaults.shape,
                    color = if (active) colors.secondaryContainer else Color.Transparent,
                    contentColor = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    border = FilterChipDefaults.filterChipBorder(enabled = true, selected = active)) {
                    Row(Modifier.semantics { selected = active }.combinedClickable(
                        onLongClickLabel = stringResource(R.string.manage_folder, folder.name),
                        onLongClick = manage, onClick = { if (active) manage() else select(folder.id) })
                        .heightIn(min = FilterChipDefaults.Height).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(folder.name, Modifier.widthIn(max = 200.dp), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge)
                        if (active) Icon(Icons.Rounded.ArrowDropDown, null, Modifier.size(18.dp))
                    }
                }
            }
        }
        IconButton({ open(FolderAction.Edit()) }) {
            Icon(Icons.Rounded.Add, stringResource(R.string.new_folder))
        }
    }
}

@Composable
internal fun FolderDialog(model: MumuruModel, action: FolderAction, folders: List<FolderWithTags>,
                         names: Map<String, String>, subscribedTags: List<Set<String>>,
                         open: (FolderAction?) -> Unit) {
    val close = { open(null) }
    when (action) {
        is FolderAction.AddTag -> {
            val tag = action.tag
            AlertDialog(onDismissRequest = close,
                title = { Text(stringResource(R.string.folder_add_tag, names[tag] ?: tag)) },
                text = {
                    LazyColumn {
                        item {
                            TextButton({ open(FolderAction.Edit(tag = tag)) }) {
                                Icon(Icons.Rounded.Add, null)
                                Text(stringResource(R.string.new_folder))
                            }
                        }
                        items(folders, key = { it.folder.id }) { (folder, tags) ->
                            ListItem(headlineContent = { Text(folder.name) },
                                trailingContent = { if (tag in tags) Icon(Icons.Rounded.Check, null) },
                                modifier = Modifier.clickable(enabled = tag !in tags) {
                                    model.addFolderTag(folder.id, tag)
                                    close()
                                })
                        }
                    }
                }, confirmButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
        }
        is FolderAction.Edit -> {
            val initial = folders.find { it.folder.id == action.id }
            FolderEditor(initial, action.tag, folders, names, subscribedTags, close) { name, hide, tags ->
                model.saveFolder(action.id, name, hide, tags)
                close()
            }
        }
        is FolderAction.Manage -> {
            val index = folders.indexOfFirst { it.folder.id == action.id }
            val folder = folders.getOrNull(index)?.folder ?: return
            AlertDialog(onDismissRequest = close, title = { Text(folder.name) }, text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TextButton({ open(FolderAction.Edit(folder.id)) }) { Text(stringResource(R.string.edit_folder)) }
                    if (index > 0) TextButton({ model.moveFolder(folder.id, -1); close() }) {
                        Text(stringResource(R.string.folder_left))
                    }
                    if (index < folders.lastIndex) TextButton({ model.moveFolder(folder.id, 1); close() }) {
                        Text(stringResource(R.string.folder_right))
                    }
                    TextButton({ open(FolderAction.Delete(folder.id)) }) {
                        Text(stringResource(R.string.folder_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }, confirmButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
        }
        is FolderAction.Delete -> {
            val folder = folders.find { it.folder.id == action.id }?.folder ?: return
            AlertDialog(onDismissRequest = close,
                text = { Text(stringResource(R.string.folder_confirm_delete, folder.name)) },
                confirmButton = {
                    TextButton({ model.deleteFolder(folder.id); close() }) {
                        Text(stringResource(R.string.folder_delete), color = MaterialTheme.colorScheme.error)
                    }
                }, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FolderEditor(initial: FolderWithTags?, tag: String?, folders: List<FolderWithTags>,
                         names: Map<String, String>, subscribedTags: List<Set<String>>, close: () -> Unit,
                         save: (String, Boolean, Set<String>) -> Unit) {
    val original = initial?.tags ?: setOfNotNull(tag)
    var name by rememberSaveable { mutableStateOf(initial?.folder?.name.orEmpty()) }
    var hide by rememberSaveable { mutableStateOf(initial?.folder?.hideFromFeed ?: true) }
    var selected by rememberSaveable { mutableStateOf(original.toSet()) }
    var query by rememberSaveable { mutableStateOf("") }
    val counts = remember(subscribedTags) { subscribedTags.flatten().groupingBy { it }.eachCount() }
    val keys = remember(counts, original, query) { tagKeys(counts, original, query) }
    val total = remember(subscribedTags, selected) { subscribedTags.count { it.any(selected::contains) } }
    val title = name.trim()
    val taken = title.equals(stringResource(R.string.feed), true) ||
        title.equals(stringResource(R.string.all_audio), true) ||
        folders.any { it.folder.id != initial?.folder?.id && title.equals(it.folder.name, true) }

    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(if (initial == null) R.string.new_folder else R.string.edit_folder),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Button({ save(title, hide, selected) }, enabled = title.isNotEmpty() && !taken && selected.isNotEmpty()) {
                    Text(stringResource(if (initial == null) R.string.folder_create else R.string.folder_save))
                }
            }
            Text(stringResource(R.string.folder_count, total), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary)
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 12.dp)) {
                item {
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.folder_name)) }, isError = taken,
                        supportingText = if (taken) ({ Text(stringResource(R.string.folder_name_taken)) }) else null)
                    Row(Modifier.fillMaxWidth().toggleable(hide, role = Role.Switch) { hide = it }
                        .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.hide_from_feed), Modifier.weight(1f))
                        Switch(hide, onCheckedChange = null)
                    }
                    Text(stringResource(R.string.folder_hint), style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (key in selected) InputChip(true, { selected = selected - key },
                            { Text(names[key] ?: key) }, trailingIcon = { Icon(Icons.Rounded.Close, null, Modifier.size(16.dp)) })
                    }
                }
                item {
                    TagSearch(query) { query = it }
                    if (keys.isEmpty()) Text(stringResource(R.string.no_tags))
                }
                items(keys, key = { it }) { key ->
                    val checked = key in selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox) {
                        selected = if (it) selected + key else selected - key
                    }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked, onCheckedChange = null)
                        Text(names[key] ?: key, Modifier.weight(1f).padding(horizontal = 12.dp))
                        Text((counts[key] ?: 0).toString(), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}
