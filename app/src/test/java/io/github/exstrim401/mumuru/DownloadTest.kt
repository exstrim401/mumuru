package io.github.exstrim401.mumuru

import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DownloadTest {
    @Test fun extensibleMonoPcmWithPaddingAndAncillaryChunks() {
        val wav = ByteBuffer.allocate(82).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(74).put("WAVEJUNK".toByteArray()).putInt(1).putShort(0)
            put("fmt ".toByteArray()).putInt(40).putShort(-2).putShort(1)
            putInt(96000).putInt(288000).putShort(3).putShort(24)
            putShort(22).putShort(24).putInt(4)
            putInt(1).putInt(0x00100000).putInt(0xaa000080.toInt()).putInt(0x719b3800)
            put("data".toByteArray()).putInt(3).putInt(0x123456)
        }
        val file = File.createTempFile("pcm", ".wav")
        fun parse(): WavPcm? {
            file.writeBytes(wav.array())
            return file.inputStream().use { it.channel.wavPcm() }
        }
        try {
            assertEquals(WavPcm(24, 1, 96000, 78, 3), parse())
            wav.putInt(54, 3) // IEEE float GUID
            assertNull(parse())
            wav.putInt(54, 1).putInt(74, 4) // Partial frame
            assertNull(parse())
            wav.putInt(74, -1) // Chunk larger than the file
            assertNull(parse())
        } finally {
            file.delete()
        }
    }

    @Test fun downloadHeadersFollowTheDestination() {
        val post = Request.Builder().url("https://www.patreon.com/file").build()
        val authenticated = mediaRequest(post) { "session_id=fixture" }
        assertEquals("session_id=fixture", authenticated.header("Cookie"))
        val mux = mediaRequest(authenticated.newBuilder().url("https://chunk.edgemv.mux.com/1.ts").build()) {
            error("Unexpected cookie lookup")
        }
        assertNull(mux.header("Cookie"))
        assertEquals("https://www.patreon.com/", mux.header("Referer"))
        for (host in listOf("cdn.example", "www.patreon.com.example", "notmux.com", "www.patreon.com:8443")) {
            val redirected = mediaRequest(mux.newBuilder().url("https://$host/file").build()) {
                error("Unexpected cookie lookup")
            }
            assertNull(redirected.header("Cookie"))
            assertNull(redirected.header("Referer"))
        }
    }

    @Test fun sharedNamesExcludeLinksAndPathSeparators() {
        assertEquals("Demo", safeName("Demo https://private.invalid/secret?key=value"))
        assertEquals("Mumuru", safeName("HTTPS://private.invalid/secret"))
        assertEquals("A_B", safeName("A/B"))
    }

    @Test fun storageReserveAppliesToKnownAndUnknownLengths() {
        val reserve = 16L * 1024 * 1024
        checkDownloadSpace(reserve + 100, 100)
        checkDownloadSpace(reserve + 1, -1)
        for (length in listOf(-1L, 1L, Long.MAX_VALUE)) {
            assertEquals("space", assertThrows(DownloadFailure::class.java) {
                checkDownloadSpace(reserve, length)
            }.reason)
        }
    }

    @Test fun waveSignatureTakesPriorityOverASuffix() {
        assertEquals("audio/wav", genericAudioType("RIFF1234WAVEfmt ".toByteArray(), null))
        assertEquals("audio/wav", genericAudioType("RF641234WAVE".toByteArray(), "audio/mpeg"))
    }

    @Test(expected = DownloadFailure::class)
    fun rejectHtmlWithAnAudioSuffix() {
        genericAudioType("<html>Expired link</html>".toByteArray(), "audio/wav")
    }

    @Test fun resumeRequiresExactRemainingRange() {
        assertTrue(validRange("bytes 500-999/1000", 500, 1000, 500))
        assertTrue(validRange("bytes 500-999/1000", 500, 1000, -1))
        assertFalse(validRange("bytes 499-999/1000", 500, 1000, 500))
        assertFalse(validRange("bytes 500-999/1001", 500, 1000, 500))
        assertFalse(validRange("bytes 500-999/1000", 500, 1000, 499))
        assertFalse(validRange(null, 500, 1000, 500))
        assertFalse(validRange("bytes 0-999/1000", 0, 1000, 1000))
    }
}
