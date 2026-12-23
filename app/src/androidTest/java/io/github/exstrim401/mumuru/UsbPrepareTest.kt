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
    @Test fun prepareMonoWavOnStereoKa13WithoutPlayback() {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        assumeTrue(context.packageName.endsWith(".rcverify"))
        val manager = context.getSystemService(AudioManager::class.java)
        val attributes = androidx.media3.common.AudioAttributes.DEFAULT.platformAudioAttributes
        val device = requireNotNull(manager.getAudioDevicesForAttributes(attributes).singleOrNull())
        val name = device.productName.toString()
        assumeTrue(device.isUsbOutput() && name.contains("KA13", ignoreCase = true) && !manager.isMusicActive)
        val profiles = manager.getSupportedMixerAttributes(device)
        val original = context.prefersPerfect(name)
        try {
            context.setPerfect(name, true)
            for (bits in listOf(32, 16, 24)) {
                val encoding = when (bits) {
                    16 -> AudioFormat.ENCODING_PCM_16BIT
                    24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                    else -> AudioFormat.ENCODING_PCM_32BIT
                }
                assertNull(matchingMode(profiles, PcmSpec(48000, encoding, AudioFormat.CHANNEL_OUT_MONO)))
                prepare(bits, encoding, mono = true, floating = bits == 32)
            }
        } finally {
            context.setPerfect(name, original)
        }
    }

    @Test fun prepare24() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED)
    @Test fun prepare24At96() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000)
    @Test fun switch16To24At96() = prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000, switch = true)
    @Test fun prepare32() = prepare(32, AudioFormat.ENCODING_PCM_32BIT)
    @Test fun prepareUnsupportedRateWithoutPerfectMixer() =
        prepare(16, AudioFormat.ENCODING_PCM_16BIT, 44100, false)

    @Test fun nativePcmFollowsCurrentRouteAutomatically() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val route = manager.getAudioDevicesForAttributes(
            androidx.media3.common.AudioAttributes.DEFAULT.platformAudioAttributes).singleOrNull()
        val jack = route != null && isJackType(route.type)
        assumeTrue(route != null && !route.isUsbOutput())
        assertEquals(if (jack) route?.id else null, manager.jackRoute()?.id)
        prepare(24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000, localDevice = route?.id)
        prepare(32, AudioFormat.ENCODING_PCM_FLOAT, localDevice = route?.id, mono = true, floating = true)
        prepare(32, AudioFormat.ENCODING_PCM_32BIT, 44100, localDevice = route?.id)
        prepare(16, AudioFormat.ENCODING_PCM_16BIT, 44100, localDevice = route?.id)
        if (jack) {
            prepare(32, AudioFormat.ENCODING_PCM_32BIT, 192000, localDevice = route?.id)
        }
    }

    private fun prepare(bits: Int, encoding: Int, rate: Int = 48000, perfect: Boolean = true,
                        switch: Boolean = false, localDevice: Int? = null, mono: Boolean = false,
                        floating: Boolean = false) {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        val manager = context.getSystemService(AudioManager::class.java)
        val attributes = androidx.media3.common.AudioAttributes.DEFAULT
        val route = manager.getAudioDevicesForAttributes(attributes.platformAudioAttributes).singleOrNull()
        assumeTrue(route != null)
        val device = requireNotNull(route)
        val spec = PcmSpec(rate, encoding, AudioFormat.CHANNEL_OUT_STEREO)
        if (localDevice != null) {
            assumeTrue(device.id == localDevice)
        } else {
            assumeTrue(device.isUsbOutput() && context.prefersPerfect(device.productName.toString()))
            assumeTrue((matchingMode(manager.getSupportedMixerAttributes(device), spec) != null) == perfect)
        }
        fun silence(bits: Int, rate: Int): File {
            val channels = if (mono) 1 else 2
            val stride = bits / 8 * channels
            val size = stride * rate * 2
            val file = File.createTempFile("silence", ".wav", context.cacheDir)
            file.writeBytes(ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
                putInt(16).putShort(if (floating) 3 else 1).putShort(channels.toShort()).putInt(rate).putInt(stride * rate)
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
            if (mono) test.sendStatus(2, android.os.Bundle().apply {
                putString("prepared", "mono $bits float=$floating: ${snapshot.format} ${snapshot.mode}")
            })
            if (localDevice != null) {
                test.sendStatus(2, android.os.Bundle().apply {
                    putString("prepared", "type=${device.type} ${snapshot.format}")
                })
                // Some devices report the routed device before play(), others only while playing.
                if (snapshot.mode == OutputMode.WIRED) {
                    assertTrue(isJackType(device.type))
                    assertTrue(snapshot.badge()?.startsWith("AudioTrack · ") == true)
                } else {
                    assertEquals(OutputMode.SYSTEM, snapshot.mode)
                    assertNull(snapshot.badge())
                }
                assertEquals(encoding, snapshot.encoding)
                assertEquals(if (mono) 1 else 2, snapshot.channels)
                assertTrue(snapshot.format?.contains("$rate Hz") == true)
                return
            }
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
