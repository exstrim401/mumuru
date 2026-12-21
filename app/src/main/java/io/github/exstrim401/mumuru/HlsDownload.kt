package io.github.exstrim401.mumuru

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.transformer.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import java.io.IOException

/** Export the audio track into the pending MediaStore file. Interrupted exports restart. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal suspend fun downloadHls(
    context: Context, client: OkHttpClient, url: String, file: ParcelFileDescriptor,
    availableBytes: () -> Long, report: suspend (Long, Long) -> Unit
) {
    val done = CompletableDeferred<Unit>()
    val transformer = withContext(Dispatchers.Main) {
        val sources = HlsMediaSource.Factory(OkHttpDataSource.Factory(client))
        val loader = ExoPlayerAssetLoader.Factory(context, DefaultDecoderFactory.Builder(context).build(),
            Clock.DEFAULT, sources, { app ->
                DefaultTrackSelector(app).apply {
                    setParameters(buildUponParameters().setForceLowestBitrate(true))
                }
            }, null, null)
        Transformer.Builder(context).setAssetLoaderFactory(loader)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (exportResult.audioMimeType == null) done.completeExceptionally(DownloadFailure("format"))
                    else done.complete(Unit)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    val error = when (exportException.errorCode) {
                        ExportException.ERROR_CODE_IO_BAD_HTTP_STATUS -> DownloadFailure("access")
                        in 2000..2999 -> IOException()
                        else -> DownloadFailure("format")
                    }
                    done.completeExceptionally(error)
                }
            }).build()
    }
    try {
        withContext(Dispatchers.Main) {
            val media = MediaItem.Builder().setUri(url).setMimeType(MimeTypes.APPLICATION_M3U8).build()
            val audio = EditedMediaItem.Builder(media).setRemoveVideo(true).build()
            // Transformer takes a filesystem path; keep the descriptor open until it finishes.
            transformer.start(audio, "/proc/self/fd/${file.fd}")
        }
        while (withTimeoutOrNull(500) { done.await() } == null) {
            checkDownloadSpace(availableBytes(), -1)
            report(file.statSize, -1)
        }
        if (file.statSize <= 0) throw IOException()
    } finally {
        withContext(NonCancellable + Dispatchers.Main) { transformer.cancel() }
    }
}
