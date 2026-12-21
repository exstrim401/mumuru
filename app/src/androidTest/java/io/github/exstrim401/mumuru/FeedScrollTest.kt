package io.github.exstrim401.mumuru

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FeedScrollTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun collapsingLongDescriptionRestoresCardTop() {
        val entries = runBlocking {
            val dao = Library.get(ui.activity).dao()
            val subscribed = dao.feeds().first().map { it.id }.toSet()
            dao.entries().first().filter { it.episode.source in subscribed }
        }
        val index = entries.dropLast(3).indexOfFirst { it.episode.body.length > 1000 }
        assumeTrue("Needs a long episode followed by more recordings", index >= 0)
        val tag = "episode:${entries[index].episode.id}"
        val list = ui.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(index)
        val button = hasAnyAncestor(hasTestTag(tag))
        ui.onNode(button and hasContentDescription(ui.activity.getString(R.string.expand)))
            .performScrollTo().performClick()
        val collapse = ui.onNode(button and hasContentDescription(ui.activity.getString(R.string.collapse)))
        collapse.performScrollTo()
        fun top() = ui.onNodeWithTag(tag).getUnclippedBoundsInRoot().top
        val edge = list.getUnclippedBoundsInRoot().top
        check(top() < edge) { "The test must scroll past the card header" }
        collapse.performClick()
        ui.waitForIdle()
        check(top() >= edge) { "The collapsed card header is above the viewport" }
        ui.onNodeWithTag(tag).assertIsDisplayed()
    }
}
