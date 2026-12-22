package io.github.exstrim401.mumuru

import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.combine

internal fun Player.startQueuedItem(item: MediaItem, automatic: Boolean) {
    setMediaItem(item, 0L)
    prepare()
    // Explicit skips also start playback from pause.
    if (!automatic) play()
}

/** Expose the manual queue without preloading its entries in ExoPlayer. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class QueueSessionPlayer(
    player: Player,
    private val queue: PlaybackQueue,
    private val skip: (id: String, backwards: Boolean) -> Unit
) : ForwardingSimpleBasePlayer(player) {
    suspend fun observeQueue() {
        combine(queue.ids, queue.previous) { _, _ -> Unit }.collect { invalidateState() }
    }

    override fun getState(): State {
        val state = super.getState()
        val commands = state.availableCommands.buildUpon()
        val current = player.currentMediaItem?.mediaId
        if (queue.previousBefore(current) != null) {
            commands.add(Player.COMMAND_SEEK_TO_PREVIOUS).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        } else {
            commands.remove(Player.COMMAND_SEEK_TO_PREVIOUS).remove(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        if (queue.nextAfter(current) != null) {
            commands.add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        } else {
            commands.remove(Player.COMMAND_SEEK_TO_NEXT).remove(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }
        return state.buildUpon().setAvailableCommands(commands.build()).build()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) {
            queue.nextAfter(player.currentMediaItem?.mediaId)?.let { skip(it, false) }
            return Futures.immediateVoidFuture()
        }
        if (seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) {
            queue.previousBefore(player.currentMediaItem?.mediaId)?.let { skip(it, true) }
            return Futures.immediateVoidFuture()
        }
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }
}
