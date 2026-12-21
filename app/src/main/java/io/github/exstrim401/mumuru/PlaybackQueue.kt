package io.github.exstrim401.mumuru

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// The UI and playback service both edit the queue on the main thread.
internal class PlaybackQueue(initial: List<String>, private val persist: (List<String>) -> Unit) {
    private val state = MutableStateFlow(initial.distinct())
    val ids = state.asStateFlow()

    private fun update(items: List<String>) {
        if (items == state.value) return
        state.value = items
        persist(items)
    }

    fun add(id: String) {
        if (id !in state.value) update(state.value + id)
    }

    fun remove(id: String) = update(state.value - id)
    fun clear() = update(emptyList())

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
            val saved = prefs.getString("ids", null)?.lines().orEmpty().filter { it.isNotEmpty() }
            return PlaybackQueue(saved) {
                prefs.edit { putString("ids", it.joinToString("\n")) }
            }.also { shared = it }
        }
    }
}
