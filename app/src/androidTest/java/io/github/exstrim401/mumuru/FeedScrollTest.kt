package io.github.exstrim401.mumuru

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FeedScrollTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun headerReturnsOnReverseScrollAwayFromTop() {
        val context = ui.activity
        assumeTrue(context.packageName.endsWith(".rcverify"))
        val dao = Library.get(context).dao()
        val source = "scroll-fixture"
        val episodes = List(24) { index ->
            Episode("scroll-$index", source, "Recording $index", "Author", "", (24 - index).toLong(),
                Addresses.seal("https://example.invalid/$index.mp3"))
        }
        try {
            dao.save(Subscription(source, "Scrolling", Addresses.seal("https://example.invalid/scroll"),
                refreshed = System.currentTimeMillis(), parserVersion = RSS_PARSER_VERSION))
            dao.save(episodes)
            dao.initialize(episodes.map { Listening(it.id) })
            ui.waitUntil(5000) { ui.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() }
            val list = ui.onNode(hasScrollToIndexAction())
            val folders = ui.onNodeWithTag("folder:feed")
            val settings = ui.onNodeWithContentDescription(context.getString(R.string.settings))
            val unplayed = ui.onNodeWithText(context.getString(R.string.unplayed))
            val search = ui.onNode(hasSetTextAction())
            list.performScrollToIndex(8)
            folders.assertIsDisplayed()
            fun top() = list.getUnclippedBoundsInRoot().top
            val initialTop = top()
            list.performTouchInput {
                down(center)
                moveBy(Offset(0f, -80.dp.toPx()))
            }
            ui.mainClock.advanceTimeBy(400)
            val heldTop = top()
            check(initialTop - heldTop in 50.dp..85.dp)
            list.performTouchInput { moveBy(Offset(0f, 30.dp.toPx())) }
            check(top() - heldTop in 28.dp..32.dp)
            list.performTouchInput {
                advanceEventTime(200)
                up()
            }
            check(top() == initialTop)
            list.performTouchInput { swipeUp(startY = height * .85f, endY = height * .15f, durationMillis = 400) }
            for (node in listOf(settings, search, folders, unplayed)) node.assertIsNotDisplayed()
            check(top() < initialTop)
            ui.onNodeWithText(context.getString(R.string.favorites)).assertIsDisplayed()
            list.performTouchInput { swipeDown(startY = height * .25f, endY = height * .75f, durationMillis = 400) }
            for (node in listOf(settings, search, folders, unplayed)) node.assertIsDisplayed()
            check(top() == initialTop)
            ui.onNodeWithTag("episode:scroll-0").assertDoesNotExist()
        } finally {
            dao.unsubscribe(source)
        }
    }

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
