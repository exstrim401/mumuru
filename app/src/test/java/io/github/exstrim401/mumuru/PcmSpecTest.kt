package io.github.exstrim401.mumuru

import android.media.AudioFormat
import org.junit.Assert.*
import org.junit.Test

class PcmSpecTest {
    @Test fun onlyExactMatchesQualify() {
        val spec = PcmSpec(96000, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO)
        assertTrue(spec.matches(spec.copy()))
        assertFalse(spec.matches(spec.copy(rate = 48000)))
        assertFalse(spec.matches(spec.copy(encoding = AudioFormat.ENCODING_PCM_24BIT_PACKED)))
        assertFalse(spec.matches(spec.copy(mask = AudioFormat.CHANNEL_OUT_MONO)))
        val unknown = spec.copy(mask = 0)
        assertFalse(unknown.matches(unknown))
    }
}
