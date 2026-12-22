package io.github.exstrim401.mumuru

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class AacStreamTest {
    @Test fun hlsWithoutDeclaredBitrateCountsOnlyAacPayload() {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = test.targetContext
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:2.56,\nsilent.aac\n#EXT-X-ENDLIST\n"
        // 48 kHz stereo AAC-LC: seven ADTS bytes and six payload bytes per 1024 samples.
        val frame = "fff14c8001bffc21100000001c".hexToByteArray()
        val segment = ByteArray(120 * frame.size) { frame[it % frame.size] }
        val factory = DataSource.Factory {
            ByteArrayDataSource { uri -> if (uri.lastPathSegment == "silent.aac") segment else playlist.toByteArray() }
        }
        val source = HlsMediaSource.Factory(factory).createMediaSource(MediaItem.fromUri("https://example.invalid/audio.m3u8"))
        val ready = CountDownLatch(1)
        var bitrate = 0
        val renderers = object : FlacRenderers(app, { if (it > 0 && ready.count > 0) {
            bitrate = it
            ready.countDown()
        } }) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                        enableAudioOutputPlaybackParams: Boolean) =
                object : ForwardingAudioSink(DefaultAudioSink.Builder(context).build()) {
                    override fun handleBuffer(buffer: ByteBuffer, timeUs: Long, count: Int): Boolean {
                        buffer.position(buffer.limit())
                        return true
                    }
                }
        }
        var player: ExoPlayer? = null
        try {
            test.runOnMainSync {
                player = ExoPlayer.Builder(app, renderers).build().apply {
                    setMediaSource(source)
                    prepare()
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            assertTrue("Measured $bitrate bps", bitrate in 2249..2251)
        } finally {
            test.runOnMainSync { player?.release() }
        }
    }
}
