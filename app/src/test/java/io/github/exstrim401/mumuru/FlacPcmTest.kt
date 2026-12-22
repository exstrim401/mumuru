package io.github.exstrim401.mumuru

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class FlacPcmTest {
    @Test fun monoCopiesEveryByteIntoBothChannelsWithoutConsumingInput() {
        for (width in 2..4) {
            val data = ByteArray(width * 17) { (it * 37).toByte() }
            val input = ByteBuffer.wrap(data).apply { position(width) }
            val output = ByteBuffer.allocate(input.remaining() * 2)
            duplicateMono(input, output, width)
            assertEquals(width, input.position())
            for (i in 1..16) repeat(2) {
                repeat(width) { assertEquals(data[i * width + it], output.get()) }
            }
            assertFalse(output.hasRemaining())
        }
    }

    @Test fun monoFloatAndPacked24WidenToIdenticalPcm32Channels() {
        val input = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(1f / 2147483648f).putFloat(-0.5f).apply { flip() }
        val output = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        floatToPcm32(input, output, dualMono = true)
        repeat(2) { assertEquals(1, output.int) }
        repeat(2) { assertEquals(-1073741824, output.int) }
        expandPcm24(ByteBuffer.wrap(byteArrayOf(1, 0, 0, -1, -1, -1)), output, dualMono = true)
        repeat(2) { assertEquals(256, output.int) }
        repeat(2) { assertEquals(-256, output.int) }
    }

    @Test fun floatWavPreservesQuietSamplesAndClipsWithoutWrapping() {
        val samples = floatArrayOf(-2f, -1f, -0.5f, -1f / 2147483648f, 0f, 1f / 2147483648f,
            0.5f, 1f, 2f, Float.NaN, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY)
        val expected = intArrayOf(Int.MIN_VALUE, Int.MIN_VALUE, -1073741824, -1, 0, 1,
            1073741824, Int.MAX_VALUE, Int.MAX_VALUE, 0, 0, 0)
        val input = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { input.putFloat(it) }
        input.flip()
        val output = ByteBuffer.allocate(input.remaining())
        floatToPcm32(input, output)
        assertEquals(0, input.position())
        assertEquals(ByteOrder.LITTLE_ENDIAN, output.order())
        expected.forEach { assertEquals(it, output.int) }
    }

    @Test fun allSigned24BitValuesExpandExactly() {
        val input = ByteBuffer.allocate(4096 * 3)
        val output = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (start in -8388608 until 8388608 step 4096) {
            input.clear()
            repeat(4096) {
                val value = start + it
                input.put(value.toByte()).put((value shr 8).toByte()).put((value shr 16).toByte())
            }
            input.flip()
            expandPcm24(input.asReadOnlyBuffer(), output)
            repeat(4096) {
                val actual = output.int
                if (actual != ((start + it) shl 8)) fail("Incorrect expansion for ${start + it}")
            }
        }
    }
}
