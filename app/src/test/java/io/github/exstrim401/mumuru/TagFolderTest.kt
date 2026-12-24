package io.github.exstrim401.mumuru

import org.junit.Assert.*
import org.junit.Test

class TagFolderTest {
    private val sleep = FolderWithTags(TagFolder(1, "Sleep", 0), setOf("sleep aid", "bedtime"))
    private val quiet = FolderWithTags(TagFolder(2, "Quiet", 1, false), setOf("whisper", "bedtime"))
    private val folders = listOf(sleep, quiet)

    @Test fun matchAnyExactTagInEveryApplicableFolder() {
        val night = FolderFilter(folders, sleep.folder.id)
        val soft = FolderFilter(folders, quiet.folder.id)
        val tags = setOf(searchKey("Sleep-Aid"), "whisper")
        assertTrue(night.matches(tags))
        assertTrue(soft.matches(tags))
        assertTrue(night.matches(setOf("bedtime")))
        assertFalse(night.matches(setOf("bedtime story")))
        assertFalse(soft.matches(emptySet()))
    }

    @Test fun oneHidingFolderWinsOnlyInMainFeed() {
        val feed = FolderFilter(folders, MAIN_FEED)
        val all = FolderFilter(folders, ALL_AUDIO)
        assertFalse(feed.matches(setOf("bedtime")))
        assertFalse(feed.matches(setOf("whisper", "sleep aid")))
        assertTrue(feed.matches(setOf("whisper")))
        assertTrue(feed.matches(emptySet()))
        assertTrue(all.matches(setOf("bedtime")))
        assertTrue(all.matches(emptySet()))
        assertTrue(FolderFilter(listOf(quiet), MAIN_FEED).matches(setOf("bedtime")))
        assertTrue(FolderFilter(emptyList(), MAIN_FEED).matches(setOf("sleep aid")))
    }
}
