package io.github.exstrim401.mumuru

import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.MetadataRetriever
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.UUID

@androidx.annotation.OptIn(UnstableApi::class)
class StreamCacheTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val original = ByteArray(65536) { (it * 13).toByte() }
    private val url = "https://example.invalid/episode.wav?token=fixture"
    private var calls = 0
    private val network = DataSource.Factory {
        val bytes = ByteArrayDataSource(original)
        object : DataSource by bytes {
            override fun open(dataSpec: DataSpec): Long {
                calls++
                return bytes.open(dataSpec)
            }
            override fun getUri() = "https://cdn.invalid/signed?key=secret".toUri()
        }
    }

    private fun fixture(test: (SimpleCache) -> Unit) {
        val folder = File(app.cacheDir, "test-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(app)
        val cache = SimpleCache(folder, LeastRecentlyUsedCacheEvictor(original.size * 2L), database)
        try {
            test(cache)
        } finally {
            cache.release()
            SimpleCache.delete(folder, database)
            database.close()
        }
    }

    private fun read(source: DataSource, uri: String = url, start: Int = 0): ByteArray {
        try {
            source.open(DataSpec.Builder().setUri(uri).setPosition(start.toLong()).build())
            return DataSourceUtil.readToEnd(source)
        } finally {
            source.close()
        }
    }

    @Test fun replaySeekAndClearNeverStoreCredentialsOrDeleteLocalAudio() = fixture { cache ->
        val source = StreamSource({ cache }, network)
        assertArrayEquals(original, read(source))
        assertEquals(original.size.toLong(), cache.cacheSpace)
        assertEquals(setOf(digest(url)), cache.keys)
        assertNull(ContentMetadata.getRedirectedUri(cache.getContentMetadata(digest(url))))
        assertArrayEquals(original.copyOfRange(1234, original.size), read(source, start = 1234))
        assertEquals(1, calls)
        val file = File.createTempFile("download", ".wav", app.cacheDir)
        try {
            file.writeBytes(original)
            val local = DefaultDataSource.Factory(app) { source }.createDataSource()
            assertArrayEquals(original, read(local, file.toUri().toString()))
            assertEquals(1, cache.keys.size)
            StreamCache.clear(cache)
            assertEquals(0L, cache.cacheSpace)
            assertArrayEquals(original, file.readBytes())
            assertArrayEquals(original, read(source))
            assertEquals(2, calls)
        } finally {
            file.delete()
        }
    }

    @Test fun leastRecentlyUsedRecordingIsEvicted() = fixture { cache ->
        val source = StreamSource({ cache }, network)
        read(source)
        read(source, "$url-2")
        read(source)
        read(source, "$url-3")
        assertTrue(cache.cacheSpace <= original.size * 2L)
        assertTrue(cache.isCached(digest(url), 0, original.size.toLong()))
        assertFalse(cache.isCached(digest("$url-2"), 0, original.size.toLong()))
    }

    @Test fun cacheFailureFallsBackToStreaming() {
        val source = StreamSource({ throw Cache.CacheException("fixture") }, network)
        assertArrayEquals(original.copyOfRange(77, original.size), read(source, start = 77))
        assertEquals(1, calls)
    }

    @Test fun encryptedReferencesShareCacheWithoutExposingRedirects() = fixture { cache ->
        val source = PrivateStream(StreamSource({ cache }, network))
        val signed = "$url-MumuruPrivacyCanary47"
        val first = streamReference(Addresses.seal(signed))
        val next = streamReference(Addresses.seal(signed))
        assertNotEquals(first, next)
        assertArrayEquals(original, read(source, first))
        assertArrayEquals(original.copyOfRange(12, original.size), read(source, next, 12))
        assertEquals(setOf(digest(signed)), cache.keys)
        assertEquals(1, calls)
        val uncached = PrivateStream(StreamSource({ throw Cache.CacheException("fixture") }, network))
        try {
            uncached.open(DataSpec.Builder().setUri(first).build())
            assertEquals(first, uncached.uri.toString())
        } finally {
            uncached.close()
        }
    }

    @Test fun privateErrorsDoNotExposeSignedAddresses() {
        val signed = "$url-MumuruPrivacyCanary47"
        val failing = object : DataSource by network.createDataSource() {
            override fun open(dataSpec: DataSpec): Long {
                assertTrue(dataSpec.uri.toString() == signed)
                throw IOException("Failure at ${dataSpec.uri}", IOException(signed))
            }
        }
        val error = assertThrows(IOException::class.java) {
            read(PrivateStream(failing), streamReference(Addresses.seal(signed)))
        }
        assertFalse(error.stackTraceToString().contains("MumuruPrivacyCanary47"))
        assertNull(error.cause)
    }

    @Test fun media3RecognizesAudioBehindEncryptedReference() = fixture { cache ->
        val wav = ByteBuffer.allocate(44 + original.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + original.size).put("WAVEfmt ".toByteArray())
            putInt(16).putShort(1).putShort(2).putInt(48000).putInt(192000).putShort(4).putShort(16)
            put("data".toByteArray()).putInt(original.size).put(original)
        }.array()
        val factory = DefaultDataSource.Factory(app) {
            PrivateStream(StreamSource({ cache }) { ByteArrayDataSource(wav) })
        }
        val item = MediaItem.fromUri(streamReference(Addresses.seal(url)))
        val tracks = MetadataRetriever.retrieveMetadata(DefaultMediaSourceFactory(factory), item)
            .get(10, TimeUnit.SECONDS)
        assertEquals(48000, tracks[0].getFormat(0).sampleRate)
        assertEquals(setOf(digest(url)), cache.keys)
    }
}
