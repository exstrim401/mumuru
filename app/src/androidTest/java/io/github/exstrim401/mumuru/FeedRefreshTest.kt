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
    @Test fun parserUpgradeBackfillsCreatorPostEvenWhenRssIsUnchanged() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        val url = "https://example.invalid/private.xml"
        val id = digest(url)
        val xml = """<rss><channel><title>Test</title><item><guid>one</guid>
            <link>https://www.patreon.com/CreatorName/posts/episode-title-123456789</link>
            <enclosure url="https://example.invalid/audio.mp3"/></item></channel></rss>"""
        val client = OkHttpClient.Builder().addInterceptor {
            assertNull(it.request().header("If-None-Match"))
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).body(xml.toResponseBody()).build()
        }.build()
        try {
            val dao = db.dao()
            dao.save(Subscription(id, "Test", Addresses.seal(url), refreshed = System.currentTimeMillis(),
                parserVersion = 4, rssHash = digest(xml), validator = Addresses.seal("Eold")))
            val item = digest(id + "one")
            dao.save(listOf(Episode(item, id, "Test", "Test", "", 0, Addresses.seal("https://example.invalid/audio.mp3"))))
            dao.initialize(listOf(Listening(item, true, 42000)))
            assertTrue(FeedRefresh(db, client).sync(id, automatic = true))
            val entry = dao.entries().first().single()
            assertEquals("https://www.patreon.com/CreatorName/posts/episode-title-123456789",
                entry.episode.postIntent()?.dataString)
            assertTrue(entry.favorite)
            assertEquals(42000L, entry.position)
        } finally {
            db.close()
        }
    }

    @Test fun importedMediaAndLegacyAddressesRemainIndependentlyReadable() {
        val url = "https://example.invalid/media"
        val legacy = Addresses.seal(url)
        val seal = Addresses.mediaBatch()
        val audio = seal(url)
        val artwork = seal(url)
        val next = Addresses.mediaBatch()(url)
        assertFalse(audio.contentEquals(artwork))
        for (bytes in listOf(legacy, audio, artwork, next)) {
            assertEquals(url, Addresses.open(bytes))
        }
        assertEquals(url, Addresses.open(audio.copyOf()))
    }

    @Test fun refreshOverlapsIndependentRequestsAndLimitsConcurrency() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        val started = java.util.concurrent.CountDownLatch(3)
        val active = java.util.concurrent.atomic.AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            assertTrue(active.incrementAndGet() <= 3)
            started.countDown()
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            active.decrementAndGet()
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(304).body("".toResponseBody()).build()
        }.build()
        try {
            repeat(6) {
                val url = "https://example.invalid/$it"
                db.dao().save(Subscription(digest(url), "fixture", Addresses.seal(url),
                    parserVersion = RSS_PARSER_VERSION, validator = Addresses.seal("Etest")))
            }
            assertTrue(FeedRefresh(db, client).syncAll(db.dao().feeds().first()).isEmpty())
            assertTrue(db.dao().feeds().first().all { it.refreshed != null })
        } finally {
            db.close()
        }
    }

    @Test fun upgradeKeepsExistingAudioAndListeningState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "upgrade-${java.util.UUID.randomUUID()}.db"
        try {
            val original = Room.databaseBuilder(context, Library::class.java, name).build()
            original.dao().save(Subscription("feed", "test", byteArrayOf(1)))
            original.dao().save(listOf(Episode("id", "feed", "title", "author", "", 1, byteArrayOf(2))))
            original.dao().initialize(listOf(Listening("id", true, 100)))
            original.close()
            context.openOrCreateDatabase(name, 0, null).use {
                it.execSQL("DROP TABLE TagFolderTag")
                it.execSQL("DROP TABLE TagFolder")
                it.execSQL("ALTER TABLE Episode DROP COLUMN postUrl")
                it.execSQL("ALTER TABLE Episode DROP COLUMN contentHash")
                it.execSQL("ALTER TABLE Subscription DROP COLUMN rssHash")
                it.execSQL("ALTER TABLE Subscription DROP COLUMN fullRefresh")
                it.version = 7
            }
            val upgraded = Room.databaseBuilder(context, Library::class.java, name)
                .addMigrations(Library.addRevisions, Library.addPostUrl, Library.addFolders).build()
            try {
                val entry = requireNotNull(runBlocking { upgraded.dao().entry("id") })
                assertTrue(entry.favorite)
                assertEquals(100L, entry.position)
                assertArrayEquals(byteArrayOf(2), entry.episode.audio)
                assertNull(entry.episode.contentHash)
                assertNull(entry.episode.postUrl)
                assertNull(requireNotNull(upgraded.dao().feed("feed")).rssHash)
                assertTrue(runBlocking { upgraded.folderDao().folders().first() }.isEmpty())
            } finally {
                upgraded.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun patreonStopsAtKnownPageAndPeriodicallyRevisitsArchive() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        val raw = "patreon:1:2:/cw/fixture"
        val id = patreonSource(raw)
        val calls = mutableListOf<Int>()
        var newest = 3
        val client = OkHttpClient.Builder().addInterceptor {
            val index = it.request().url.queryParameter("index")?.toInt() ?: newest
            calls.add(index)
            val links = if (index > 1) """{"next":"$PATREON_HOME/api/posts?index=${index - 1}"}""" else "{}"
            val body = """{"links":$links,"data":[{"id":"$index","attributes":{"current_user_can_view":true},
                "relationships":{"campaign":{"data":{"id":"1"}},"audio":{"data":{"id":"2"}}}}],
                "included":[{"type":"campaign","id":"1","attributes":{"name":"Creator"}},
                {"type":"media","id":"2","attributes":{"download_url":"https://example.invalid/audio.mp3"}}]}"""
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).body(body.toResponseBody()).build()
        }.build()
        val refresh = FeedRefresh(db, client, Patreon(client) { "session_id=fixture" })
        try {
            refresh.add(raw)
            assertEquals(listOf(3, 2, 1), calls)
            calls.clear()
            newest = 5
            assertTrue(refresh.sync(id))
            assertEquals(listOf(5, 4, 3), calls)
            assertEquals(5, db.dao().entries().first().size)
            calls.clear()
            assertTrue(refresh.sync(id))
            assertEquals(listOf(5), calls)
            calls.clear()
            db.dao().save(requireNotNull(db.dao().feed(id)).copy(fullRefresh = 0))
            assertTrue(refresh.sync(id))
            assertEquals(listOf(5, 4, 3, 2, 1), calls)
        } finally {
            db.close()
        }
    }

    @Test fun repeatFullResponseAndEditOneEpisode() = runBlocking {
        val test = InstrumentationRegistry.getInstrumentation()
        val db = Room.inMemoryDatabaseBuilder(test.targetContext, Library::class.java).build()
        val url = "https://example.invalid/benchmark"
        val id = digest(url)
        val xml = buildString {
            append("<rss><channel><title>Benchmark</title>")
            repeat(300) {
                append("""<item><guid>$it</guid><title>Item $it</title><description>Tags: demo, audio</description>
                    <enclosure url="https://example.invalid/$it.mp3"/><image><url>https://example.invalid/$it.jpg</url></image></item>""")
            }
            append("</channel></rss>")
        }
        var body = xml
        val client = OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(200).body(body.toResponseBody()).build()
        }.build()
        val refresh = FeedRefresh(db, client)
        try {
            val add = kotlin.system.measureTimeMillis { refresh.add(url) }
            val before = requireNotNull(db.dao().entry(digest(id + "42"))).episode
            val same = kotlin.system.measureTimeMillis { assertTrue(refresh.sync(id)) }
            body = xml.replace("/1.mp3", "/new.mp3")
            val edit = kotlin.system.measureTimeMillis { assertTrue(refresh.sync(id)) }
            test.sendStatus(2, android.os.Bundle().apply {
                putString("timings", "300 posts: add=$add ms, unchanged=$same ms, edit=$edit ms")
            })
            assertEquals(300, db.dao().entries().first().size)
            assertEquals("https://example.invalid/new.mp3",
                Addresses.open(requireNotNull(db.dao().entry(digest(id + "1"))).episode.audio))
            val unchanged = requireNotNull(db.dao().entry(before.id)).episode
            assertArrayEquals(before.audio, unchanged.audio)
            assertArrayEquals(before.artwork, unchanged.artwork)
        } finally {
            db.close()
        }
    }

    @Test fun syntheticSecretsStayOutOfRoomFilesWorkerInputAndPlayer() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = "privacy-${java.util.UUID.randomUUID()}.db"
        val db = Room.databaseBuilder(context, Library::class.java, file).build()
        val marker = "MumuruPrivacyCanary47"
        val url = "https://example.invalid/feed?token=$marker"
        val audio = "https://example.invalid/$marker.mp3"
        val art = "https://example.invalid/$marker.jpg"
        val xml = """<rss><channel><title>Fixture</title><image><url>$art</url></image>
            <item><guid>$marker</guid><title>Test</title><link>https://example.invalid/posts/$marker</link><enclosure url="$audio"/>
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
            val intent = requireNotNull(entry.episode.postIntent())
            assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
            assertNull(intent.`package`)
            assertNull(intent.component)
            assertNull(intent.extras)
            assertEquals("https://example.invalid/posts/$marker", intent.dataString)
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
