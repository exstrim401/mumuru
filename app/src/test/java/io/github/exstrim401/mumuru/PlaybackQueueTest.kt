package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class PlaybackQueueTest {
    @Test fun previousIsAvailableBeforeQueuedAudioStarts() {
        val queue = PlaybackQueue(listOf("b", "c")) {}
        queue.started("a")
        assertEquals("a", queue.previousBefore("b"))
        assertEquals(listOf("b", "c"), queue.ids.value)
        queue.started("a", backFrom = "b")
        assertNull(queue.previousBefore("a"))
        assertEquals(listOf("b", "c"), queue.ids.value)
        queue.started("b")
        assertEquals(listOf("a", "b"), queue.historyBefore("c"))
        queue.clear()
        assertNull(queue.previousBefore("c"))
    }

    @Test fun queueHistoryExcludesUnrelatedPlaybackAndSurvivesRestore() {
        var history = emptyList<String>()
        var depth = 0
        val queue = PlaybackQueue(listOf("b", "c", "d"), { ids, size -> history = ids; depth = size }) {}
        queue.restoreHistory(listOf("a", "other"))
        queue.started("b")
        queue.started("c")
        val restored = PlaybackQueue(queue.ids.value) {}
        restored.restoreHistory(history, depth)
        assertEquals(listOf("a", "b"), restored.previous.value)
        restored.selectFromQueue("a")
        restored.started("a")
        assertEquals(listOf("b", "c", "d"), restored.ids.value)
        assertTrue(restored.previous.value.isEmpty())
        restored.started("b")
        restored.clear()
        assertTrue(restored.previous.value.isEmpty())
        assertNull(restored.previousBefore("b"))
    }

    @Test fun clearCutsOffPreviousEvenAfterRestartAndNewQueue() {
        var saved = emptyList<String>()
        var depth = 0
        val queue = PlaybackQueue(emptyList(), { ids, count -> saved = ids; depth = count }) {}
        queue.restoreHistory(listOf("b", "a", "unrelated"), 1)
        assertEquals("a", queue.previousBefore("b"))
        queue.clear()
        assertNull(queue.previousBefore("b"))
        assertEquals(listOf("b"), saved)
        val restored = PlaybackQueue(emptyList()) {}
        restored.restoreHistory(saved, depth)
        assertNull(restored.previousBefore("b"))
        restored.started("c")
        assertNull(restored.previousBefore("c"))
        restored.add("d")
        restored.started("d")
        assertEquals("c", restored.previousBefore("d"))
        restored.started("c", "d")
        assertNull(restored.previousBefore("c"))
    }

    @Test fun backAndForwardPreserveQueueOrder() {
        val queue = PlaybackQueue(listOf("d", "e")) {}
        queue.restoreHistory(listOf("c", "b", "a"), 2)
        queue.started("c")
        assertEquals("b", queue.previousBefore("c"))
        queue.started("b", "c")
        queue.started("a", "b")
        assertNull(queue.previousBefore("a"))
        assertEquals(listOf("b", "c", "d", "e"), queue.ids.value)
        queue.started("b")
        assertEquals("a", queue.previousBefore("b"))
        assertEquals("c", queue.nextAfter("b"))
    }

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
