package io.github.exstrim401.mumuru

import android.content.Context
import android.util.Base64
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class FlacDecodeTest {
    @Test fun nativeFlac32FlushAndSeek() = runBlocking {
        // Three 4096-sample blocks. Each block changes both channels by one LSB.
        val bytes = Base64.decode("ZkxhQwAAACIQABAAAAASAAASF3AD8AAAMABoVT1xlp47+wDHcZA8hMfEhAAAKCAAAAByZWZlcmVuY2UgbGliRkxBQyAxLjUuMCAyMDI1MDIxMQAAAAD/+MseAGoAQAAAAQC/////rGv/+MseAW0BoAAAAQHf////Aqf/+MseAmQAQAAAAwC////9iRg=", Base64.DEFAULT)
        val decoder = IntegerFlacDecoder(bytes.copyOf(42))
        try {
            for (index in listOf(0, 1, 2, 0, 2)) {
                if (index == 0 || index == 2) decoder.flush()
                val input = requireNotNull(decoder.dequeueInputBuffer())
                input.timeUs = index * 4096L * 1_000_000 / 96000
                input.ensureSpaceForWrite(18)
                requireNotNull(input.data).put(bytes, 86 + index * 18, 18)
                input.flip()
                decoder.queueInputBuffer(input)
                withTimeout(3000) {
                    var frame = decoder.dequeueOutputBuffer()
                    while (frame == null) {
                        delay(1)
                        frame = decoder.dequeueOutputBuffer()
                    }
                    val data = requireNotNull(frame.data).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(4096 * 8, data.remaining())
                    val value = 0x40000001 + index
                    repeat(4096) {
                        assertEquals(value, data.int)
                        assertEquals(-value, data.int)
                    }
                    frame.release()
                }
            }
        } finally {
            decoder.release()
        }
    }

    @Test fun stereoFlacPreservesLowBitsBeforeUsb() = decode(false)
    @Test fun rejectedPackedOutputRetriesPcm32WithoutLosingLowBits() = decode(true)

    @Test fun floatWavUsesPcm32WhenFloatIsUnavailable() = decode(false, floatWav = true)
    @Test fun nativeFlac32PreservesBitsBelowFloatPrecision() = decode(false, bits = 32)
    @Test fun nativeFlac16PreservesSamples() = decode(false, bits = 16)

    private fun decode(rejectPacked: Boolean, floatWav: Boolean = false, bits: Int = 24) {
        // One second of 96 kHz FLAC: left +1, right -1 in signed PCM24. Never play it.
        val flac = "ZkxhQwAAACIQABAAAAAQAAASF3ADcAABdwBwPGDH0Jb/QXpzKhblE5S6hAAAKCAAAAByZWZlcmVuY2UgbGliRkxBQyAxLjUuMCAyMDI1MDIxMQAAAAD/+MscAEAAAAABAP////ch//jLHAFHAAAAAQD///+EFf/4yxwCTgAAAAEA////EUn/+MscA0kAAAABAP///2J9//jLHARcAAAAAQD///+79P/4yxwFWwAAAAEA////yMD/+MscBlIAAAABAP///12c//jLHAdVAAAAAQD///8uqP/4yxwIeAAAAAEA////bov/+MscCX8AAAABAP///x2///jLHAp2AAAAAQD///+I4//4yxwLcQAAAAEA////+9f/+MscDGQAAAABAP///yJe//jLHA1jAAAAAQD///9Rav/4yxwOagAAAAEA////xDb/+MscD20AAAABAP///7cC//jLHBAwAAAAAQD///9EcP/4yxwRNwAAAAEA////N0T/+MscEj4AAAABAP///6IY//jLHBM5AAAAAQD////RLP/4yxwULAAAAAEA////CKX/+MscFSsAAAABAP///3uR//jLHBYiAAAAAQD////uzf/4exwXBv+jAAAAAQD///+UYA=="
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        val file = File.createTempFile("precision", if (floatWav) ".wav" else ".flac", context.cacheDir)
        val done = CountDownLatch(1)
        var encoding = 0
        var error: Int? = null
        val sample = ByteArray(if (rejectPacked || floatWav) 8 else bits / 4)
        val requests = mutableListOf<Int>()
        var writes = 0
        val output = Proxy.newProxyInstance(AudioOutput::class.java.classLoader,
            arrayOf(AudioOutput::class.java)) { _, method, args ->
            when (method.name) {
                "getAudioSessionId" -> 1
                "getSampleRate" -> if (floatWav) 48000 else 96000
                "getPositionUs", "getBufferSizeInFrames" -> 0L
                "write" -> {
                    val data = args!![0] as ByteBuffer
                    if (writes++ == 0) {
                        data.get(sample, 0, sample.size / 2)
                        false
                    } else {
                        if (done.count > 0) data.get(sample, sample.size / 2, sample.size / 2)
                        data.position(data.limit())
                        done.countDown()
                        true
                    }
                }
                else -> null
            }
        } as AudioOutput
        val renderers = object : FlacRenderers(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                                        enableAudioOutputPlaybackParams: Boolean): AudioSink {
                val fallback = DefaultAudioSink.Builder(context).build()
                if (bits == 16) return object : ForwardingAudioSink(fallback) {
                    override fun handleBuffer(buffer: ByteBuffer, timeUs: Long, count: Int): Boolean {
                        if (done.count > 0) buffer.get(sample)
                        buffer.position(buffer.limit())
                        done.countDown()
                        return true
                    }
                }
                return IntegerPcmSink(fallback, { format, _, _ ->
                    encoding = format.pcmEncoding
                    requests.add(encoding)
                    if ((rejectPacked && encoding == C.ENCODING_PCM_24BIT) ||
                        (floatWav && encoding == C.ENCODING_PCM_FLOAT)) null else output
                }, {})
            }
        }
        var player: ExoPlayer? = null
        try {
            if (floatWav) {
                val size = 48000 * 8
                file.writeBytes(ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
                    put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
                    putInt(16).putShort(3).putShort(2).putInt(48000).putInt(size)
                    putShort(8).putShort(32).put("data".toByteArray()).putInt(size)
                    repeat(48000) { putFloat(1f / 2147483648f).putFloat(-1f / 2147483648f) }
                }.array())
            } else {
                val fixture = when (bits) {
                    // 96 kHz stereo, left/right +12345 and -12345.
                    16 -> "ZkxhQwAAACIQABAAAAAOAAAOF3AC8AAAIACyMVMbnBB8wc6PL9E8TCVlhAAAKCAAAAByZWZlcmVuY2UgbGliRkxBQyAxLjUuMCAyMDI1MDIxMQAAAAD/+MsYABQAMDkAz8d/sv/4yxgBEwAwOQDPx+jH"
                    // ±0x40000001 cannot round-trip through float32.
                    32 -> "ZkxhQwAAACIQABAAAAASAAASF3AD8AAAIAAk2fKN/5fTWpbxgTChGFQjhAAAKCAAAAByZWZlcmVuY2UgbGliRkxBQyAxLjUuMCAyMDI1MDIxMQAAAAD/+MseAGoAQAAAAQC/////rGv/+MseAW0AQAAAAQC/////BtY="
                    else -> flac
                }
                file.writeBytes(Base64.decode(fixture, Base64.DEFAULT))
            }
            test.runOnMainSync {
                player = ExoPlayer.Builder(context, renderers).build().apply {
                    addListener(object : Player.Listener {
                        override fun onPlayerError(e: PlaybackException) {
                            error = e.errorCode
                            done.countDown()
                        }
                    })
                    setMediaItem(MediaItem.fromUri(file.toUri()))
                    prepare()
                }
            }
            assertTrue(done.await(10, TimeUnit.SECONDS))
            assertNull(error)
            if (!floatWav) test.runOnMainSync {
                val active = requireNotNull(player)
                assertTrue((0 until active.rendererCount).any {
                    active.getRenderer(it).name == "MumuruLibFLAC" &&
                        active.getRenderer(it).state != androidx.media3.exoplayer.Renderer.STATE_DISABLED
                })
            }
            if (floatWav) {
                assertEquals(listOf(C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_32BIT), requests)
                assertArrayEquals(byteArrayOf(1, 0, 0, 0, -1, -1, -1, -1), sample)
            } else if (bits == 16) {
                assertArrayEquals(byteArrayOf(0x39, 0x30, -57, -49), sample)
            } else if (bits == 32) {
                assertEquals(C.ENCODING_PCM_32BIT, encoding)
                assertArrayEquals(byteArrayOf(1, 0, 0, 64, -1, -1, -1, -65), sample)
            } else if (rejectPacked) {
                assertEquals(C.ENCODING_PCM_32BIT, encoding)
                assertArrayEquals(byteArrayOf(0, 1, 0, 0, 0, -1, -1, -1), sample)
            } else {
                assertEquals(C.ENCODING_PCM_24BIT, encoding)
                assertArrayEquals(byteArrayOf(1, 0, 0, -1, -1, -1), sample)
            }
        } finally {
            test.runOnMainSync { player?.release() }
            file.delete()
        }
    }
}
