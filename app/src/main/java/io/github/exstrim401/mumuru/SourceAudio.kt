package io.github.exstrim401.mumuru

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.media3.common.C
import java.text.NumberFormat

/** Metadata from the selected file track, before decoding and output conversion. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal data class SourceAudio(
    val container: String?, val codec: String?, val encoding: Int,
    val sampleRate: Int, val channels: Int, val averageBitrate: Int, val streaming: Boolean = false,
    val currentBitrate: Int = 0
) {
    val isAac get() = codec == "audio/mp4a-latm" || codec == "audio/aac"

    // HLS track metadata may omit fields that were already reported by the decoder input.
    fun withAacDetails(other: SourceAudio?): SourceAudio {
        if (!isAac || other?.isAac != true) return this
        return copy(
            sampleRate = if (sampleRate > 0) sampleRate else other.sampleRate,
            channels = if (channels > 0) channels else other.channels,
            averageBitrate = if (averageBitrate > 0) averageBitrate else other.averageBitrate
        )
    }

    val name: String? get() {
        val audio = when (codec) {
            "audio/mpeg" -> "MP3"
            "audio/mp4a-latm", "audio/aac" -> "AAC"
            "audio/raw" -> "PCM"
            "audio/opus" -> "Opus"
            "audio/vorbis" -> "Vorbis"
            else -> codec?.substringAfter('/')?.uppercase()
        }
        return when (container) {
            "audio/wav", "audio/x-wav", "audio/wave" -> "WAV"
            "audio/mp4", "audio/x-m4a", "video/mp4" -> listOfNotNull("MP4", audio).distinct().joinToString(" / ")
            "audio/ogg", "application/ogg" -> listOfNotNull("Ogg", audio).joinToString(" / ")
            "audio/flac" -> "FLAC"
            else -> audio ?: container?.substringAfter('/')?.uppercase()
        }
    }

    val bits: Int? get() {
        if (codec !in listOf("audio/raw", "audio/flac", "audio/alac")) return null
        return when (encoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 16
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
            C.ENCODING_PCM_DOUBLE -> 64
            else -> null
        }
    }

    @Composable
    fun label(): String {
        val locale = LocalConfiguration.current.locales[0]
        val precision = bits?.let {
            val floating = encoding == C.ENCODING_PCM_FLOAT || encoding == C.ENCODING_PCM_DOUBLE
            stringResource(if (floating) R.string.source_float else R.string.source_bits, it)
        } ?: currentBitrate.takeIf { it > 0 }?.let {
            stringResource(R.string.source_bitrate, (it + 500L) / 1000)
        } ?: averageBitrate.takeIf { it > 0 && codec != "audio/raw" }?.let {
            stringResource(R.string.source_bitrate, it / 1000)
        }
        val rate = sampleRate.takeIf { it > 0 }?.let {
            stringResource(R.string.source_khz, NumberFormat.getNumberInstance(locale).format(it / 1000.0))
        }
        val layout = when (channels) {
            1 -> stringResource(R.string.mono)
            2 -> stringResource(R.string.stereo)
            in 3..Int.MAX_VALUE -> stringResource(R.string.source_channels, channels)
            else -> null
        }
        return listOfNotNull(name, precision, rate, layout).joinToString(" · ").ifBlank { stringResource(R.string.unknown) }
    }
}
