package io.github.exstrim401.mumuru

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.round

// Scale normalized float samples once. Int conversion saturates at both rails.
internal fun floatToPcm32(input: ByteBuffer, output: ByteBuffer) {
    val samples = input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
    require(samples.remaining() % 4 == 0)
    output.clear()
    output.order(ByteOrder.LITTLE_ENDIAN)
    while (samples.hasRemaining()) {
        val sample = samples.float
        output.putInt(if (sample.isFinite()) round(sample * 2147483648f).toInt() else 0)
    }
    output.flip()
}

// Android integer PCM is little-endian. Shift each signed sample left by eight
// to preserve its normalized level, including both full-scale endpoints.
internal fun expandPcm24(input: ByteBuffer, output: ByteBuffer) {
    val samples = input.duplicate()
    require(samples.remaining() % 3 == 0)
    output.clear()
    while (samples.hasRemaining()) {
        output.put(0).put(samples.get()).put(samples.get()).put(samples.get())
    }
    output.flip()
}

/** Keep high-resolution samples out of DefaultAudioSink's PCM16 converter.
 * Mumuru plays one track at normal speed. Leave trimming, remapping, and other formats
 * to the standard sink. A failed negotiation must never consume the first buffer.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class IntegerPcmSink(
    fallback: AudioSink,
    private val open: (Format, Int) -> AudioOutput?,
    private val clear: () -> Unit
) : ForwardingAudioSink(fallback) {
    private var candidate: Format? = null
    private var output: AudioOutput? = null
    private var sessionId = C.AUDIO_SESSION_ID_UNSET
    private var playing = false
    private var volume = 1f
    private var firstUs = 0L
    private var bytes = 0L
    private var draining = false
    private var frameBytes = 0
    private var events: AudioSink.Listener? = null
    private var convertTo32 = false
    private var packed = ByteBuffer.allocateDirect(0)
    private var fallbackMode: OutputMode? = null
    private var useFallback = false

    fun fallbackReason(encoding: Int, mixerMode: OutputMode): OutputMode? {
        if (encoding != C.ENCODING_PCM_16BIT) return null
        return fallbackMode ?: mixerMode.takeIf { candidate != null && useFallback }
    }

    override fun setListener(listener: AudioSink.Listener) {
        events = listener
        super.setListener(listener)
    }

    override fun setAudioSessionId(id: Int) {
        sessionId = id
        super.setAudioSessionId(id)
    }

    override fun configure(format: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        releaseDirect()
        super.configure(format, specifiedBufferSize, outputChannels)
        candidate = format.takeIf {
            it.sampleMimeType == MimeTypes.AUDIO_RAW && it.channelCount == 2 && it.sampleRate > 0 &&
                it.encoderDelay == 0 && it.encoderPadding == 0 && outputChannels == null &&
                (it.pcmEncoding == C.ENCODING_PCM_24BIT || it.pcmEncoding == C.ENCODING_PCM_32BIT ||
                    it.pcmEncoding == C.ENCODING_PCM_FLOAT)
        }
        fallbackMode = when {
            candidate == null && (format.pcmEncoding == C.ENCODING_PCM_24BIT ||
                format.pcmEncoding == C.ENCODING_PCM_32BIT ||
                format.pcmEncoding == C.ENCODING_PCM_FLOAT) -> OutputMode.PROCESSING
            else -> null
        }
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, count: Int): Boolean {
        val format = candidate
        if (format == null || useFallback) return super.handleBuffer(buffer, presentationTimeUs, count)
        if (!buffer.hasRemaining()) return true
        if (output == null) {
            var direct = open(format, sessionId)
            if (direct == null && format.pcmEncoding != C.ENCODING_PCM_32BIT) {
                // USB devices often accept integer PCM32 but reject packed 24-bit or float.
                direct = open(format.buildUpon().setPcmEncoding(C.ENCODING_PCM_32BIT).build(), sessionId)
                convertTo32 = direct != null
            }
            if (direct == null) {
                // Retry negotiation after a seek or flush, never midway through a buffer.
                useFallback = true
                return super.handleBuffer(buffer, presentationTimeUs, count)
            }
            output = direct
            frameBytes = if (!convertTo32 && format.pcmEncoding == C.ENCODING_PCM_24BIT) 6 else 8
            firstUs = presentationTimeUs.coerceAtLeast(0)
            direct.setVolume(volume)
            events?.onAudioSessionIdChanged(direct.audioSessionId)
            if (playing) direct.play()
        }
        // Keep the decoder buffer untouched until the entire packed buffer is accepted.
        val data = if (convertTo32) {
            if (!packed.hasRemaining()) {
                val floatInput = format.pcmEncoding == C.ENCODING_PCM_FLOAT
                val size = if (floatInput) buffer.remaining() else buffer.remaining() / 3 * 4
                if (packed.capacity() < size) packed = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
                if (floatInput) floatToPcm32(buffer, packed) else expandPcm24(buffer, packed)
            }
            packed
        } else buffer
        val before = data.position()
        try {
            val consumed = requireNotNull(output).write(data, count, presentationTimeUs)
            bytes += data.position() - before
            if (data !== buffer && consumed) buffer.position(buffer.limit())
            return consumed
        } catch (e: AudioOutput.WriteException) {
            throw AudioSink.WriteException(e.errorCode, format, e.isRecoverable)
        }
    }

    private fun queuedUs(track: AudioOutput) = bytes / frameBytes * 1_000_000L / track.sampleRate

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val track = output ?: return super.getCurrentPositionUs(sourceEnded)
        return firstUs + track.positionUs.coerceIn(0, queuedUs(track))
    }

    override fun getAudioTrackBufferSizeUs(): Long {
        val track = output ?: return super.getAudioTrackBufferSizeUs()
        return track.bufferSizeInFrames * 1_000_000L / track.sampleRate
    }

    override fun hasPendingData(): Boolean {
        val track = output ?: return super.hasPendingData()
        return track.positionUs < queuedUs(track)
    }

    override fun playToEndOfStream() {
        val track = output ?: return super.playToEndOfStream()
        if (!draining && playing) {
            track.stop()
            draining = true
        }
    }

    override fun isEnded() = if (output == null) super.isEnded() else draining && !hasPendingData()

    override fun play() {
        playing = true
        super.play()
        if (!draining) output?.play()
    }

    override fun pause() {
        playing = false
        if (!draining) output?.pause()
        super.pause()
    }

    override fun setVolume(value: Float) {
        volume = value
        output?.setVolume(value)
        super.setVolume(value)
    }

    private fun releaseDirect() {
        output?.let {
            it.release()
            clear()
        }
        output = null
        convertTo32 = false
        useFallback = false
        packed.limit(0)
        bytes = 0
        draining = false
    }

    override fun flush() {
        releaseDirect()
        super.flush()
    }

    override fun reset() {
        releaseDirect()
        candidate = null
        playing = false
        super.reset()
    }

    override fun release() {
        releaseDirect()
        super.release()
    }
}
