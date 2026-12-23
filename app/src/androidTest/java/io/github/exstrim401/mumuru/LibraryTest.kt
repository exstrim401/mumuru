package io.github.exstrim401.mumuru

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import androidx.room.Room
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.media3.exoplayer.ExoPlayer
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class LibraryTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun clearingPatreonSessionRequiresConfirmation() {
        val context = compose.activity
        compose.runOnUiThread {
            context.setContent { MaterialTheme { PatreonSessionSetting() } }
        }
        compose.onNodeWithText(context.getString(R.string.patreon_clear)).performClick()
        val details = context.getString(R.string.patreon_clear_details)
        compose.onNodeWithText(details).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
        compose.onNodeWithText(details).assertDoesNotExist()
    }

    @Test fun playerAuthorOpensTheMatchingFeedWithoutChangingPlayback() {
        val activity = compose.activity
        org.junit.Assume.assumeTrue(activity.packageName.endsWith(".rcverify"))
        val dao = Library.get(activity).dao()
        val episodes = listOf("first", "second").mapIndexed { index, source ->
            dao.save(Subscription(source, "Feed $source", Addresses.seal("https://example.invalid/$source"),
                refreshed = System.currentTimeMillis(), parserVersion = RSS_PARSER_VERSION))
            Episode(digest(source), source, "Recording $source", "Same author", "", index.toLong(),
                Addresses.seal("https://example.invalid/$source.mp3"))
        }
        dao.save(episodes)
        dao.initialize(episodes.map { Listening(it.id) })
        val item = runBlocking { requireNotNull(dao.entry(episodes.first().id)).mediaItem() }
        val token = androidx.media3.session.SessionToken(activity,
            android.content.ComponentName(activity, PlaybackService::class.java))
        val future = compose.runOnUiThread {
            androidx.media3.session.MediaController.Builder(activity, token).buildAsync()
        }
        try {
            val controller = future.get(10, java.util.concurrent.TimeUnit.SECONDS)
            compose.runOnUiThread { controller.setMediaItem(item, 42000L) }
            val mini = hasText("Recording first") and hasAnyAncestor(hasTestTag("mini-player"))
            compose.waitUntil(5000) { compose.onAllNodes(mini).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(mini).performClick()
            compose.onNode(hasText("Same author") and hasAnyAncestor(hasTestTag("player-scroll")))
                .performScrollTo().performClick()
            compose.onNodeWithText("Feed first").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes.first().id}").assertIsDisplayed()
            compose.onNodeWithTag("episode:${episodes.last().id}").assertDoesNotExist()
            compose.onNodeWithTag("player-scroll").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(item.mediaId, controller.currentMediaItem?.mediaId)
                assertEquals(42000L, controller.currentPosition)
                assertFalse(controller.playWhenReady)
            }
        } finally {
            compose.runOnUiThread { androidx.media3.session.MediaController.releaseFuture(future) }
            episodes.forEach { dao.unsubscribe(it.source) }
        }
    }

    @Test fun manualClearRemovesTheOnlyItemFromTheSession() {
        val activity = compose.activity
        org.junit.Assume.assumeTrue(activity.packageName.endsWith(".rcverify"))
        val dao = Library.get(activity).dao()
        val queue = PlaybackQueue.get(activity)
        val id = digest("clear-test")
        val episode = Episode(id, "fixture", "Sample", "Author", "", 0,
            Addresses.seal("https://example.invalid/test.mp3"))
        dao.save(listOf(episode))
        dao.initialize(listOf(Listening(id, position = 42000L, lastPlayed = 1L)))
        val item = runBlocking { requireNotNull(dao.entry(id)).mediaItem() }
        val token = androidx.media3.session.SessionToken(activity,
            android.content.ComponentName(activity, PlaybackService::class.java))
        val future = compose.runOnUiThread {
            androidx.media3.session.MediaController.Builder(activity, token).buildAsync()
        }
        try {
            val controller = future.get(10, java.util.concurrent.TimeUnit.SECONDS)
            compose.runOnUiThread {
                queue.started(id)
                controller.setMediaItem(item, 42000L)
            }
            compose.waitUntil(5000) {
                compose.onAllNodes(androidx.compose.ui.test.hasTestTag("mini-player")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(activity.getString(R.string.play_queue)).performClick()
            compose.onNodeWithText(activity.getString(R.string.queue_clear)).performClick()
            compose.waitUntil(5000) { compose.runOnUiThread { controller.mediaItemCount == 0 } }
            compose.onNodeWithText(activity.getString(R.string.queue_empty)).assertIsDisplayed()
            compose.onNodeWithTag("mini-player").assertDoesNotExist()
            assertFalse(queue.restoreCurrent)
            assertEquals(42000L, runBlocking { dao.entry(id)?.position })
        } finally {
            compose.runOnUiThread { androidx.media3.session.MediaController.releaseFuture(future) }
        }
    }

    @Test fun queueShowsPreviousCurrentAndUpcomingRecordings() {
        val context = compose.activity
        val entries = listOf("First", "Second", "Third").map {
            Entry(Episode(it, "channel", it, "Author", "", 0, byteArrayOf()),
                false, 0, null, null, null, null, 10_000L, 0)
        }
        val queue = PlaybackQueue(listOf("Second", "Third")) {}
        queue.started("First")
        queue.started("Second")
        compose.runOnUiThread {
            context.setContent {
                MaterialTheme { QueueSheet(queue, entries, true, "Second", true, {}, queue::clearAll) {} }
            }
        }
        for (entry in entries) compose.onNodeWithText(entry.episode.title).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.queue_current)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.pause)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.queue_remove)).performClick()
        compose.onNodeWithText("First").assertIsDisplayed()
        compose.onNodeWithText("Second").assertIsDisplayed()
        compose.onNodeWithText("Third").assertDoesNotExist()
    }

    @Test fun queueOrderSelectionAndRemovalWithoutAudio() {
        val context = compose.activity
        val entries = listOf("First", "Second").map {
            Entry(Episode(it, "channel", it, "Author", "", 0, byteArrayOf()),
                false, 0, null, null, null, null, 10_000L, 0)
        }
        val queue = PlaybackQueue(entries.map { it.episode.id }) {}
        var selected: String? = null
        compose.runOnUiThread {
            context.setContent {
                MaterialTheme { QueueSheet(queue, entries, true, null, false, { selected = it.episode.id }, queue::clearAll) {} }
            }
        }
        fun buttons(id: Int) = compose.onAllNodesWithContentDescription(context.getString(id))
        buttons(R.string.queue_drag)[0].performTouchInput {
            swipe(center, center.copy(y = center.y + height * 1.8f), durationMillis = 400)
        }
        compose.runOnIdle { assertEquals(listOf("Second", "First"), queue.ids.value) }
        buttons(R.string.play)[0].performClick()
        compose.runOnIdle { assertEquals("Second", selected) }
        buttons(R.string.queue_remove)[1].performClick()
        compose.runOnIdle { assertEquals(listOf("Second"), queue.ids.value) }
        compose.onNodeWithText(context.getString(R.string.queue_clear)).performClick()
        compose.onNodeWithText(context.getString(R.string.queue_empty)).assertIsDisplayed()
    }

    @Test fun sleepTimerPresetCustomAndCancel() {
        val context = compose.activity
        val timer = SleepTimer { 0L }
        compose.runOnUiThread { context.setContent {
            MaterialTheme {
                val visible = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                SleepTimerButton(timer) { visible.value = true }
                if (visible.value) SleepTimerDialog(timer) { visible.value = false }
            }
        } }
        fun open() = compose.onNodeWithContentDescription(context.getString(R.string.sleep_timer)).performClick()
        open()
        compose.onNodeWithText(context.getString(R.string.sleep_minutes, 15)).performScrollTo().performClick()
        compose.onNodeWithText("15:00").assertIsDisplayed()
        open()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("7")
        compose.onNodeWithText(context.getString(R.string.sleep_start)).performClick()
        compose.onNodeWithText("07:00").assertIsDisplayed()
        open()
        compose.onNodeWithText(context.getString(R.string.sleep_stop)).performScrollTo().performClick()
        compose.runOnIdle { assertNull(timer.deadline.value) }
    }

    @Test fun sleepTimerFiresWithoutAudio() = runBlocking {
        val alarms = compose.activity.getSystemService(android.app.AlarmManager::class.java)
        var offset = -59_500L
        val timer = SleepTimer { android.os.SystemClock.elapsedRealtime() + offset }
        timer.start(1)
        offset = 0
        val fired = kotlinx.coroutines.CompletableDeferred<Unit>()
        val monitor = launch(kotlinx.coroutines.Dispatchers.Main) {
            timer.monitor(alarms) { fired.complete(Unit) }
        }
        try {
            kotlinx.coroutines.withTimeout(5000) { fired.await() }
            assertNull(timer.deadline.value)
        } finally {
            monitor.cancelAndJoin()
        }
    }

    @Test fun podcastLinkPrefillsVisibleAddressAndWaitsForConfirmation() {
        val activity = compose.activity
        fun open(path: String) {
            val link = android.content.Intent(android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("podcast://example.invalid/$path?sig=a+b%3D"))
                .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                .setPackage(activity.packageName)
            assertEquals(MainActivity::class.java.name, link.resolveActivity(activity.packageManager)?.className)
            compose.runOnUiThread { activity.startActivity(link) }
            val expected = "https://example.invalid/$path?sig=a+b%3D"
            compose.waitUntil(5000) {
                compose.onAllNodes(hasText(expected)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(expected).assertIsDisplayed()
        }
        open("first")
        open("second")
        compose.onNodeWithText(activity.getString(R.string.cancel)).performClick()
        compose.onNodeWithText("https://example.invalid/second?sig=a+b%3D").assertDoesNotExist()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun nextFollowsManualQueueInPlayerAndSystemControls() {
        val activity = compose.activity
        val queue = PlaybackQueue(emptyList()) {}
        val entry = Entry(Episode("one", "feed", "Sample", "Author", "", 0, byteArrayOf()),
            false, 0, null, null, null, null, 10000, 0)
        fun item(id: String) = androidx.media3.common.MediaItem.Builder().setMediaId(id)
            .setUri("https://example.invalid/$id.mp3").build()
        val raw = compose.runOnUiThread { ExoPlayer.Builder(activity).build() }
        val playRequests = mutableListOf<String?>()
        var buffering = false
        val silent = object : androidx.media3.common.ForwardingPlayer(raw) {
            override fun prepare() = Unit
            override fun play() { playRequests.add(currentMediaItem?.mediaId) }
        }
        val controls = compose.runOnUiThread {
            raw.setMediaItem(item("one"))
            queue.started("one")
            QueueSessionPlayer(raw, queue) { id, backwards ->
                val from = raw.currentMediaItem?.mediaId
                silent.startQueuedItem(item(id), automatic = false)
                if (!buffering) queue.started(id, if (backwards) from else null)
            }
        }
        val session = compose.runOnUiThread {
            androidx.media3.session.MediaSession.Builder(activity, controls).setId("queue-test").build()
        }
        val platform = android.media.session.MediaController(activity, session.platformToken)
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            controls.observeQueue()
        }
        val next = compose.onNodeWithContentDescription(activity.getString(R.string.next_in_queue))
        val previous = compose.onNodeWithContentDescription(activity.getString(R.string.previous_recording))
        fun systemPrevious() = (platform.playbackState?.actions ?: 0L) and
            android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L
        fun systemNext() = (platform.playbackState?.actions ?: 0L) and
            android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT != 0L
        try {
            compose.runOnUiThread { activity.setContent {
                MaterialTheme { PlayerSheet(controls, entry, false, {}, {}, {}, {}, null, {}, {}, resume = {}) }
            } }
            next.assertDoesNotExist()
            previous.assertDoesNotExist()
            assertFalse(systemPrevious())
            assertFalse(systemNext())
            compose.runOnUiThread { queue.add("two"); queue.add("three") }
            compose.waitUntil(5000) { systemNext() }
            next.performScrollTo().assertIsDisplayed()
            compose.runOnUiThread { queue.move("three", -1) }
            platform.transportControls.skipToNext()
            compose.waitUntil(5000) { compose.runOnUiThread { raw.currentMediaItem?.mediaId == "three" } }
            next.performClick()
            compose.runOnIdle {
                assertEquals("two", raw.currentMediaItem?.mediaId)
                assertEquals(listOf("three", "two"), playRequests)
                assertEquals(0L, raw.currentPosition)
                raw.seekTo(12000L)
            }
            compose.waitUntil(5000) { !systemNext() }
            next.assertDoesNotExist()
            assertTrue(systemPrevious())
            platform.transportControls.skipToPrevious()
            compose.waitUntil(5000) { compose.runOnUiThread { raw.currentMediaItem?.mediaId == "three" } }
            previous.performScrollTo().performClick()
            compose.waitUntil(5000) { !systemPrevious() }
            compose.runOnIdle {
                assertEquals(listOf("three", "two", "three", "one"), playRequests)
                assertEquals(listOf("three", "two"), queue.ids.value)
            }
            previous.assertDoesNotExist()
            assertTrue(systemNext())
            compose.runOnUiThread { buffering = true }
            next.performClick()
            compose.waitUntil(5000) { systemPrevious() }
            previous.performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals("one", raw.currentMediaItem?.mediaId)
                assertEquals(listOf("three", "two"), queue.ids.value)
                buffering = false
            }
            next.performClick()
            compose.waitUntil(5000) { systemPrevious() }
            compose.runOnUiThread { queue.clear() }
            compose.waitUntil(5000) { !systemPrevious() && !systemNext() }
            previous.assertDoesNotExist()
            next.assertDoesNotExist()
            compose.runOnIdle {
                controls.seekToPrevious()
                assertEquals("three", raw.currentMediaItem?.mediaId)
                assertEquals(7, playRequests.size)
            }
        } finally {
            compose.runOnUiThread {
                job.cancel()
                activity.setContent {}
                session.release()
                controls.release()
            }
        }
    }

    @Test fun systemMediaSessionOpensMumuru() {
        val activity = compose.activity
        val previous = runBlocking { Library.get(activity).dao().lastPlayedEntry() }
        val token = androidx.media3.session.SessionToken(activity,
            android.content.ComponentName(activity, PlaybackService::class.java))
        val future = compose.runOnUiThread {
            androidx.media3.session.MediaController.Builder(activity, token).buildAsync()
        }
        try {
            val controller = future.get(10, java.util.concurrent.TimeUnit.SECONDS)
            val action = compose.runOnUiThread {
                val action = requireNotNull(controller.sessionActivity)
                assertTrue(action.isActivity)
                assertEquals(activity.packageName, action.creatorPackage)
                assertTrue(action.isImmutable)
                action
            }
            if (previous != null) {
                compose.waitUntil(5000) {
                    compose.runOnUiThread { controller.currentMediaItem?.mediaId == previous.episode.id }
                }
                compose.onNodeWithTag("mini-player").assertIsDisplayed()
                fun assertIdle() = compose.runOnUiThread {
                    assertFalse(controller.playWhenReady)
                    assertEquals(androidx.media3.common.Player.STATE_IDLE, controller.playbackState)
                    assertEquals(previous.position, controller.currentPosition)
                }
                assertIdle()
                action.send()
                val heading = activity.getString(R.string.now_playing)
                compose.waitUntil(5000) {
                    compose.onAllNodes(hasText(heading)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(heading).assertIsDisplayed()
                assertIdle()
            }
        } finally {
            compose.runOnUiThread { androidx.media3.session.MediaController.releaseFuture(future) }
        }
    }

    @Test fun combineAndExcludeTags() {
        val context = compose.activity
        var result = TagFilter()
        compose.runOnUiThread {
            context.setContent {
                TagPicker(TagFilter(), mapOf("night" to "Night", "rain" to "Rain"),
                    mapOf("night" to 5, "rain" to 4), false, false, {}, { result = it })
            }
        }
        compose.onNodeWithText(context.getString(R.string.any_tag)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.include_tag, "Night")).performScrollTo().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.exclude_tag, "Rain")).performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.apply_filters)).performClick()
        compose.runOnIdle {
            assertEquals(TagFilter(setOf("night"), setOf("rain"), true), result)
        }
    }

    @Test fun settingsShowSeparateCacheUsage() {
        val context = compose.activity
        compose.onNodeWithContentDescription(context.getString(R.string.settings)).performClick()
        compose.onNodeWithText(context.getString(R.string.stream_cache)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.clear_cache)).performScrollTo().assertIsDisplayed()
    }

    @Test fun chooseRefreshIntervalAndDisableAgain() {
        val context = compose.activity
        val hours = androidx.compose.runtime.mutableIntStateOf(0)
        compose.runOnUiThread {
            context.setContent { SyncIntervalSetting(hours.intValue) { hours.intValue = it } }
        }
        val label = context.getString(R.string.background_sync)
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.sync_hours, 6, 6)).performClick()
        compose.runOnIdle { assertEquals(6, hours.intValue) }
        compose.onNodeWithText(label).performClick()
        compose.onNodeWithText(context.getString(R.string.sync_off)).performClick()
        compose.runOnIdle { assertEquals(0, hours.intValue) }
    }

    @Test fun unsubscribeNeedsConfirmation() {
        val context = compose.activity
        var removed = false
        val fixture = Subscription("demo", "Sample", byteArrayOf())
        compose.runOnUiThread {
            context.setContent { SubscriptionRow(fixture, false, {}, {}, { removed = true }) }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.manage_feed, fixture.title)).performClick()
        compose.onNodeWithText(context.getString(R.string.unsubscribe)).performClick()
        compose.onNodeWithText(context.getString(R.string.unsubscribe_info)).assertIsDisplayed()
        compose.runOnIdle { assertFalse(removed) }
        compose.onNodeWithText(context.getString(R.string.unsubscribe)).performClick()
        compose.runOnIdle { assertTrue(removed) }
    }

    @Test fun artworkUpgradeKeepsExistingRecords() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(compose.activity)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE Subscription(id TEXT PRIMARY KEY, address BLOB)")
                    db.execSQL("CREATE TABLE Episode(id TEXT PRIMARY KEY, source TEXT, audio BLOB)")
                    db.execSQL("INSERT INTO Subscription VALUES ('feed', X'01')")
                    db.execSQL("INSERT INTO Episode VALUES ('item', 'feed', X'02')")
                }
                override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val db = helper.writableDatabase
            Library.addArtwork.migrate(db)
            db.query("""SELECT count(*) FROM Episode e JOIN Subscription s ON e.source = s.id
                WHERE s.refreshed IS NULL AND s.artwork IS NULL AND e.artwork IS NULL
                AND e.audio = X'02' AND s.address = X'01'""").use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
            }
        }
    }

    @Test fun navigation() {
        fun tap(id: Int) = compose.onNodeWithText(compose.activity.getString(id)).performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.history)).performClick()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.back)).performClick()
        tap(R.string.favorites)
        tap(R.string.downloads)
        tap(R.string.subscriptions)
        val add = compose.activity.getString(R.string.add)
        compose.onNode(hasText(add) or hasContentDescription(add)).performClick()
        tap(R.string.cancel)
        tap(R.string.feed)
    }

    @Test fun historyAndFavoritesSurviveReplays() {
        val db = Room.inMemoryDatabaseBuilder(compose.activity, Library::class.java).build()
        try {
            val dao = db.dao()
            val ep = Episode("id", "source", "title", "author", "", 0, byteArrayOf(), rssDuration = 123000)
            dao.save(listOf(ep))
            dao.initialize(listOf(Listening("id", position = 3000, local = "content://fixture")))
            assertNull(runBlocking { dao.lastPlayedEntry() })
            fun current() = requireNotNull(runBlocking { dao.entry("id") })
            assertFalse(current().unplayed)
            assertEquals(123000L, current().duration)
            runBlocking { dao.toggle("id", 10) }
            dao.started("id", 20, 123456)
            dao.checkpoint("id", 25000)
            dao.started("id", 30, null)
            assertEquals(0, current().completedCount)
            assertEquals(25000L, current().position)
            assertEquals(25000L, runBlocking { dao.lastPlayedEntry() }?.position)
            dao.completed("id", 40, null)
            assertEquals(0L, current().position)
            assertEquals(1, current().completedCount)
            assertEquals(0L, runBlocking { dao.lastPlayedEntry() }?.position)
            dao.started("id", 50, null)
            dao.checkpoint("id", 5000)
            assertEquals(1, current().completedCount)
            dao.completed("id", 60, null)
            dao.save(listOf(ep.copy(title = "Updated")))
            val record = current()
            assertEquals(2, record.completedCount)
            assertEquals(60L, record.lastPlayed)
            assertEquals(123456L, record.duration)
            assertEquals(10L, record.favoriteSince)
            assertTrue(record.favorite)
            assertEquals("content://fixture", record.local)
        } finally {
            db.close()
        }
    }

    @Test fun tappingTimeSwitchesBetweenRemainingAndTotal() {
        val context = compose.activity
        val total = androidx.compose.runtime.mutableStateOf(false)
        compose.runOnUiThread {
            context.setContent { DurationToggle(125000, 35000, total.value) { total.value = !total.value } }
        }
        compose.onNodeWithText("−01:30").performClick()
        compose.onNodeWithText("02:05").performClick()
        compose.onNodeWithText("−01:30").assertIsDisplayed()
    }

    @Test fun aacBadgeKeepsRateAndChannelsWhenBitrateArrives() {
        val context = compose.activity
        val initial = SourceAudio(null, "audio/mp4a-latm", -1, 48000, 2, -1, streaming = true)
        val partial = initial.copy(sampleRate = -1, channels = -1)
        val rate = context.getString(R.string.source_khz, "48")
        val stereo = context.getString(R.string.stereo)
        val bitrate = context.getString(R.string.source_bitrate, 192)
        val state = SourceAudioState()
        compose.runOnUiThread {
            state.updateSource("first", initial)
            context.setContent { FormatBadge(state.source, AudioDiagnostics.Snapshot()) {} }
        }
        compose.onNodeWithText("AAC · $rate · $stereo").assertIsDisplayed()
        compose.runOnIdle {
            state.updateSource("first", partial)
            state.measured = 192000
        }
        compose.onNodeWithText("AAC · $bitrate · $rate · $stereo").assertIsDisplayed()
        compose.runOnIdle { state.updateSource("second", partial) }
        compose.onNodeWithText("AAC").assertIsDisplayed()
    }

    @Test fun bitPerfectBadgeKeepsSourceFormatWhenRouteChanges() {
        val context = compose.activity
        val matched = androidx.compose.runtime.mutableStateOf(false)
        val wav = SourceAudio("audio/wav", "audio/raw", android.media.AudioFormat.ENCODING_PCM_16BIT, 96000, 2, -1)
        compose.runOnUiThread { context.setContent {
            FormatBadge(wav, AudioDiagnostics.Snapshot(
                mode = if (matched.value) OutputMode.MATCHED else OutputMode.SYSTEM, encoding = wav.encoding)) {}
        } }
        for (active in listOf(false, true, false)) {
            compose.runOnIdle { matched.value = active }
            compose.onNodeWithText("WAV", substring = true).assertIsDisplayed()
            val badge = compose.onNodeWithText("USB Bit-perfect · PCM 16")
            if (active) badge.assertIsDisplayed() else badge.assertDoesNotExist()
        }
    }

    @Test fun playerKeepsArtworkUntilTheNextCoverIsReady() {
        val context = compose.activity
        val first = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        val second = android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888)
        val pending = kotlinx.coroutines.CompletableDeferred<android.graphics.Bitmap?>()
        val key = androidx.compose.runtime.mutableIntStateOf(1)
        val frames = mutableListOf<android.graphics.Bitmap?>()
        compose.runOnUiThread {
            context.setContent {
                val image = rememberArtwork(byteArrayOf(key.intValue.toByte()), null) { _, data, _ ->
                    when (data?.first()?.toInt()) {
                        1 -> first
                        2 -> pending.await()
                        else -> null
                    }
                }
                androidx.compose.runtime.SideEffect { frames.add(image) }
            }
        }
        compose.runOnIdle {
            assertSame(first, frames.last())
            frames.clear()
            key.intValue = 2
        }
        compose.runOnIdle {
            assertSame(first, frames.last())
            pending.complete(second)
        }
        compose.runOnIdle {
            assertSame(second, frames.last())
            assertFalse(frames.contains(null))
            key.intValue = 3
        }
        compose.runOnIdle { assertNull(frames.last()) }
    }

    @Test fun coverScrollsAwayWithPlayerControls() {
        val context = compose.activity
        val entry = Entry(Episode("demo", "channel", "Sample", "Author", "Description\n".repeat(150),
            0, byteArrayOf()), false, 0, null, null, null, null, 10_000L, 0)
        val player = compose.runOnUiThread { ExoPlayer.Builder(context).build() }
        try {
            compose.runOnUiThread {
                context.setContent {
                    MaterialTheme {
                        PlayerSheet(player, entry, false, {}, {}, {}, {}, null, {}, {}, resume = {})
                    }
                }
            }
            val compact = compose.onNodeWithTag("player-compact")
            compact.assertDoesNotExist()
            fun cover() = compose.onNodeWithTag("player-cover").fetchSemanticsNode().boundsInRoot
            val full = cover()
            compose.onNodeWithTag("player-scroll").performSemanticsAction(SemanticsActions.ScrollBy) {
                it(0f, full.width / 2)
            }
            val halfway = cover()
            assertEquals(full.width, halfway.width, 1f)
            assertEquals(full.left, halfway.left, 1f)
            compose.onNodeWithTag("player-scroll").performSemanticsAction(SemanticsActions.ScrollBy) {
                it(0f, 100_000f)
            }
            compose.onNodeWithTag("player-cover").assertIsNotDisplayed()
            compact.assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.now_playing)).performScrollTo()
            compact.assertDoesNotExist()
            assertEquals(full.width, cover().width, 1f)
            compose.onNodeWithText(context.getString(R.string.now_playing)).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { player.release() }
        }
    }

    @Test fun shortDescriptionBackgroundReachesBottom() {
        val context = compose.activity
        val entry = Entry(Episode("demo", "channel", "Sample", "Author", "Short", 0, byteArrayOf()),
            false, 0, null, null, null, null, 10_000L, 0)
        val player = compose.runOnUiThread { ExoPlayer.Builder(context).build() }
        try {
            compose.runOnUiThread {
                context.setContent {
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f)
                    ) {
                        MaterialTheme {
                            PlayerSheet(player, entry, false, {}, {}, {}, {}, null, {}, {}, resume = {})
                        }
                    }
                }
            }
            val viewport = compose.onNodeWithTag("player-scroll").fetchSemanticsNode().boundsInRoot
            val backdrop = compose.onNodeWithTag("player-backdrop").fetchSemanticsNode().boundsInRoot
            val details = compose.onNodeWithTag("player-details").fetchSemanticsNode().boundsInRoot
            assertTrue(details.bottom < viewport.bottom)
            assertEquals(details.top, backdrop.bottom, 1f)
            assertTrue(backdrop.top <= viewport.top)
        } finally {
            compose.runOnUiThread { player.release() }
        }
    }

    @Test fun resumeButtonKeepsPreviousPositionAcrossCheckpoints() {
        val context = compose.activity
        val entry = Entry(Episode("resume", "channel", "Sample", "Author", "", 0, byteArrayOf()),
            false, 754123L, "content://example.invalid/audio", null, null, null, 900000L, 1)
        val item = entry.mediaItem()
        assertEquals(0L, entry.mediaItem(resumePoint = 0).resumePoint(entry))
        assertEquals(0L, item.resumePoint(entry.copy(completedCount = 2)))
        val player = compose.runOnUiThread { ExoPlayer.Builder(context).build() }
        var requested: Long? = null
        try {
            compose.runOnUiThread {
                player.setMediaItem(item, 0L)
                context.setContent {
                    MaterialTheme {
                        PlayerSheet(player, entry.copy(position = 10000L), false, {}, {}, {}, {}, null, {}, {},
                            resume = { requested = it })
                    }
                }
            }
            compose.onNodeWithText(context.getString(R.string.resume_at, "12:34")).performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(754123L, requested)
                assertEquals(0L, player.currentPosition)
                assertFalse(player.playWhenReady)
            }
        } finally {
            compose.runOnUiThread { player.release() }
        }
    }

    @Test fun playerControlsAreReachableWithoutStartingAudio() {
        val context = compose.activity
        val entry = Entry(Episode("demo", "patreon:fixture", "Sample", "Author", "Description", 0,
            Addresses.seal("patreon:123:456.m3u8:/cw/fixture")),
            false, 0, null, null, null, null, 10_000L, 0)
        val intent = requireNotNull(entry.episode.postIntent())
        assertEquals("https://www.patreon.com/posts/456", intent.dataString)
        assertNull(intent.`package`)
        assertNull(entry.episode.copy(source = "rss").postIntent())
        var liked = false
        var downloaded = false
        val player = compose.runOnUiThread { ExoPlayer.Builder(context).build() }
        try {
            compose.runOnUiThread {
                val wav = SourceAudio("audio/wav", "audio/raw",
                    android.media.AudioFormat.ENCODING_PCM_16BIT, 96000, 2, -1)
                context.setContent {
                    MaterialTheme {
                        PlayerSheet(player, entry, false, {}, {}, { liked = true },
                            { downloaded = true }, null, {}, {}, wav, resume = {})
                    }
                }
            }
            fun control(id: Int) = compose.onNodeWithContentDescription(context.getString(id))
            val expected = listOf("WAV", context.getString(R.string.source_bits, 16),
                context.getString(R.string.source_khz, "96"), context.getString(R.string.stereo))
            compose.onNodeWithText(expected.joinToString(" · ")).performScrollTo().assertIsDisplayed()
            control(R.string.play).performScrollTo().assertIsDisplayed()
            control(R.string.open_post).performScrollTo().assertIsDisplayed()
            control(R.string.favorite).performScrollTo().performClick()
            control(R.string.download).performScrollTo().performClick()
            compose.waitForIdle()
            assertTrue(liked && downloaded)
        } finally {
            compose.runOnUiThread { player.release() }
        }
    }

    @Test fun refreshPreservesLocalState() {
        val db = Room.inMemoryDatabaseBuilder(compose.activity, Library::class.java).build()
        try {
            val dao = db.dao()
            val url = "https://example.org/sample.mp3?token=fixture"
            val episode = Episode("id", "source", "title", "author", "", 0, Addresses.seal(url))
            dao.save(listOf(episode))
            dao.initialize(listOf(Listening("id", true, 5200)))
            dao.save(listOf(episode.copy(title = "changed")))
            dao.initialize(listOf(Listening("id")))
            val entry = runBlocking { dao.entries().first().single() }
            assertEquals(url, Addresses.open(entry.episode.audio))
            assertEquals("changed", entry.episode.title)
            assertTrue(entry.favorite)
            assertEquals(5200L, entry.position)
        } finally {
            db.close()
        }
    }
}
