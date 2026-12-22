package io.github.exstrim401.mumuru

import android.media.AudioFormat
import android.media.AudioManager
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(UnstableApi::class)
class UsbPrepareTest {
    @Test fun prepare24() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED)
    @Test fun prepare24At96() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000)
    @Test fun switch16To24At96() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000, switch = true)
    @Test fun prepare32() = prepare(32, AudioFormat.ENCODING_PCM_32BIT)
    @Test fun prepareUnsupportedRateWithoutPerfectMixer() =
        prepare(16, AudioFormat.ENCODING_PCM_16BIT, 44100, false)

    private fun prepare(bits: Int, encoding: Int, rate: Int = 48000, perfect: Boolean = true,
                        switch: Boolean = false) {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val attributes = androidx.media3.common.AudioAttributes.DEFAULT
        val device = manager.getAudioDevicesForAttributes(attributes.platformAudioAttributes).singleOrNull()
        assumeTrue(device != null && device.isUsbOutput() && context.prefersPerfect(device.productName.toString()))
        val spec = PcmSpec(rate, encoding, AudioFormat.CHANNEL_OUT_STEREO)
        assumeTrue((matchingMode(manager.getSupportedMixerAttributes(requireNotNull(device)), spec) != null) == perfect)
        fun silence(bits: Int, rate: Int): File {
            val stride = bits / 4
            val size = stride * rate * 2
            val file = File.createTempFile("silence", ".wav", context.cacheDir)
            file.writeBytes(ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
                putInt(16).putShort(1).putShort(2).putInt(rate).putInt(stride * rate)
                putShort(stride.toShort()).putShort(bits.toShort()).put("data".toByteArray()).putInt(size)
            }.array())
            return file
        }
        val file = silence(bits, rate)
        val first = if (switch) silence(16, 48000) else null
        val mixer = UsbMixer(context)
        var player: ExoPlayer? = null
        val ready = CountDownLatch(1)
        var failure: Int? = null
        try {
            test.runOnMainSync {
                player = ExoPlayer.Builder(context, AudioDiagnostics.renderers(context, mixer)).build().apply {
                    var switching = first != null
                    addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState != Player.STATE_READY) return
                            if (switching) {
                                switching = false
                                setMediaItem(MediaItem.fromUri(file.toUri()))
                                prepare()
                            } else ready.countDown()
                        }
                        override fun onPlayerError(error: PlaybackException) {
                            failure = error.errorCode
                            ready.countDown()
                        }
                    })
                    setMediaItem(MediaItem.fromUri((first ?: file).toUri()))
                    prepare()
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            assertNull(failure)
            val snapshot = AudioDiagnostics.snapshot()
            assertEquals(if (perfect) OutputMode.REQUESTED else OutputMode.UNSUPPORTED, snapshot.mode)
            assertEquals(encoding, snapshot.encoding)
            val preferred = manager.getPreferredMixerAttributes(attributes.platformAudioAttributes, device)
            if (perfect) assertEquals(spec, preferred?.format?.pcmSpec())
            else {
                assertNull(snapshot.badge())
                assertNull(preferred)
            }
        } finally {
            test.runOnMainSync { player?.release() }
            mixer.clear()
            AudioDiagnostics.clear()
            file.delete()
            first?.delete()
        }
    }
}
