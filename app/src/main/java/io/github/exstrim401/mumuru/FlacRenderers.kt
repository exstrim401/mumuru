package io.github.exstrim401.mumuru

import android.content.Context
import android.os.Handler
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

@androidx.annotation.OptIn(UnstableApi::class)
internal open class FlacRenderers(context: Context, private val onBitrate: (Int) -> Unit = {}) :
    DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean, audioSink: AudioSink, eventHandler: Handler,
        eventListener: AudioRendererEventListener, out: ArrayList<Renderer>
    ) {
        out.add(IntegerFlacRenderer(eventHandler, eventListener, audioSink))
        out.add(object : MediaCodecAudioRenderer(context, codecAdapterFactory, mediaCodecSelector,
            enableDecoderFallback, eventHandler, eventListener, audioSink) {
            private val meter = AacBitrate(onBitrate)
            private var aac = false

            override fun onInputFormatChanged(formatHolder: FormatHolder): androidx.media3.exoplayer.DecoderReuseEvaluation? {
                meter.reset()
                aac = formatHolder.format?.sampleMimeType == MimeTypes.AUDIO_AAC
                return super.onInputFormatChanged(formatHolder)
            }

            override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
                super.onQueueInputBuffer(buffer)
                if (aac) meter.sample(buffer.timeUs, buffer.data?.remaining() ?: 0)
            }

            override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
                meter.reset()
                super.onPositionReset(positionUs, joining, sampleStreamIsResetToKeyFrame)
            }

            override fun onDisabled() {
                meter.reset()
                super.onDisabled()
            }
        })
    }
}
