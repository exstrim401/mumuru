package io.github.exstrim401.mumuru

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class FeedRefreshTest {
    @Test fun syntheticSecretsStayOutOfRoomFilesWorkerInputAndPlayer() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "privacy-${java.util.UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, Library::class.java, file).build()
        val marker = "MumuruPrivacyCanary47"
        val url = "https://example.invalid/feed?token=$marker"
        val audio = "https://example.invalid/$marker.mp3"
        val art = "https://example.invalid/$marker.jpg"
        val xml = """<rss><channel><title>Fixture</title><image><url>$art</url></image>
            <item><guid>$marker</guid><title>Test</title><enclosure url="$audio"/>
            <image><url>$art</url></image></item></channel></rss>"""
        val client = OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).header("ETag", "\"$marker\"").body(xml.toResponseBody()).build()
        }.build()
        try {
            FeedRefresh(db, client).add(url)
            val entry = db.dao().entries().first().single()
            val feed = db.dao().feeds().first().single()
            assertTrue(Addresses.open(feed.address) == url)
            assertTrue(Addresses.open(requireNotNull(feed.validator)).contains(marker))
            assertTrue(Addresses.open(entry.episode.audio) == audio)
            assertTrue(Addresses.open(requireNotNull(entry.episode.artwork)) == art)
            assertTrue(Addresses.open(requireNotNull(entry.feedArtwork)) == art)
            val item = entry.mediaItem()
            assertFalse(requireNotNull(item.localConfiguration).uri.toString().contains(marker))
            assertFalse(item.mediaId.contains(marker))
            val input = downloadInput(item.mediaId, false).keyValueMap
            assertEquals(setOf("id", "discard-partial"), input.keys)
            assertFalse(input.toString().contains(marker))
            assertTrue(runCatching { downloadInput(url, false) }.isFailure)
            val path = context.getDatabasePath(file)
            val files = listOf(path, java.io.File("$path-wal"), java.io.File("$path-journal"))
            assertTrue(path.isFile)
            for (part in files.filter { it.isFile }) {
                assertFalse(part.readBytes().toString(Charsets.ISO_8859_1).contains(marker))
            }
        } finally {
            db.close()
            context.deleteDatabase(file)
        }
        Unit
    }

    @Test fun refreshAndUnsubscribePreserveListeningState() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        val dao = db.dao()
        val url = "https://example.invalid/rss"
        val id = digest(url)
        val item = digest(id + "one")
        var calls = 0
        fun xml(version: Int) = """<rss><channel><title>Test</title>
            <item><guid>one</guid><title>Same</title><enclosure url="https://example.invalid/$version.mp3"/></item>
            <item><guid>two</guid><title>Same</title><enclosure url="https://example.invalid/b.mp3"/></item>
            </channel></rss>"""
        val client = OkHttpClient.Builder().addInterceptor {
            val request = it.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            val body = when (++calls) {
                1 -> {
                    response.code(200).header("ETag", "\"test\"")
                    xml(1)
                }
                2 -> {
                    assertEquals("\"test\"", request.header("If-None-Match"))
                    response.code(304)
                    ""
                }
                3 -> { response.code(200); "<html/>" }
                4 -> { response.code(200); xml(2) }
                5 -> { response.code(429).header("Retry-After", "3600"); "" }
                6 -> { response.code(200); xml(3) }
                7 -> {
                    dao.unsubscribe(id)
                    response.code(200)
                    xml(4)
                }
                else -> error("Unexpected request")
            }
            response.body(body.toResponseBody()).build()
        }.build()
        val refresh = FeedRefresh(db, client)
        try {
            refresh.add(url)
            assertEquals(2, dao.entries().first().size)
            dao.toggle(item)
            dao.completed(item, 123, null)
            dao.checkpoint(item, 4000)
            dao.downloaded(item, "content://fixture")
            assertTrue(refresh.sync(id))
            assertFalse(refresh.sync(id))
            assertEquals(0, dao.feed(id)?.failure)
            assertEquals(2, dao.entries().first().size)
            assertTrue(refresh.sync(id))
            assertNull(dao.feed(id)?.failure)
            assertEquals("https://example.invalid/2.mp3", Addresses.open(dao.entry(item)!!.episode.audio))
            assertFalse(refresh.sync(id))
            assertFalse(refresh.sync(id))
            assertEquals(429, dao.feed(id)?.failure)
            assertEquals(5, calls)
            dao.unsubscribe(id)
            assertTrue(refresh.sync(id))
            assertEquals(5, calls)
            refresh.add(url)
            refresh.sync(id)
            assertTrue(dao.feeds().first().isEmpty())
            val saved = requireNotNull(dao.entry(item))
            assertTrue(saved.favorite)
            assertEquals(1, saved.completedCount)
            assertEquals(4000L, saved.position)
            assertEquals("content://fixture", saved.local)
            assertEquals("https://example.invalid/3.mp3", Addresses.open(saved.episode.audio))
        } finally {
            db.close()
        }
    }
}
