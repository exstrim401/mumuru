package io.github.exstrim401.mumuru

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.TimeSource

internal const val ENCODE_WAV = "encodeWavDownloads"

internal data class WavPcm(val bits: Int, val channels: Int, val rate: Int, val offset: Long, val bytes: Long) {
    val frameSize = channels * (bits / 8)
}

private fun FileChannel.fill(buffer: ByteBuffer): Boolean {
    while (buffer.hasRemaining()) if (read(buffer) <= 0) return false
    buffer.flip()
    return true
}

// Skip ancillary chunks without allocating based on untrusted RIFF lengths.
internal fun FileChannel.wavPcm(): WavPcm? {
    val header = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
    fun readAt(pos: Long, count: Int): Boolean {
        position(pos)
        header.clear()
        header.limit(count)
        return fill(header)
    }
    fun uint() = header.int.toLong() and 0xffffffffL
    fun ushort() = header.short.toInt() and 0xffff
    if (!readAt(0, 12) || header.int != 0x46464952) return null // RIFF
    val end = uint() + 8
    if (header.int != 0x45564157 || end != size()) return null // WAVE
    var pcm: WavPcm? = null
    var pos = 12L
    var chunks = 0
    while (pos < end) {
        if (++chunks > 4096 || !readAt(pos, 8)) return null
        val type = header.int
        val length = uint()
        pos += 8
        if (pos + length > end) return null
        when (type) {
            0x20746d66 -> { // fmt
                if (pcm != null || length < 16 || !readAt(pos, minOf(length, 40).toInt())) return null
                val tag = ushort()
                val channels = ushort()
                val rate = header.int
                val byteRate = uint()
                val frameSize = ushort()
                val bits = ushort()
                if (channels !in 1..2 || rate !in 1..655350 || bits !in listOf(16, 24, 32) ||
                    frameSize != channels * (bits / 8) || byteRate != rate.toLong() * frameSize) return null
                if (tag == 0xfffe) {
                    // WAVE_FORMAT_EXTENSIBLE: require full-width PCM and standard speaker layout.
                    if (length < 40 || ushort() != 22 || ushort() != bits) return null
                    val mask = header.int
                    if (mask != 0 && mask != (if (channels == 2) 3 else 4)) return null
                    if (header.int != 1 || header.int != 0x00100000 ||
                        header.int != 0xaa000080.toInt() || header.int != 0x719b3800) return null
                } else if (tag != 1) return null
                pcm = WavPcm(bits, channels, rate, 0, 0)
            }
            0x61746164 -> { // data
                val format = pcm ?: return null
                if (format.bytes != 0L || length == 0L || length % format.frameSize != 0L) return null
                pcm = format.copy(offset = pos, bytes = length)
            }
        }
        pos += length + (length and 1L)
    }
    return pcm?.takeIf { pos == end && it.bytes > 0 }
}

internal suspend fun FileChannel.encodeFlac(
    pcm: WavPcm, fd: Int, available: () -> Long, report: suspend (Long, Long) -> Unit
): Boolean {
    position(pcm.offset)
    val block = ByteBuffer.allocateDirect(8192 * pcm.frameSize)
    val handle = NativeFlac.startEncoder(fd, pcm.bits, pcm.channels, pcm.rate, pcm.bytes / pcm.frameSize)
    if (handle == 0L) return false
    val finished: Boolean
    try {
        var processed = 0L
        var nextCheck = 0L
        var last = TimeSource.Monotonic.markNow()
        report(0, pcm.bytes)
        while (processed < pcm.bytes) {
            currentCoroutineContext().ensureActive()
            if (processed >= nextCheck) {
                checkDownloadSpace(available(), 4L * 1024 * 1024)
                nextCheck = processed + 4L * 1024 * 1024
            }
            block.clear()
            block.limit(minOf(block.capacity().toLong(), pcm.bytes - processed).toInt())
            if (!fill(block) || !NativeFlac.encode(handle, block, block.limit())) return false
            processed += block.limit()
            if (last.elapsedNow().inWholeMilliseconds >= 500) {
                report(processed, pcm.bytes)
                last = TimeSource.Monotonic.markNow()
            }
        }
    } finally {
        finished = NativeFlac.finishEncoder(handle)
    }
    return finished
}
