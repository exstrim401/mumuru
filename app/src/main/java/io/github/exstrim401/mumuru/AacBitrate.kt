package io.github.exstrim401.mumuru

/** Measure compressed audio only, excluding HLS transport overhead and buffering time. */
internal class AacBitrate(private val report: (Int) -> Unit) {
    private var startUs = 0L
    private var previousUs = 0L
    private var bytes = 0L

    fun reset() {
        bytes = 0
        report(0)
    }

    fun sample(timeUs: Long, size: Int) {
        if (size <= 0) return
        if (bytes > 0 && (timeUs <= previousUs || timeUs - previousUs > 250_000)) reset()
        if (bytes == 0L) startUs = timeUs
        val elapsedUs = timeUs - startUs
        if (elapsedUs >= 1_000_000) {
            // This timestamp ends the previous frame. Count the new frame in the next window.
            report((bytes * 8_000_000L / elapsedUs).toInt())
            startUs = timeUs
            bytes = 0
        }
        bytes += size
        previousUs = timeUs
    }
}
