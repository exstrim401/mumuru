package io.github.exstrim401.mumuru

import android.media.AudioFormat
import org.junit.Assert.*
import org.junit.Test

class SourceAudioTest {
    @Test fun usbBadgeAlwaysShowsOutputEncodingWhenMatched() {
        val usb = AudioDiagnostics.Snapshot(mode = OutputMode.MATCHED, encoding = AudioFormat.ENCODING_PCM_16BIT)
        assertEquals("USB Bit-perfect · PCM 16", usb.badge())
        assertEquals("USB Bit-perfect · PCM 24", usb.copy(encoding = AudioFormat.ENCODING_PCM_24BIT_PACKED).badge())
        assertEquals("USB Bit-perfect · PCM 32", usb.copy(encoding = AudioFormat.ENCODING_PCM_32BIT).badge())
        assertNull(usb.copy(mode = OutputMode.REQUESTED).badge())
    }

    @Test fun losslessFileDepthComesFromTheSelectedTrack() {
        val wav = SourceAudio("audio/wav", "audio/raw", AudioFormat.ENCODING_PCM_24BIT_PACKED, 96000, 2, -1)
        assertEquals("WAV", wav.name)
        assertEquals(24, wav.bits)
        assertNull(wav.copy(encoding = -1).bits)
        assertEquals("FLAC", wav.copy(container = null, codec = "audio/flac").name)
    }

    @Test fun lossyFormatsNeverShowOutputPcmDepth() {
        val mp3 = SourceAudio("audio/mpeg", "audio/mpeg", AudioFormat.ENCODING_PCM_16BIT, 44100, 2, 320000)
        assertEquals("MP3", mp3.name)
        assertNull(mp3.bits)
        val aac = mp3.copy(container = "audio/mp4", codec = "audio/mp4a-latm")
        assertEquals("MP4 / AAC", aac.name)
        assertNull(aac.bits)
    }
}
