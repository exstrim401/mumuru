package io.github.exstrim401.mumuru

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import java.io.File
import java.io.IOException

internal const val STREAM_LIMIT = 2L * 1024 * 1024 * 1024

private const val TOKEN_FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

internal fun streamReference(encrypted: ByteArray) =
    "mumuru://stream/${Base64.encodeToString(encrypted, TOKEN_FLAGS)}"

/** Keep signed addresses and HTTP exception details below the player boundary. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PrivateStream(private val source: DataSource) : DataSource by source {
    private var reference: Uri? = null

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: DataSourceException) {
        throw DataSourceException(e.reason)
    } catch (_: IOException) {
        throw IOException("Audio transfer failed")
    }

    private fun openNetwork(spec: DataSpec): Long = guarded {
        // Mux checks the Patreon referrer on both playlists and individual segments.
        val uri = spec.uri
        val mux = uri.scheme == "https" && uri.host?.endsWith(".mux.com", ignoreCase = true) == true
        source.open(if (mux) spec.withAdditionalHeaders(mapOf("Referer" to "$PATREON_HOME/")) else spec)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        // HLS playlists and segments use HTTPS and never receive Patreon cookies.
        if (uri.scheme == "https") return openNetwork(dataSpec)
        val address = try {
            require(uri.scheme == "mumuru" && uri.host == "stream")
            Addresses.open(Base64.decode(requireNotNull(uri.lastPathSegment), TOKEN_FLAGS))
        } catch (_: Exception) {
            throw IOException("Invalid audio reference")
        }
        val resolved = if (address.startsWith(PATREON)) {
            try {
                Patreon(feedClient).resolve(address)
            } catch (_: Exception) {
                throw IOException("Patreon playback unavailable")
            }
        } else address
        // Media3 needs the playlist base URL to resolve relative segment paths.
        reference = if (address.startsWith(PATREON) && resolved.toUri().path?.endsWith(".m3u8") == true) null else uri
        return openNetwork(dataSpec.withUri(resolved.toUri()))
    }

    override fun getUri() = reference ?: source.uri
    override fun getResponseHeaders() = source.responseHeaders.filterKeys { it.equals("Content-Type", true) }
    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        guarded { source.read(buffer, offset, length) }

    override fun close() {
        reference = null
        guarded { source.close() }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal object StreamCache {
    private var instance: SimpleCache? = null

    @Synchronized
    private fun get(context: Context): SimpleCache {
        instance?.let { return it }
        val app = context.applicationContext
        val cache = SimpleCache(File(app.cacheDir, "streams"), LeastRecentlyUsedCacheEvictor(STREAM_LIMIT),
            StandaloneDatabaseProvider(app))
        try {
            cache.checkInitialization()
        } catch (e: Cache.CacheException) {
            cache.release()
            throw e
        }
        instance = cache
        return cache
    }

    fun size(context: Context) = get(context).cacheSpace

    fun clear(context: Context) = clear(get(context))

    fun clear(cache: Cache) {
        for (key in cache.keys) cache.removeResource(key)
    }

    fun factory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        val http = DefaultHttpDataSource.Factory()
        // DefaultDataSource handles content:// and file:// itself, even if the cache is broken.
        return DefaultDataSource.Factory(app) { PrivateStream(StreamSource({ get(app) }, http)) }
    }
}

/** Open the cache only on the loader thread. Never persist a signed redirect target. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class StreamSource(
    private val cache: () -> Cache,
    private val upstream: DataSource.Factory
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var active: DataSource? = null
    private lateinit var request: DataSpec
    private var delivered = 0L
    private var bypass = false

    override fun addTransferListener(listener: TransferListener) {
        listeners.add(listener)
        active?.addTransferListener(listener)
    }

    private fun cached(): DataSource {
        val store = cache()
        return CacheDataSource.Factory().setCache(store)
            .setCacheKeyFactory { digest(it.uri.toString()) }
            .setUpstreamDataSourceFactory {
                val network = upstream.createDataSource()
                object : DataSource by network {
                    // CacheDataSource otherwise writes the resolved URI into its metadata.
                    override fun getUri(): Uri = request.uri
                }
            }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .createDataSource()
    }

    private fun start(source: DataSource, spec: DataSpec): Long {
        active = source
        listeners.forEach(source::addTransferListener)
        return source.open(spec)
    }

    override fun open(dataSpec: DataSpec): Long {
        request = dataSpec
        delivered = 0
        if (bypass) return start(upstream.createDataSource(), dataSpec)
        return try {
            start(cached(), dataSpec.buildUpon()
                .setFlags(dataSpec.flags or DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build())
        } catch (e: IOException) {
            if (e !is Cache.CacheException && e !is FileDataSource.FileDataSourceException) throw e
            resumeWithoutCache()
        }
    }

    private fun resumeWithoutCache(): Long {
        bypass = true
        try { close() } catch (_: IOException) { /* Discard the failed cache writer. */ }
        return start(upstream.createDataSource(), request.subrange(delivered))
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = try {
            checkNotNull(active).read(buffer, offset, length)
        } catch (e: IOException) {
            // The OS or the listener may have removed a fragment between lookup and open.
            if (bypass || (e !is Cache.CacheException && e !is FileDataSource.FileDataSourceException)) throw e
            resumeWithoutCache()
            checkNotNull(active).read(buffer, offset, length)
        }
        if (count > 0) delivered += count
        return count
    }

    override fun getUri() = active?.uri
    override fun getResponseHeaders() = active?.responseHeaders ?: emptyMap()
    override fun close() {
        val source = active
        active = null
        try { source?.close() } catch (_: Cache.CacheException) { bypass = true }
    }
}
