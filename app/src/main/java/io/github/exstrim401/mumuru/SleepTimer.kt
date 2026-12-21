package io.github.exstrim401.mumuru

import android.app.AlarmManager
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest

// The player and UI share a process. Only the playback service schedules expiry.
internal class SleepTimer(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private val target = MutableStateFlow<Long?>(null)
    val deadline = target.asStateFlow()

    fun start(minutes: Int) {
        require(minutes in 1..1440)
        target.value = now() + minutes * 60_000L
    }

    fun cancel() { target.value = null }

    fun remainingSeconds(end: Long) = ((end - now()).coerceAtLeast(0) + 999) / 1000

    fun expire(end: Long, pause: () -> Unit) {
        if (now() >= end && target.compareAndSet(end, null)) pause()
    }

    suspend fun monitor(alarms: AlarmManager, pause: () -> Unit) {
        deadline.collectLatest { end ->
            if (end == null) return@collectLatest
            // Listener alarms are process-local and need no exact-alarm permission.
            val alarm = AlarmManager.OnAlarmListener { expire(end, pause) }
            try {
                alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, end, "Mumuru sleep", alarm, null)
            } catch (_: SecurityException) {
                // Keep the service countdown on devices that restrict listener alarms.
            }
            try {
                while (true) {
                    val remaining = end - now()
                    if (remaining <= 0) break
                    delay(remaining.coerceAtMost(10_000L))
                }
                expire(end, pause)
            } finally {
                alarms.cancel(alarm)
            }
        }
    }
}

internal val sleepTimer = SleepTimer()
