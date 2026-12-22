package io.github.exstrim401.mumuru

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Environment
import android.os.StatFs
import android.util.Base64
import android.os.SystemClock
import android.provider.MediaStore.Audio.Media
import android.webkit.MimeTypeMap
import androidx.core.net.toUri
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

internal fun validRange(header: String?, offset: Long, total: Long, length: Long): Boolean {
    if (offset <= 0 || total <= offset) return false
    return header == "bytes $offset-${total - 1}/$total" && (length == -1L || length == total - offset)
}

internal fun removePublished(resolver: ContentResolver, dao: LibraryDao, entry: Entry) {
    val uri = entry.local ?: return
    val deleted = resolver.delete(uri.toUri(), null, null)
    if (deleted == 0) {
        val missing = resolver.query(uri.toUri(), arrayOf(Media._ID), null, null, null)
            ?.use { !it.moveToFirst() } ?: false
        check(missing)
    }
    dao.detach(entry.episode.id, uri)
}

private val webAddress = Regex("""(?i)https?://\S+""")
internal fun safeName(text: String) = text.replace(webAddress, "").replace(Regex("""[\\/:*?"<>|\p{Cntrl}]"""), "_")
    .take(64).trim(' ', '.').ifEmpty { "Mumuru" }

internal class DownloadFailure(val reason: String) : Exception()

// Re-evaluate credentials for every redirect and every HLS request.
internal fun mediaRequest(request: Request, cookies: () -> String?): Request {
    val url = request.url
    val builder = request.newBuilder().removeHeader("Cookie").removeHeader("Referer")
    if (url.isHttps && url.port == 443) {
        when {
            url.host == "www.patreon.com" || url.host == "patreon.com" ->
                cookies()?.let { builder.header("Cookie", it) }
            url.host.endsWith(".mux.com") -> builder.header("Referer", "$PATREON_HOME/")
        }
    }
    return builder.build()
}

private const val RESERVE = 16L * 1024 * 1024
private const val COMPLETE_WAV = "complete-wav:"
private const val COMPLETE_FLAC = "complete-flac:"
private const val SCRATCH = "encoding:"

internal fun checkDownloadSpace(available: Long, remaining: Long) {
    if (available < RESERVE || remaining.coerceAtLeast(1) > available - RESERVE) {
        throw DownloadFailure("space")
    }
}

private fun PartialDownload.validator(): String? {
    val value = etag ?: return null
    // Older partial downloads used a quoted HTTP entity tag directly.
    if (value.startsWith('"')) return value
    return runCatching { Addresses.open(Base64.decode(value, Base64.NO_WRAP)) }.getOrNull()
}

internal fun genericAudioType(header: ByteArray, fromName: String?): String {
    fun matches(index: Int, value: String) = header.size >= index + value.length &&
        value.indices.all { header[index + it].toInt() == value[it].code }
    return when {
        (matches(0, "RIFF") || matches(0, "RF64")) && matches(8, "WAVE") -> "audio/wav"
        matches(0, "fLaC") -> "audio/flac"
        matches(0, "OggS") -> "audio/ogg"
        matches(0, "ID3") -> "audio/mpeg"
        matches(4, "ftyp") && fromName?.startsWith("audio/") == true -> fromName
        header.size >= 2 && header[0].toInt() == -1 && header[1].toInt() and 0xe0 == 0xe0 ->
            if (header[1].toInt() and 0x06 == 0) "audio/aac" else "audio/mpeg"
        else -> throw DownloadFailure("format")
    }
}

private fun mediaType(response: Response): Pair<String, String> {
    val ext = response.request.url.pathSegments.last().substringAfterLast('.', "").lowercase()
    val types = MimeTypeMap.getSingleton()
    val raw = response.body?.contentType()?.let { "${it.type}/${it.subtype}" }
    val fromName = types.getMimeTypeFromExtension(ext)
    val mime = when (raw) {
        null, "binary/octet-stream", "application/octet-stream", "application/binary", "audio/octet-stream" ->
            genericAudioType(response.peekBody(32).bytes(), fromName)
        else -> raw
    }
    if (!mime.startsWith("audio/") && mime != "application/ogg") throw DownloadFailure("format")
    val suffix = when (mime) {
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/wav", "audio/wave", "audio/x-wav" -> "wav"
        "audio/x-m4a", "audio/mp4", "audio/m4a" -> if (ext == "m4b") "m4b" else "m4a"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/ogg", "application/ogg" -> if (ext == "opus") "opus" else "ogg"
        else -> if (fromName == mime) ext else types.getExtensionFromMimeType(mime) ?: throw DownloadFailure("format")
    }
    types.getMimeTypeFromExtension(suffix)?.takeIf { it.startsWith("audio/") }?.let { return it to suffix }
    return mime to suffix
}

