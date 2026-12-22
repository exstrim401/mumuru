package io.github.exstrim401.mumuru

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.core.content.edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.text.NumberFormat
import androidx.core.net.toUri
import kotlinx.coroutines.*

@Composable
internal fun StorageSettings(entries: List<Entry>) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val files = entries.mapNotNull { it.local }
    var saved by remember { mutableStateOf<Long?>(null) }
    var cached by remember { mutableStateOf<Long?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(files) {
        saved = withContext(Dispatchers.IO) {
            runCatching {
                files.sumOf { uri ->
                    val length = app.contentResolver.openFileDescriptor(uri.toUri(), "r")?.use { it.statSize }
                    requireNotNull(length?.takeIf { it >= 0 })
                }
            }.getOrNull()
        }
    }
    LaunchedEffect(clearing) {
        while (!clearing) {
            cached = withContext(Dispatchers.IO) { runCatching { StreamCache.size(app) }.getOrNull() }
            delay(2000)
        }
    }
    val unknown = stringResource(R.string.unavailable)
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 } }
    val units = listOf(stringResource(R.string.bytes_unit), stringResource(R.string.kib),
        stringResource(R.string.mib), stringResource(R.string.gib))
    fun size(bytes: Long?): String {
        if (bytes == null) return unknown
        var value = bytes.toDouble()
        var index = 0
        while (value >= 1024 && index < units.lastIndex) {
            value /= 1024
            index++
        }
        return "${number.format(value)} ${units[index]}"
    }
    HorizontalDivider()
    ListItem(headlineContent = { Text(stringResource(R.string.downloads)) },
        trailingContent = { Text(size(saved)) })
    val prefs = remember(app) { app.getSharedPreferences("library", 0) }
    var encode by remember { mutableStateOf(prefs.getBoolean(ENCODE_WAV, false)) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.encode_wav)) },
        supportingContent = { Text(stringResource(R.string.encode_wav_details)) },
        trailingContent = { Switch(checked = encode, onCheckedChange = null) },
        modifier = Modifier.toggleable(encode, role = Role.Switch) {
            prefs.edit { putBoolean(ENCODE_WAV, it) }
            encode = it
        }
    )
    val enabled = !clearing && (cached ?: 0) > 0
    ListItem(headlineContent = { Text(stringResource(R.string.stream_cache)) },
        supportingContent = {
            Column {
                Text(stringResource(R.string.cache_usage, size(cached), size(STREAM_LIMIT)))
                if (failed) Text(stringResource(R.string.cache_error), color = MaterialTheme.colorScheme.error)
            }
        },
        trailingContent = {
            TextButton({ confirm = true }, enabled = enabled) { Text(stringResource(R.string.clear_cache)) }
        })
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.clear_stream_cache)) },
        text = { Text(stringResource(R.string.cache_explanation)) },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton({
                confirm = false
                clearing = true
                scope.launch {
                    failed = withContext(Dispatchers.IO) { runCatching { StreamCache.clear(app) }.isFailure }
                    clearing = false
                }
            }) { Text(stringResource(R.string.clear_cache)) }
        })
}
