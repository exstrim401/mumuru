package io.github.exstrim401.mumuru

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import androidx.media3.exoplayer.MetadataRetriever
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit

class DownloadDeviceTest {
    private fun wav(size: Int, bits: Int = 16, floating: Boolean = false) = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray())
        putInt(16).putShort(if (floating) 3 else 1).putShort(2).putInt(48000)
        putInt(48000 * bits / 4).putShort((bits / 4).toShort()).putShort(bits.toShort())
        put("data".toByteArray()).putInt(size)
        repeat(size) { put((it % 251).toByte()) }
    }.array()

    @Test fun resumeAfterInterruption() = exercise("resume")
    @Test fun restartOnChangedEntity() = exercise("replace")
    @Test fun cancelDeletesPendingMedia() = exercise("cancel")
    @Test fun sameTitleProducesSeparateFiles() = exercise("collision")
    @Test fun binaryOctetStreamPreservesWaveHeader() = exercise("binary")
    @Test fun insufficientSpacePreservesPartialForRetry() = exercise("space")
    @Test fun inaccessibleLinkPreservesPartialForRetry() = exercise("access")
    @Test fun transientServerFailurePreservesPartialForRetry() = exercise("server")
    @Test fun recoverPublishedFileWithoutNetwork() = exercise("published")
    @Test fun resumeAndEncode16() = exercise("encode16")
    @Test fun resumeAndEncode24() = exercise("encode24")
    @Test fun resumeAndEncode32() = exercise("encode32")
    @Test fun keepFloatWav() = exercise("float")
    @Test fun keepWavWhenEncodingRunsOutOfSpace() = exercise("encodeSpace")
    @Test fun interruptedEncodingReusesDownloadedWave() = exercise("encodeInterrupted")

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun exercise(scenario: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        val dao = db.dao()
        val id = UUID.randomUUID().toString()
        val item = Episode(id, "fixture", "$id / demo: title", "Mumuru test", "", 0,
            Addresses.seal("https://example.invalid/test.wav"))
        val bits = if (scenario == "float") 32 else scenario.removePrefix("encode").toIntOrNull() ?: 16
        val original = wav(65536 * (bits / 4), bits, scenario == "float")
        val changed = original.clone().also { it[50] = 41 }
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            calls++
            val replacing = calls > 1 && scenario == "replace"
            val source = if (replacing) changed else original
            val range = request.header("Range")
            if (calls == 2) {
                assertEquals("\"v1\"", request.header("If-Range"))
                assertNotNull(range)
            }
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .header("ETag", if (replacing) "\"v2\"" else "\"v1\"")
                .code(when {
                    calls == 2 && scenario == "access" -> 403
                    calls == 2 && scenario == "server" -> 503
                    start == 0 -> 200
                    else -> 206
                })
                .apply {
                    if (start > 0) header("Content-Range", "bytes $start-${source.lastIndex}/${source.size}")
                }
                .body(source.copyOfRange(start, source.size).toResponseBody(
                    (if (scenario == "binary") "binary/octet-stream" else "audio/wav").toMediaType()))
                .build()
        }.build()
        var encoding = false
        val storage = AudioDownload(db, context, client,
            encodeWav = scenario.startsWith("encode") || scenario == "float",
            encodingProgress = { _, _ ->
                if (!encoding && scenario == "encodeInterrupted") {
                    encoding = true
                    throw kotlinx.coroutines.CancellationException()
                }
                encoding = true
            }) {
            if (scenario == "space" && calls == 2 || scenario == "encodeSpace" && encoding) 0L else Long.MAX_VALUE
        }
        try {
            dao.save(listOf(item))
            dao.initialize(listOf(Listening(id, true, 240)))
            try {
                runBlocking { storage.fetch(item) { _, _ -> throw IOException("test interruption") } }
                fail("Expected interruption")
            } catch (_: IOException) {
                assertNotNull(dao.partial(id))
            }
            val part = requireNotNull(dao.partial(id))
            assertNotEquals("\"v1\"", part.etag)
            val pending = part.uri.toUri()
            if (scenario == "cancel") {
                storage.discard(id)
                assertNull(dao.partial(id))
                resolver.query(pending, arrayOf("_id"), null, null, null)?.use { assertFalse(it.moveToFirst()) }
                return
            }
            val retry = scenario in listOf("space", "access", "server")
            if (retry) {
                val failure = runCatching { runBlocking { storage.fetch(item) { _, _ -> } } }.exceptionOrNull()
                if (scenario == "server") assertTrue(failure is IOException)
                else assertEquals(scenario, (failure as DownloadFailure).reason)
                assertEquals(part, dao.partial(id))
                assertNull(runBlocking { dao.entry(id) }?.local)
            }
            if (scenario == "encodeInterrupted") {
                val failure = runCatching { runBlocking { storage.fetch(item) { _, _ -> } } }.exceptionOrNull()
                assertTrue(failure is kotlinx.coroutines.CancellationException)
                assertNull(dao.partial("encoding:$id"))
                assertEquals(part.uri, dao.partial(id)?.uri)
                assertNull(runBlocking { dao.entry(id) }?.local)
            }
            runBlocking { storage.fetch(item) { _, _ -> } }
            assertEquals(if (scenario == "replace" || retry) 3 else 2, calls)
            assertNull(dao.partial(id))
            val entry = requireNotNull(runBlocking { dao.entry(id) })
            val uri = requireNotNull(entry.local).toUri()
            if (scenario == "published") {
                // Simulate process death after MediaStore publication but before the Room transaction.
                dao.detach(id, part.uri)
                dao.save(part)
                runBlocking { AudioDownload(db, context, client).fetch(item.copy(audio = byteArrayOf())) { _, _ -> fail() } }
                assertEquals(2, calls)
                assertNull(dao.partial(id))
                assertEquals(part.uri, runBlocking { dao.entry(id) }?.local)
            }
            assertEquals(uri, entry.mediaItem().localConfiguration?.uri)
            if (scenario == "published") {
                val mux = entry.copy(episode = item.copy(source = "patreon:fixture",
                    audio = Addresses.seal("patreon:123:456.m3u8:/cw/creator")))
                val offline = requireNotNull(mux.mediaItem().localConfiguration)
                assertEquals(uri, offline.uri)
                assertNull(offline.mimeType)
                assertEquals(androidx.media3.common.MimeTypes.APPLICATION_M3U8,
                    mux.copy(local = null).mediaItem().localConfiguration?.mimeType)
            }
            if (scenario == "binary") {
                val track = MetadataRetriever.retrieveMetadata(context, entry.mediaItem())
                    .get(10, TimeUnit.SECONDS)[0].getFormat(0)
                val file = SourceAudio(track.containerMimeType, track.sampleMimeType, track.pcmEncoding,
                    track.sampleRate, track.channelCount, track.averageBitrate)
                assertEquals("WAV", file.name)
                assertEquals(16, file.bits)
                assertEquals(48000, file.sampleRate)
                assertEquals(2, file.channels)
            }
            assertTrue(entry.favorite)
            assertEquals(240L, entry.position)
            if (scenario == "encodeSpace") assertTrue(encoding)
            if (scenario == "float") assertFalse(encoding)
            if (scenario in listOf("encode16", "encode24", "encode32", "encodeInterrupted")) {
                assertTrue(encoding)
                assertEquals("audio/flac", resolver.getType(uri))
                resolver.query(pending, arrayOf("_id"), null, null, null)?.use { assertFalse(it.moveToFirst()) }
                val bytes = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }
                assertEquals("fLaC", bytes.decodeToString(0, 4))
                val info = androidx.media3.extractor.FlacStreamMetadata(bytes, 8)
                assertEquals(bits, info.bitsPerSample)
                assertEquals(48000, info.sampleRate)
                assertEquals(2, info.channels)
                assertEquals(65536L, info.totalSamples)
                // STREAMINFO stores the checksum of the original signed little-endian samples.
                val md5 = java.security.MessageDigest.getInstance("MD5")
                md5.update(original, 44, original.size - 44)
                assertArrayEquals(md5.digest(), bytes.copyOfRange(26, 42))
                return
            }
            assertArrayEquals(if (scenario == "replace") changed else original,
                resolver.openInputStream(uri)?.use { it.readBytes() })
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                assertEquals(48000, extractor.getTrackFormat(0).getInteger(MediaFormat.KEY_SAMPLE_RATE))
                assertTrue(extractor.getTrackFormat(0).getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2)
            } finally {
                extractor.release()
            }
            if (scenario == "collision") {
                val second = item.copy(id = "$id-2")
                dao.save(listOf(second))
                dao.initialize(listOf(Listening(second.id)))
                try {
                    runBlocking { storage.fetch(second) { _, _ -> } }
                    val other = requireNotNull(runBlocking { dao.entry(second.id) })
                    assertNotEquals(entry.local, other.local)
                    assertArrayEquals(original, resolver.openInputStream(uri)?.use { it.readBytes() })
                } finally {
                    storage.discard(second.id)
                    runBlocking { dao.entry(second.id) }?.local?.let { resolver.delete(it.toUri(), null, null) }
                }
            }
            removePublished(resolver, dao, entry)
            val removed = requireNotNull(runBlocking { dao.entry(id) })
            assertNull(removed.local)
            assertTrue(removed.favorite)
            assertEquals(240L, removed.position)
            resolver.query(uri, arrayOf("_id"), null, null, null)?.use { assertFalse(it.moveToFirst()) }
        } finally {
            dao.partial(id)?.let { storage.discard(id) }
            runBlocking { dao.entry(id) }?.local?.let { resolver.delete(it.toUri(), null, null) }
            db.close()
        }
    }
}
