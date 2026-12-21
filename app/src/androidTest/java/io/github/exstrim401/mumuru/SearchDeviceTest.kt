package io.github.exstrim401.mumuru

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SearchDeviceTest {
    @Test fun rebuildFromLocalTextAndReplaceTagsOnRefresh() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, Library::class.java).build()
        try {
            val dao = db.dao()
            val ep = Episode("one", "author", "[𝓼𝓹𝓲𝓬𝔂 SFW] Night", "Автор",
                "Tags: Soft-spoken, Sleep-Aid", 0, byteArrayOf())
            dao.upsertEpisodes(listOf(ep))
            dao.initialize(listOf(Listening(ep.id, true, 1234, "content://demo")))
            dao.rebuildSearch()
            dao.rebuildSearch()
            for (q in listOf("spicy", "soft spoken", "sleep aid", "АВТ nig", "night")) {
                assertEquals(listOf("one"), dao.search(searchExpression(q)).first())
            }
            assertEquals(3, dao.tags().first().size)
            dao.save(listOf(ep.copy(body = "Tags: Quiet")))
            assertTrue(dao.search(searchExpression("spoken")).first().isEmpty())
            assertEquals(listOf("one"), dao.search(searchExpression("quiet")).first())
            assertEquals(setOf("spicy sfw", "quiet"), dao.tags().first().map { it.normalized }.toSet())
            val saved = requireNotNull(dao.entry("one"))
            assertTrue(saved.favorite)
            assertEquals(1234L, saved.position)
            assertEquals("content://demo", saved.local)
        } finally {
            db.close()
        }
    }
}
