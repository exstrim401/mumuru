package io.github.exstrim401.mumuru

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// The UI and playback service both edit the queue on the main thread.
internal class PlaybackQueue(
    initial: List<String>,
    private val saveHistory: (List<String>, Int) -> Unit = { _, _ -> },
    private val persist: (List<String>) -> Unit
) {
    private val state = MutableStateFlow(initial.distinct())
    val ids = state.asStateFlow()
    private var currentId: String? = null
    var restoreCurrent = true
        private set
    private val played = MutableStateFlow<List<String>>(emptyList())
    val previous = played.asStateFlow()
    private var selectedPrevious: String? = null

    fun selectFromQueue(id: String) {
        selectedPrevious = id.takeIf { it in played.value }
    }

    fun restoreHistory(items: List<String>, queueDepth: Int = 0) {
        if (currentId != null) return
        currentId = items.firstOrNull()
        played.value = items.drop(1).take(queueDepth).asReversed()
    }

    // ExoPlayer selects the new item before it can play. Preview the transition
    // without consuming the queued item until playback actually starts.
    fun historyBefore(current: String?): List<String> {
        val last = currentId ?: return emptyList()
        return when {
            current == last -> played.value
            current != null && current in state.value -> (played.value + last).takeLast(99)
            else -> emptyList()
        }
    }

    fun previousBefore(current: String?) = historyBefore(current).lastOrNull()

    private fun saveQueueHistory() {
        saveHistory(listOfNotNull(currentId) + played.value.asReversed(), played.value.size)
    }

    fun started(id: String, backFrom: String? = null) {
        val current = currentId
        val returning = selectedPrevious == id
        selectedPrevious = null
        if (current == id) {
            remove(id)
            return
        }
        val past = played.value
        val back = backFrom != null && backFrom == current && past.lastOrNull() == id
        currentId = id
        restoreCurrent = true
        if (current != null && (back || returning) && id in past) {
            val index = past.lastIndexOf(id)
            val forward = past.drop(index + 1) + current
            played.value = past.take(index)
            update((forward + (state.value - id)).distinct())
        } else {
            played.value = if (id in state.value && current != null)
                (past + current).takeLast(99) else emptyList()
            remove(id)
        }
        saveQueueHistory()
    }

    // A selected item stays in the queue until playback actually starts.
    fun nextAfter(current: String?): String? =
        if (current == null) null else ids.value.firstOrNull { it != current }

    private fun update(items: List<String>) {
        if (items == state.value) return
        state.value = items
        persist(items)
    }

    fun add(id: String) {
        if (id !in state.value) update(state.value + id)
    }

    fun remove(id: String) = update(state.value - id)
    fun clearAll() {
        currentId = null
        restoreCurrent = false
        clear()
    }

    fun clear() {
        selectedPrevious = null
        update(emptyList())
        played.value = emptyList()
        saveQueueHistory()
    }

    fun move(id: String, offset: Int) {
        val items = state.value.toMutableList()
        val index = items.indexOf(id)
        if (index < 0 || index + offset !in items.indices) return
        items.removeAt(index)
        items.add(index + offset, id)
        update(items)
    }

    companion object {
        private var shared: PlaybackQueue? = null

        fun get(context: Context): PlaybackQueue {
            shared?.let { return it }
            val prefs = context.applicationContext.getSharedPreferences("playback_queue", Context.MODE_PRIVATE)
            // Episode IDs are hashes. Never store media URLs or titles here.
            fun read(key: String) = prefs.getString(key, null)?.lines().orEmpty().filter { it.isNotEmpty() }
            fun save(key: String, ids: List<String>) = prefs.edit { putString(key, ids.joinToString("\n")) }
            return PlaybackQueue(read("ids"), { history, depth ->
                prefs.edit {
                    putString("history", history.joinToString("\n"))
                    putInt("queueDepth", depth)
                }
            }, { save("ids", it) }).also {
                val history = read("history")
                // A missing preference predates the queue; an explicitly empty one means Clear.
                it.restoreCurrent = !prefs.contains("history") || history.isNotEmpty()
                it.restoreHistory(history, prefs.getInt("queueDepth", 0))
                shared = it
            }
        }
    }
}
