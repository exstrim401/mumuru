package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
    private val first = Entry(Episode("first", "a", "One", "A", "", 0, byteArrayOf()),
        true, 0, null, null, 10, null, 120_000, 0)
    private val second = first.copy(favoriteSince = 20, duration = 60_000, lastPlayed = 100, completedCount = 3)
    private val third = first.copy(favoriteSince = null, duration = null, lastPlayed = 200, completedCount = 1)

    @Test fun filtersIncludeOnlyNeverPlayedRecordings() {
        assertTrue(first.unplayed)
        assertFalse(first.copy(position = 1234).unplayed)
        assertFalse(first.copy(lastPlayed = 1234).unplayed)
        assertFalse(second.unplayed)
    }

    @Test fun unknownValuesSortLast() {
        val items = listOf(first, second, third)
        assertEquals(listOf(second, first, third), FavoriteOrder.ADDED.sorted(items))
        assertEquals(listOf(third, second, first), FavoriteOrder.RECENT.sorted(items))
        assertEquals(listOf(second, third, first), FavoriteOrder.PLAYS.sorted(items))
        assertEquals(listOf(second, first, third), FavoriteOrder.SHORTEST.sorted(items))
        assertEquals(listOf(first, second, third), FavoriteOrder.LONGEST.sorted(items))
    }

    @Test fun podcastDurations() {
        assertEquals(3_723_000L, durationMillis("1:02:03"))
        assertEquals(3_723_000L, durationMillis("62:03"))
        assertEquals(3_723_000L, durationMillis("3723"))
        listOf("0", "", "3:60", "0:78:01", "-4", "x", "1:1:1:1").forEach {
            assertNull(durationMillis(it))
        }
    }
}
