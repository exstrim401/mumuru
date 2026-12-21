package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class SleepTimerTest {
    @Test fun pauseExactlyOnceAtDeadline() {
        var now = 100L
        val timer = SleepTimer { now }
        var pauses = 0
        timer.start(1)
        val end = requireNotNull(timer.deadline.value)
        assertEquals(60L, timer.remainingSeconds(end))
        now = end - 1
        assertEquals(1L, timer.remainingSeconds(end))
        timer.expire(end) { pauses++ }
        assertEquals(0, pauses)
        now = end
        repeat(2) { timer.expire(end) { pauses++ } }
        assertNull(timer.deadline.value)
        assertEquals(1, pauses)
    }

    @Test fun staleCallbacksCannotPauseAfterReplacementOrCancellation() {
        var now = 0L
        val timer = SleepTimer { now }
        timer.start(5)
        val first = requireNotNull(timer.deadline.value)
        timer.start(1440)
        val next = requireNotNull(timer.deadline.value)
        now = next + 1
        timer.expire(first) { fail() }
        assertEquals(next, timer.deadline.value)
        timer.cancel()
        timer.expire(next) { fail() }
        assertNull(timer.deadline.value)
        for (value in listOf(0, -1, 1441)) {
            assertThrows(IllegalArgumentException::class.java) { timer.start(value) }
        }
    }
}
