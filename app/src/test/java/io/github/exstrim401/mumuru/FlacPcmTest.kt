package io.github.exstrim401.mumuru

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class FlacPcmTest {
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
