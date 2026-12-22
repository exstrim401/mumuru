package io.github.exstrim401.mumuru

import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.extractor.FlacStreamMetadata
import java.nio.ByteBuffer

internal object NativeFlac {
    val available = try {
        System.loadLibrary("mumuru_flac")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }
    external fun create(info: ByteArray, bits: Int, channels: Int, rate: Int): Long
    external fun decode(handle: Long, input: ByteBuffer, offset: Int, length: Int,
                        output: ByteBuffer, reset: Boolean): Int
    external fun destroy(handle: Long)
    external fun startEncoder(fd: Int, bits: Int, channels: Int, rate: Int, frames: Long): Long
    external fun encode(handle: Long, buffer: ByteBuffer, bytes: Int): Boolean
    external fun finishEncoder(handle: Long): Boolean
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class IntegerFlacRenderer(handler: Handler, listener: AudioRendererEventListener, sink: AudioSink) :
    DecoderAudioRenderer<IntegerFlacDecoder>(handler, listener, sink) {
    override fun getName() = "MumuruLibFLAC"

    override fun supportsFormatInternal(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_FLAC || !NativeFlac.available)
            return C.FORMAT_UNSUPPORTED_TYPE
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return C.FORMAT_UNSUPPORTED_DRM
        val header = format.initializationData.firstOrNull()
        if (header == null || header.size < 42 || header.decodeToString(0, 4) != "fLaC")
            return C.FORMAT_UNSUPPORTED_SUBTYPE
        val info = FlacStreamMetadata(header, 8)
        if (info.bitsPerSample !in listOf(16, 24, 32) || info.sampleRate <= 0 ||
            info.maxBlockSizeSamples < 16 || !sinkSupportsFormat(info.pcmFormat()))
            return C.FORMAT_UNSUPPORTED_SUBTYPE
        return C.FORMAT_HANDLED
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?) =
        IntegerFlacDecoder(format.initializationData.first())

    override fun getOutputFormat(decoder: IntegerFlacDecoder) = decoder.info.pcmFormat()
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun FlacStreamMetadata.pcmFormat() =
    Util.getPcmFormat(Util.getPcmEncoding(bitsPerSample), channels, sampleRate)

@androidx.annotation.OptIn(UnstableApi::class)
internal class IntegerFlacDecoder(private val header: ByteArray) :
    SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(
        arrayOfNulls(8), arrayOfNulls(8)
    ) {
    val info = FlacStreamMetadata(header, 8)
    private var handle = 0L

    override fun getName() = "libFLAC"
    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    override fun createOutputBuffer() = SimpleDecoderOutputBuffer(::releaseOutputBuffer)
    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("FLAC decode failed", error)

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): DecoderException? {
        val data = input.data ?: return DecoderException("Missing FLAC frame")
        if (handle == 0L) {
            handle = NativeFlac.create(header, info.bitsPerSample, info.channels, info.sampleRate)
            if (handle == 0L) return DecoderException("Invalid FLAC stream information")
        }
        val pcm = output.init(input.timeUs, info.maxDecodedFrameSize)
        val size = NativeFlac.decode(handle, data, data.position(), data.remaining(), pcm, reset)
        if (size !in 1..pcm.capacity()) return DecoderException("Invalid FLAC frame")
        pcm.limit(size)
        return null
    }

    override fun release() {
        // SimpleDecoder joins the worker before its native state can be destroyed.
        super.release()
        if (handle != 0L) NativeFlac.destroy(handle)
        handle = 0
    }
}
