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
            val sink = IntegerPcmSink(fallback, { selected, _ ->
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
        val sink = IntegerPcmSink(fallback, { _, _ -> attempts++; null }, {})
        for (encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.ENCODING_PCM_32BIT)) {
            sink.configure(format(encoding), 0, null)
            repeat(2) { assertTrue(sink.handleBuffer(ByteBuffer.allocateDirect(8), 0, 1)) }
        }
        assertEquals(1, attempts)
    }
}
