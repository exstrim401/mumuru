package io.github.exstrim401.mumuru

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class TagFolderDeviceTest {
    @Test fun folderRulesSurviveReindexEditReorderAndReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "folders-${java.util.UUID.randomUUID()}.db"
        suspend fun withDb(block: suspend (Library) -> Unit) {
            val db = Room.databaseBuilder(context, Library::class.java, name).build()
            try {
                block(db)
            } finally {
                db.close()
            }
        }
        try {
            withDb { db ->
                val dao = db.folderDao()
                dao.save(0, "Sleep", true, setOf("bedtime", "rain"))
                dao.save(0, "Quiet", false, setOf("rain"))
                val first = dao.folders().first().first().folder.id
                dao.move(first, 1)
                dao.save(first, "Night", false, setOf("sleep aid"))
                dao.addTags(listOf(TagFolderTag(first, "rain"), TagFolderTag(first, "rain")))
                val ep = Episode("id", "feed", "[Sleep-Aid] Night", "Author", "", 0, byteArrayOf())
                db.dao().save(listOf(ep))
                val match = FolderFilter(dao.folders().first(), first)
                assertTrue(match.matches(db.dao().tags().first().map { it.normalized }.toSet()))
                db.dao().save(listOf(ep.copy(title = "[Music] Day")))
                assertFalse(match.matches(db.dao().tags().first().map { it.normalized }.toSet()))
            }
            withDb { db ->
                val dao = db.folderDao()
                val rows = dao.folders().first()
                assertEquals(listOf("Quiet", "Night"), rows.map { it.folder.name })
                assertEquals(setOf("sleep aid", "rain"), rows.last().tags)
                assertFalse(rows.last().folder.hideFromFeed)
                dao.delete(rows.last().folder.id)
                assertEquals(rows.first(), dao.folders().first().single())
                db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM TagFolderTag").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}

class TagFolderUiTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun await(matcher: SemanticsMatcher, present: Boolean = true) {
        ui.waitUntil(5000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() == present }
    }

    @Test fun selectMultipleTagsAndMatchLaterImports() {
        val activity = ui.activity
        assumeTrue(activity.packageName.endsWith(".rcverify"))
        val db = Library.get(activity)
        val dao = db.dao()
        val source = "folder-import"
        val name = "Ocean folder"
        val night = Episode("ocean-night", source, "[Ocean] [Sleep-Aid] Night", "Author", "", 30,
            Addresses.seal("https://example.invalid/ocean.mp3"))
        val day = night.copy(id = "ocean-day", title = "[Waves] Day", published = 20)
        val later = night.copy(id = "ocean-later", title = "[Sleep Aid] Later", published = 40)
        fun card(ep: Episode) = hasTestTag("episode:${ep.id}")
        fun clean() {
            db.folderDao().ordered().filter { it.name == name }.forEach { db.folderDao().delete(it.id) }
            dao.unsubscribe(source)
            db.openHelper.writableDatabase.execSQL("DELETE FROM Listening WHERE id = ?", arrayOf(later.id))
        }
        clean()
        try {
            dao.save(Subscription(source, "Fixture", Addresses.seal("https://example.invalid/fixture"),
                refreshed = System.currentTimeMillis(), parserVersion = RSS_PARSER_VERSION))
            dao.save(listOf(night, day))
            dao.initialize(listOf(Listening(night.id, favorite = true), Listening(day.id)))
            await(card(night))
            ui.onNodeWithContentDescription(activity.getString(R.string.new_folder)).performClick()
            ui.onNodeWithText(activity.getString(R.string.folder_name)).performTextInput(name)
            ui.onNodeWithText(activity.getString(R.string.folder_create)).assertIsNotEnabled()
            for (tag in listOf("Ocean", "Sleep-Aid")) {
                ui.onNode(hasText(tag) and isToggleable()).performScrollTo().performClick()
            }
            ui.onNodeWithText(activity.getString(R.string.folder_count, 1)).assertIsDisplayed()
            ui.onNodeWithText(activity.getString(R.string.folder_create)).performClick()
            await(card(night), false)
            ui.onNode(card(day)).assertIsDisplayed()
            ui.onNodeWithText("Waves").performScrollTo().performTouchInput { longClick() }
            ui.onNode(hasText(name) and hasAnyAncestor(isDialog())).performClick()
            await(card(day), false)
            dao.save(listOf(later))
            dao.initialize(listOf(Listening(later.id)))
            ui.onNodeWithText(name).performScrollTo().performClick()
            await(card(later))
            ui.onNodeWithText(activity.getString(R.string.favorites)).performClick()
            ui.onNode(card(night)).assertIsDisplayed()
            ui.onNode(card(later)).assertDoesNotExist()
        } finally {
            clean()
        }
    }

    @Test fun createHideEditAndDeleteFromFeed() {
        val activity = ui.activity
        assumeTrue(activity.packageName.endsWith(".rcverify"))
        val db = Library.get(activity)
        val dao = db.dao()
        val source = "folder-fixture"
        val ep = Episode("folder-night", source, "[Rain] Night", "Author", "", Long.MAX_VALUE,
            Addresses.seal("https://example.invalid/night.mp3"))
        val card = hasTestTag("episode:${ep.id}")
        fun tap(id: Int) = ui.onNodeWithText(activity.getString(id)).performClick()
        fun clean() {
            db.folderDao().ordered().filter { it.name == "Night folder" }.forEach { db.folderDao().delete(it.id) }
            dao.unsubscribe(source)
        }
        clean()
        try {
            dao.save(Subscription(source, "Fixture", Addresses.seal("https://example.invalid/fixture"),
                refreshed = System.currentTimeMillis(), parserVersion = RSS_PARSER_VERSION))
            dao.save(listOf(ep))
            dao.initialize(listOf(Listening(ep.id)))
            await(card)
            ui.onNodeWithText("Rain").performScrollTo().performTouchInput { longClick() }
            tap(R.string.new_folder)
            ui.onNodeWithText(activity.getString(R.string.folder_name)).performTextInput("Night folder")
            ui.onNodeWithText(activity.getString(R.string.hide_from_feed)).assertIsOn()
            tap(R.string.folder_create)
            await(card, false)
            await(hasText("Night folder"))
            tap(R.string.all_audio)
            ui.onNode(card).assertIsDisplayed()
            ui.onNodeWithText("Night folder").performScrollTo().performClick()
            ui.onNode(card).assertIsDisplayed()
            ui.onNodeWithText("Night folder").performScrollTo().performTouchInput { longClick() }
            tap(R.string.edit_folder)
            tap(R.string.hide_from_feed)
            tap(R.string.folder_save)
            ui.onNodeWithTag("folder:feed").performScrollTo().performClick()
            await(card)
            ui.onNodeWithText("Night folder").performScrollTo().performTouchInput { longClick() }
            tap(R.string.folder_delete)
            tap(R.string.folder_delete)
            await(hasText("Night folder"), false)
            ui.onNode(card).assertIsDisplayed()
        } finally {
            clean()
        }
    }
}