internal class AudioDownload(
    private val db: Library,
    private val context: Context,
    private val client: OkHttpClient,
    private val encodeWav: Boolean = context.getSharedPreferences("library", 0).getBoolean(ENCODE_WAV, false),
    private val encodingProgress: suspend (Long, Long) -> Unit = { _, _ -> },
    private val availableBytes: () -> Long = {
        StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes
    }
) {
    private val dao = db.dao()
    private val resolver = context.contentResolver
    private val patreonClient by lazy {
        client.newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            chain.proceed(mediaRequest(request) { patreonCookies(request.url) })
        }.build()
    }

    private fun pending(part: PartialDownload): Boolean? =
        resolver.query(part.uri.toUri(), arrayOf(Media.IS_PENDING), null, null, null)?.use {
            if (it.moveToFirst()) it.getInt(0) == 1 else null
        }

    private fun cleanScratch(id: String) {
        val part = dao.partial(SCRATCH + id) ?: return
        if (pending(part) == true) resolver.delete(part.uri.toUri(), null, null)
        dao.forgetPartial(part.id)
    }

    fun discard(id: String) {
        cleanScratch(id)
        val part = dao.partial(id) ?: return
        when (pending(part)) {
            true -> resolver.delete(part.uri.toUri(), null, null)
            false -> dao.downloaded(id, part.uri)
            null -> Unit
        }
        dao.forgetPartial(id)
    }

    private fun insertPending(item: Episode, mime: String, suffix: String): android.net.Uri {
        val date = if (item.published > 0) {
            "${Instant.ofEpochMilli(item.published).atZone(ZoneOffset.UTC).toLocalDate()} - "
        } else ""
        val values = ContentValues().apply {
            put(Media.DISPLAY_NAME, "$date${safeName(labels(item.title, "").title)}.$suffix")
            put(Media.RELATIVE_PATH, "Music/ASMR/${safeName(item.author)}/")
            put(Media.MIME_TYPE, mime)
            put(Media.IS_PENDING, 1)
        }
        return resolver.insert(Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException()
    }

    private fun create(item: Episode, hash: String, mime: String, suffix: String,
                       total: Long = -1, validator: String? = null): PartialDownload {
        discard(item.id)
        val etag = validator?.takeIf { it.startsWith('"') && it.endsWith('"') }
            ?.let { Base64.encodeToString(Addresses.seal(it), Base64.NO_WRAP) }
        val uri = insertPending(item, mime, suffix)
        val part = PartialDownload(item.id, uri.toString(), hash, etag, total)
        try {
            dao.save(part)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return part
    }

    // Keep the completed WAV pending until libFLAC verifies the entire encoded stream.
    private suspend fun compress(item: Episode, original: PartialDownload): PartialDownload {
        if (!encodeWav || !NativeFlac.available) return original
        val source = original.uri.toUri()
        val hash = original.urlHash.removePrefix(COMPLETE_WAV)
        try {
            val fd = resolver.openFileDescriptor(source, "r") ?: return original
            val target = ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                val pcm = input.channel.wavPcm() ?: return original
                dao.save(original.copy(urlHash = COMPLETE_WAV + hash, etag = null))
                val uri = insertPending(item, "audio/flac", "flac")
                try {
                    dao.save(PartialDownload(SCRATCH + item.id, uri.toString(), hash, null, -1))
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
                resolver.openFileDescriptor(uri, "rw")?.use { output ->
                    if (!input.channel.encodeFlac(pcm, output.fd, availableBytes, encodingProgress)) return original
                    android.system.Os.fsync(output.fileDescriptor)
                } ?: return original
                uri
            }
            currentCoroutineContext().ensureActive()
            val encoded = original.copy(uri = target.toString(),
                urlHash = COMPLETE_FLAC + hash, etag = null, total = -1)
            // Atomically switch the publication and cleanup roles, including across process death.
            db.runInTransaction {
                dao.save(encoded)
                dao.save(original.copy(id = SCRATCH + item.id))
            }
            return encoded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A failed optional conversion must not cost another network download.
            return original
        } finally {
            runCatching { cleanScratch(item.id) }
        }
    }

    private fun finish(part: PartialDownload) {
        db.runInTransaction {
            dao.downloaded(part.id, part.uri)
            dao.forgetPartial(part.id)
        }
    }

    private suspend fun publish(part: PartialDownload) {
        currentCoroutineContext().ensureActive()
        val values = ContentValues().apply { put(Media.IS_PENDING, 0) }
        check(resolver.update(part.uri.toUri(), values, null, null) == 1)
        finish(part)
    }

    suspend fun fetch(item: Episode, report: suspend (Long, Long) -> Unit) {
        cleanScratch(item.id)
        val existing = dao.partial(item.id)
        if (existing != null && pending(existing) == false) {
            // Publication succeeded before a previous process stopped.
            finish(existing)
            return
        }
        val reference = Addresses.open(item.audio)
        // A rotated signature can resume only with a matching strong ETag and range.
        val hash = digest(reference)
        if (existing != null && existing.urlHash == COMPLETE_FLAC + hash && pending(existing) == true) {
            publish(existing)
            return
        }
        if (existing != null && existing.urlHash == COMPLETE_WAV + hash && pending(existing) == true) {
            publish(compress(item, existing))
            return
        }
        val url = if (item.source.startsWith(PATREON)) {
            val resolved = try {
                Patreon(feedClient).resolve(reference)
            } catch (e: HttpFailure) {
                if (e.code == 408 || e.code == 429 || e.code >= 500) throw IOException()
                throw DownloadFailure("access")
            } catch (e: IllegalArgumentException) {
                throw DownloadFailure("access")
            } catch (e: NoSuchElementException) {
                throw DownloadFailure("access")
            }
            val target = httpsUrl(resolved) ?: throw DownloadFailure("format")
            if (target.encodedPath.endsWith(".m3u8", ignoreCase = true)) {
                checkDownloadSpace(availableBytes(), -1)
                val part = create(item, hash, "audio/mp4", "m4a")
                try {
                    resolver.openFileDescriptor(part.uri.toUri(), "rw")?.use { file ->
                        downloadHls(context, patreonClient, resolved, file, availableBytes, report)
                    } ?: throw IOException()
                } catch (e: Exception) {
                    // An unfinished M4A cannot be resumed with a byte range.
                    discard(item.id)
                    throw e
                }
                publish(part)
                return
            }
            resolved
        } else reference
        val offset = existing?.let {
            try {
                resolver.openFileDescriptor(it.uri.toUri(), "r")?.use { file -> file.statSize }
            } catch (_: FileNotFoundException) { null }
        } ?: 0L
        val resume = existing?.takeIf {
            it.urlHash == hash && it.etag != null && offset in 1 until it.total
        }
        if (resume != null && transfer(item, url, hash, resume, offset, report)) return
        currentCoroutineContext().ensureActive()
        transfer(item, url, hash, null, 0, report)
    }

    private suspend fun transfer(
        item: Episode, url: String, hash: String, part: PartialDownload?, offset: Long,
        report: suspend (Long, Long) -> Unit
    ): Boolean = coroutineScope {
        val validator = part?.validator()
        if (part != null && validator == null) return@coroutineScope false
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (part != null) {
                header("Range", "bytes=$offset-")
                header("If-Range", requireNotNull(validator))
            }
        }.build()
        val call = (if (item.source.startsWith(PATREON)) patreonClient else client).newCall(request)
        val cancellation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                if (response.code == 408 || response.code == 429 || response.code >= 500) throw IOException()
                if (response.code in listOf(401, 403, 404, 410)) throw DownloadFailure("access")
                val body = requireNotNull(response.body)
                require(response.header("Content-Encoding", "identity").equals("identity", true))
                val append = response.code == 206 && part != null &&
                    response.header("ETag") == validator &&
                    validRange(response.header("Content-Range"), offset, part.total, body.contentLength())
                if (part != null && !append && response.code in listOf(206, 412, 416)) return@use false
                if (!append && response.code != 200) throw DownloadFailure("http:${response.code}")
                checkDownloadSpace(availableBytes(), if (append) requireNotNull(part).total - offset else body.contentLength())
                val active = if (append) requireNotNull(part) else {
                    val (mime, suffix) = mediaType(response)
                    create(item, hash, mime, suffix, body.contentLength(), response.header("ETag"))
                }
                val uri = active.uri.toUri()
                val fd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException()
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
                    var bytes = if (append) offset else 0L
                    check(out.channel.size() == bytes)
                    out.channel.position(bytes)
                    val buffer = ByteArray(64 * 1024)
                    val input = body.byteStream()
                    var last = 0L
                    var nextCheck = bytes + 4L * 1024 * 1024
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes + count >= nextCheck) {
                            checkDownloadSpace(availableBytes(), if (active.total < 0) count.toLong() else active.total - bytes)
                            nextCheck = bytes + 4L * 1024 * 1024
                        }
                        out.write(buffer, 0, count)
                        bytes += count
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 500) {
                            report(bytes, active.total)
                            last = now
                        }
                    }
                    if (bytes == 0L || active.total >= 0 && active.total != bytes) throw IOException()
                }
                publish(compress(item, active))
                true
            }
        } finally {
            cancellation.cancel()
        }
    }
}
