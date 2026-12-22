package io.github.exstrim401.mumuru

import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import android.graphics.Bitmap
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

// Keep the previous listening position independent of this run's periodic checkpoints.
internal fun MediaItem.resumePoint(entry: Entry): Long {
    val extras = mediaMetadata.extras ?: return 0L
    if (mediaId != entry.episode.id || extras.getInt("completed") != entry.completedCount) return 0L
    return extras.getLong("resumePoint").coerceAtLeast(0)
}

fun Entry.mediaItem(resumePoint: Long = position) = MediaItem.Builder()
    .setMediaId(episode.id)
    .setUri(local ?: streamReference(episode.audio))
    .apply {
        if (local == null && episode.source.startsWith(PATREON) &&
            Addresses.open(episode.audio).substringBeforeLast(':').endsWith(".m3u8")) {
            setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        }
    }
    .setMediaMetadata(MediaMetadata.Builder()
        .setExtras(android.os.Bundle().apply {
            putBoolean("offline", local != null)
            putLong("resumePoint", resumePoint)
            putInt("completed", completedCount)
        })
        .setTitle(labels(episode.title, episode.body).title)
        .setArtist(episode.author).build())
    .build()

class PlaybackService : MediaSessionService(), Player.Listener {
    private lateinit var session: MediaSession
    private lateinit var player: ExoPlayer
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private var startedId: String? = null
    private var selectionChanged = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var coverJob: Job? = null
    private val queue by lazy { PlaybackQueue.get(this) }
    private var advanceJob: Job? = null
    private var pendingBack: Pair<String, String>? = null
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val mixer by lazy { UsbMixer(applicationContext) }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        resetOutput()
    }
    private fun resetOutput() {
        advanceJob?.cancel()
        player.pause()
        save(player.currentMediaItem, player.currentPosition)
        // Release the old AudioTrack. The next explicit Play negotiates a fresh route.
        player.stop()
        mixer.clear()
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isUsbOutput() || (it.isSink && isJackType(it.type)) }) resetOutput()
        }
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (player.currentMediaItem != null && addedDevices.any {
                    it.isUsbOutput() && prefersPerfect(it.productName.toString()) ||
                        it.isSink && isJackType(it.type) &&
                        audio.jackRoute()?.id == it.id
                }) resetOutput()
        }
    }
    private val checkpoint = object : Runnable {
        override fun run() {
            save(player.currentMediaItem, player.currentPosition)
            if (player.isPlaying) main.postDelayed(this, 10_000)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider(this).apply {
            setSmallIcon(R.drawable.ic_mumuru_notification)
        })
        player = ExoPlayer.Builder(this, AudioDiagnostics.renderers(this, mixer))
            .setMediaSourceFactory(DefaultMediaSourceFactory(StreamCache.factory(this)))
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true).build()
        val openPlayer = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).apply {
                action = SHOW_PLAYER
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val controls = QueueSessionPlayer(player, queue) { id, backwards ->
            advanceTo(id, automatic = false, backwards = backwards)
        }
        session = MediaSession.Builder(this, controls).setSessionActivity(openPlayer).build()
        scope.launch { controls.observeQueue() }
        player.addListener(this)
        scope.launch {
            sleepTimer.monitor(getSystemService(android.app.AlarmManager::class.java)) {
                advanceJob?.cancel()
                player.pause()
                save(player.currentMediaItem, player.currentPosition)
            }
        }
        audioPreferences().registerOnSharedPreferenceChangeListener(preferenceListener)
        audio.registerAudioDeviceCallback(devices, main)
        scope.launch {
            if (!queue.restoreCurrent) return@launch
            val previous = Library.get(applicationContext).dao().lastPlayedEntry() ?: return@launch
            val item = withContext(Dispatchers.IO) {
                runCatching { previous.mediaItem(resumePoint = 0) }.getOrNull()
            } ?: return@launch
            // Loading the timeline alone keeps the player idle and does not open the audio source.
            if (queue.restoreCurrent && !selectionChanged && player.mediaItemCount == 0 && !player.playWhenReady) {
                queue.restoreHistory(listOf(item.mediaId))
                player.setMediaItem(item, previous.position.coerceAtLeast(0))
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onEvents(player: Player, events: Player.Events) {
        val streaming = player.currentMediaItem?.localConfiguration?.uri?.scheme == "mumuru"
        fun androidx.media3.common.Format.source() = SourceAudio(containerMimeType, sampleMimeType,
            pcmEncoding, sampleRate, channelCount, averageBitrate, streaming)
        val track = player.currentTracks.groups.firstNotNullOfOrNull { group ->
            if (group.type != androidx.media3.common.C.TRACK_TYPE_AUDIO) null
            else (0 until group.length).firstOrNull { group.isTrackSelected(it) }?.let { group.getTrackFormat(it) }
        }?.source()
        val input = (player as ExoPlayer).audioFormat?.takeUnless {
            events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)
        }?.source()
        AudioDiagnostics.updateSource(player.currentMediaItem?.mediaId, track?.withAacDetails(input) ?: input)
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        advanceJob?.cancel()
        if (pendingBack?.second != mediaItem?.mediaId) pendingBack = null
        selectionChanged = true
        if (mediaItem == null) sleepTimer.cancel()
        coverJob?.cancel()
        if (mediaItem?.mediaId != startedId) startedId = null
        val id = mediaItem?.mediaId ?: return
        if (mediaItem.mediaMetadata.artworkData != null) return
        coverJob = scope.launch {
            val entry = Library.get(applicationContext).dao().entry(id) ?: return@launch
            val cover = Artwork.load(applicationContext, entry.episode.artwork, entry.feedArtwork) ?: return@launch
            val jpeg = withContext(Dispatchers.Default) {
                ByteArrayOutputStream().apply { cover.compress(Bitmap.CompressFormat.JPEG, 82, this) }.toByteArray()
            }
            if (player.currentMediaItem?.mediaId == id && jpeg.size < 384 * 1024) {
                val metadata = mediaItem.mediaMetadata.buildUpon()
                    .setArtworkData(jpeg, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
                player.replaceMediaItem(0, mediaItem.buildUpon().setMediaMetadata(metadata).build())
            }
        }
    }

    private fun save(item: MediaItem?, position: Long) {
        val id = item?.mediaId ?: return
        writer.execute { Library.get(applicationContext).dao().checkpoint(id, position.coerceAtLeast(0)) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (old.mediaItem?.mediaId != new.mediaItem?.mediaId) save(old.mediaItem, old.positionMs)
        if (reason == Player.DISCONTINUITY_REASON_SEEK) save(new.mediaItem, new.positionMs)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        main.removeCallbacks(checkpoint)
        if (isPlaying) {
            val id = player.currentMediaItem?.mediaId ?: return
            queue.started(id, pendingBack?.takeIf { it.second == id }?.first)
            pendingBack = null
            startedId = id
            val duration = player.duration.takeIf { it > 0 }
            val now = System.currentTimeMillis()
            writer.execute { Library.get(applicationContext).dao().started(id, now, duration) }
            main.postDelayed(checkpoint, 10_000)
        } else if (player.playbackState != Player.STATE_ENDED) checkpoint.run()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) advanceJob?.cancel()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) {
            val id = startedId
            startedId = null
            if (id != null && id == player.currentMediaItem?.mediaId) {
                val duration = player.duration.takeIf { it > 0 }
                val now = System.currentTimeMillis()
                writer.execute { Library.get(applicationContext).dao().completed(id, now, duration) }
            }
            val next = queue.nextAfter(id)
            val advance = next != null && id != null && id == player.currentMediaItem?.mediaId &&
                player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
            if (!advance) {
                player.pause()
                sleepTimer.cancel()
            }
            player.stop()
            player.seekTo(0)
            save(player.currentMediaItem, 0)
            if (advance && next != null) advanceTo(next, automatic = true)
        }
        if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) mixer.clear()
    }

    private fun advanceTo(next: String, automatic: Boolean, backwards: Boolean = false) {
        val current = player.currentMediaItem?.mediaId ?: return
        advanceJob?.cancel()
        advanceJob = scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                runCatching {
                    Library.get(applicationContext).dao().entry(next)?.mediaItem()
                }.getOrNull()
            }
            if (player.currentMediaItem?.mediaId != current) return@launch
            if (automatic && (!player.playWhenReady || player.playbackState != Player.STATE_IDLE)) return@launch
            val target = if (backwards) queue.previousBefore(current) else queue.nextAfter(current)
            if (resolved == null || target != next ||
                sleepTimer.deadline.value?.let { sleepTimer.remainingSeconds(it) == 0L } == true) {
                if (automatic) player.pause()
                return@launch
            }
            advanceJob = null
            pendingBack = if (backwards) current to next else null
            player.startQueuedItem(resolved, automatic)
        }
    }

    override fun onDestroy() {
        sleepTimer.cancel()
        scope.cancel()
        audioPreferences().unregisterOnSharedPreferenceChangeListener(preferenceListener)
        audio.unregisterAudioDeviceCallback(devices)
        main.removeCallbacks(checkpoint)
        player.removeListener(this)
        save(player.currentMediaItem, player.currentPosition)
        session.player.release()
        AudioDiagnostics.clear()
        session.release()
        writer.shutdown()
        super.onDestroy()
    }
}
