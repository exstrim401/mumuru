package io.github.exstrim401.mumuru

import android.text.format.DateUtils
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun SleepTimerButton(timer: SleepTimer = sleepTimer, open: () -> Unit) {
    val end by timer.deadline.collectAsStateWithLifecycle()
    val label = stringResource(R.string.sleep_timer)
    val deadline = end
    if (deadline == null) {
        IconButton(open) { Icon(Icons.Rounded.Bedtime, label) }
    } else {
        val seconds by produceState(timer.remainingSeconds(deadline), deadline) {
            do {
                value = timer.remainingSeconds(deadline)
                delay(1000)
            } while (value > 0)
        }
        TextButton(open, colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) {
            Icon(Icons.Rounded.Bedtime, label, Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
            Text(DateUtils.formatElapsedTime(seconds))
        }
    }
}

@Composable
internal fun SleepTimerDialog(timer: SleepTimer = sleepTimer, close: () -> Unit) {
    val deadline by timer.deadline.collectAsStateWithLifecycle()
    var custom by rememberSaveable { mutableStateOf("") }
    val minutes = custom.toIntOrNull()?.takeIf { it in 1..1440 }
    fun start(value: Int) {
        timer.start(value)
        close()
    }
    AlertDialog(onDismissRequest = close,
        title = { Text(stringResource(R.string.sleep_timer)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.sleep_hint))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (value in listOf(5, 10, 15, 20, 30, 45, 60, 90, 120)) {
                        SuggestionChip({ start(value) }, { Text(stringResource(R.string.sleep_minutes, value)) })
                    }
                }
                OutlinedTextField(custom, { if (it.length <= 4 && it.all(Char::isDigit)) custom = it },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text(stringResource(R.string.sleep_custom)) },
                    isError = custom.isNotEmpty() && minutes == null)
                if (deadline != null) TextButton({ timer.cancel(); close() }) {
                    Text(stringResource(R.string.sleep_stop))
                }
            }
        },
        confirmButton = {
            TextButton({ minutes?.let(::start) }, enabled = minutes != null) {
                Text(stringResource(R.string.sleep_start))
            }
        },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
