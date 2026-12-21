package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    @Test fun orderSurvivesRestoreAndPlayingOutOfOrder() {
        var saved = emptyList<String>()
        val queue = PlaybackQueue(saved) { saved = it }
        listOf("a", "b", "c", "b").forEach(queue::add)
        queue.move("c", -1)
        queue.move("a", -1)
        queue.move("missing", 1)
        assertEquals(listOf("a", "c", "b"), saved)
        val restored = PlaybackQueue(saved) { saved = it }
        restored.remove("c")
        assertEquals(listOf("a", "b"), saved)
        restored.move("a", 1)
        assertEquals("b", restored.ids.value.first())
        restored.clear()
        assertTrue(saved.isEmpty())
    }
}
