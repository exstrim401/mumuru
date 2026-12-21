package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class SearchTest {
    @Test fun matchAllOrAnyWithExclusionPriority() {
        val filter = TagFilter().include("soft spoken").include("night").exclude("rain")
        assertTrue(filter.matches(setOf("night", "soft spoken")))
        assertFalse(filter.matches(setOf("night")))
        assertTrue(filter.copy(any = true).matches(setOf("night")))
        assertFalse(filter.copy(any = true).matches(setOf("night", "rain")))
        assertTrue(TagFilter().exclude("rain").matches(emptySet()))
        assertTrue(filter.include("rain").excluded.isEmpty())
        assertFalse("night" in filter.exclude("night").included)
    }

    @Test fun inputIsLiteralAndNormalized() {
        assertEquals("\"soft*\" \"spoken*\" \"spicy*\"", searchExpression("Soft-spoken 𝓼𝓹𝓲𝓬𝔂"))
        assertEquals("\"a*\" \"or*\" \"b*\"", searchExpression("\"A\" OR (B*)"))
        assertEquals("", searchExpression("❤️"))
    }

    @Test fun tagsAreExactAndMarkersAreNotTags() {
        val episode = Episode("demo", "feed", "[EA] [Soft-Spoken] Night", "Author",
            "Tags: soft spoken, rain", 0, byteArrayOf())
        val (doc, tags) = episode.searchRows()
        assertEquals("Night", doc.displayTitle)
        assertEquals(listOf("soft spoken", "rain"), tags.map { it.normalized })
        assertTrue(tags.first().inTitle)
        assertFalse(tags.last().inTitle)
        assertFalse(TagFilter().include("rain").matches(setOf("rainfall")))
    }
}
