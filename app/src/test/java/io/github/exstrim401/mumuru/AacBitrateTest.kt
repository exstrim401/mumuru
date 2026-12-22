package io.github.exstrim401.mumuru

import org.junit.Assert.assertEquals
import org.junit.Test

class AacBitrateTest {
    @Test fun countsOnlyFramesInsideEachWindow() {
        val rates = mutableListOf<Int>()
        val meter = AacBitrate { rates.add(it) }
        repeat(50) { meter.sample(it * 20_000L, 320) }
        repeat(50) { meter.sample(1_000_000L + it * 20_000L, 480) }
        meter.sample(2_000_000L, 256)
        assertEquals(listOf(128000, 192000), rates)
    }

    @Test fun seekAndDiscontinuitiesDiscardOldSamples() {
        val rates = mutableListOf<Int>()
        val meter = AacBitrate { rates.add(it) }
        meter.sample(0, 5000)
        meter.sample(6_000_000, 5000)
        meter.sample(0, 5000)
        meter.reset()
        repeat(51) { meter.sample(it * 20_000L, 240) }
        assertEquals(listOf(0, 0, 0, 96000), rates)
    }
}
