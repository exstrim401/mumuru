package io.github.exstrim401.mumuru

import android.media.AudioFormat
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

@androidx.annotation.OptIn(UnstableApi::class)
class IntegerPcmTest {
    private inline fun <reified T> fake(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            call(method.name, args ?: emptyArray())
        } as T

    private fun format(encoding: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setSampleRate(48000).setChannelCount(2).setPcmEncoding(encoding).build()

    @Test fun originalBytesReachOutputAcrossPartialWritesAndSeeks() {
        for ((encoding, stride) in listOf(AudioFormat.ENCODING_PCM_24BIT_PACKED to 6,
            AudioFormat.ENCODING_PCM_32BIT to 8)) {
            val recorded = ByteArrayOutputStream()
            var head = 0L
            var releases = 0
            val fallback = fake<AudioSink> { method, _ ->
                check(method != "handleBuffer")
                null
            }
            val sink = IntegerPcmSink(fallback, { selected, _, _ ->
                assertEquals(encoding, selected.pcmEncoding)
                head = 0
                fake<AudioOutput> { method, args ->
                    when (method) {
                        "write" -> {
                            val buffer = args[0] as ByteBuffer
                            val part = ByteArray(minOf(buffer.remaining(), stride * 7))
                            buffer.get(part)
                            recorded.write(part)
                            !buffer.hasRemaining()
                        }
                        "getAudioSessionId" -> 1
                        "getSampleRate" -> 48000
                        "getPositionUs" -> head
                        else -> null
                    }
                }
            }, { releases++ })
            sink.configure(format(encoding), 0, null)
            val data = ByteArray(stride * 480) { (it * 73 + 17).toByte() }
            for (start in listOf(0L, 15_000_000L)) {
                val buffer = ByteBuffer.allocateDirect(data.size).put(data).apply { flip() }
                recorded.reset()
                while (buffer.hasRemaining()) sink.handleBuffer(buffer, start, 1)
                assertArrayEquals(data, recorded.toByteArray())
                assertEquals(start, sink.getCurrentPositionUs(false))
                sink.play()
                head = 5000
                assertEquals(start + 5000, sink.getCurrentPositionUs(false))
                sink.playToEndOfStream()
                assertFalse(sink.isEnded)
                head = 10000
                assertTrue(sink.isEnded)
                sink.pause()
                sink.flush()
            }
            assertEquals(2, releases)
        }
    }

    @Test fun monoNegotiationPreservesTimingAndPartialWrites() {
        for (channels in 1..2) {
            val recorded = ByteArrayOutputStream()
            val sink = IntegerPcmSink(fake<AudioSink> { method, _ ->
                check(method != "handleBuffer")
                null
            }, { target, _, usbOnly ->
                assertEquals(target.channelCount == 2, usbOnly)
                if (target.channelCount != channels || target.pcmEncoding != AudioFormat.ENCODING_PCM_32BIT) null
                else fake<AudioOutput> { method, args ->
                    when (method) {
                        "getSampleRate" -> 48000
                        "getAudioSessionId" -> 1
                        "getPositionUs" -> 100000L
                        "write" -> {
                            val buffer = args[0] as ByteBuffer
                            val part = ByteArray(4 * channels)
                            buffer.get(part)
                            recorded.write(part)
                            !buffer.hasRemaining()
                        }
                        else -> null
                    }
                }
            }, {})
            sink.configure(format(AudioFormat.ENCODING_PCM_24BIT_PACKED).buildUpon().setChannelCount(1).build(), 0, null)
            val data = ByteBuffer.wrap(byteArrayOf(1, 0, 0, -1, -1, -1))
            assertFalse(sink.handleBuffer(data, 0, 1))
            assertEquals(0, data.position())
            assertTrue(sink.handleBuffer(data, 0, 1))
            assertEquals(41L, sink.getCurrentPositionUs(false))
            val result = ByteBuffer.wrap(recorded.toByteArray()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            repeat(channels) { assertEquals(256, result.int) }
            repeat(channels) { assertEquals(-256, result.int) }
            assertFalse(result.hasRemaining())
        }
    }

    @Test fun rejectionAndUnsupportedFormatsUseUntouchedFallbackBuffers() {
        var attempts = 0
        val fallback = fake<AudioSink> { method, args ->
            if (method == "handleBuffer") {
                val buffer = args[0] as ByteBuffer
                assertEquals(0, buffer.position())
                buffer.position(buffer.limit())
                true
            } else null
        }
        val sink = IntegerPcmSink(fallback, { _, _, _ -> attempts++; null }, {})
        for (encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.ENCODING_PCM_32BIT)) {
            sink.configure(format(encoding), 0, null)
            repeat(2) { assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(8), 0, 1)) }
        }
        // Float tries native and PCM32; integer PCM32 only needs one attempt.
        assertEquals(3, attempts)
    }
}
