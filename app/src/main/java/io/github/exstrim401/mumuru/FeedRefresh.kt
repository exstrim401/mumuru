package io.github.exstrim401.mumuru

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

internal val feedClient = OkHttpClient.Builder().followSslRedirects(false)
    .callTimeout(60, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
// Share limits across foreground refresh and WorkManager. Keep Patreon sequential.
private val requests = Semaphore(3)
private val rssLocks = Array(64) { Mutex() }
private val patreonLock = Mutex()
private fun syncLock(id: String) = if (id.startsWith(PATREON)) patreonLock else rssLocks[id.hashCode().mod(rssLocks.size)]
internal class HttpFailure(val code: Int, val deadline: Long?) : Exception()

private fun Post.revision(author: String) = digest(buildString {
    // Length prefixes distinguish nulls, embedded delimiters and empty fields.
    for (field in listOf(author, title, body, date.toString(), audio, artwork, duration?.toString())) {
        append(field?.length ?: -1).append(':')
        if (field != null) append(field)
    }
    postUrl?.let { append(it.length).append(':').append(it) }
})

internal fun retryDeadline(header: String?, now: Long): Long? {
    if (header == null) return null
    header.toLongOrNull()?.takeIf { it >= 0 }?.let {
        return now + it.coerceAtMost((Long.MAX_VALUE - now) / 1000) * 1000
    }
    return runCatching {
        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
}

internal class FeedRefresh(private val db: Library, private val client: OkHttpClient = feedClient,
                           private val patreon: Patreon = Patreon(client)) {
    private val dao = db.dao()

    suspend fun add(raw: String) {
        val id = if (raw.startsWith(PATREON)) patreonSource(raw) else digest(requireNotNull(httpsUrl(raw)).toString())
        syncLock(id).withLock { requests.withPermit { fetch(raw, null) } }
    }

    suspend fun syncAll(feeds: List<Subscription>, automatic: Boolean = false,
                        enabled: () -> Boolean = { true }): List<Subscription> = coroutineScope {
        feeds.map { feed ->
            async(Dispatchers.IO) {
                if (sync(feed.id, automatic, enabled)) null else feed
            }
        }.awaitAll().filterNotNull()
    }

    suspend fun sync(id: String, automatic: Boolean = false, enabled: () -> Boolean = { true }): Boolean =
        syncLock(id).withLock { requests.withPermit { !enabled() || syncOne(id, automatic) } }

    private fun syncOne(id: String, automatic: Boolean): Boolean {
        val old = dao.feed(id) ?: return true
        val now = System.currentTimeMillis()
        if ((old.retryAfter ?: 0) > now) return false
        if (automatic && old.parserVersion == RSS_PARSER_VERSION && old.failure == null &&
            now - (old.refreshed ?: 0) < 15 * 60_000L) return true
        return try {
            fetch(Addresses.open(old.address), old)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val http = e as? HttpFailure
            store(old.copy(failure = http?.code ?: 0, retryAfter = http?.deadline), false)
            false
        }
    }

    private fun fetch(raw: String, old: Subscription?) {
        if (raw.startsWith(PATREON)) {
            val source = patreonSource(raw)
            val now = System.currentTimeMillis()
            val lastFull = old?.fullRefresh
            val incremental = lastFull != null && old.parserVersion == RSS_PARSER_VERSION &&
                now - lastFull in 0 until TimeUnit.DAYS.toMillis(1)
            val known = if (incremental) dao.revisions(source).mapTo(hashSetOf()) { it.id } else emptySet()
            val feed = patreon.feed(raw) { page ->
                incremental && page.title == old?.title && page.posts.isNotEmpty() &&
                    page.posts.all { digest(source + it.identity) in known }
            }
            save(raw, source, feed, null, old, fullRefresh = if (incremental) lastFull else now)
            return
        }
        val url = requireNotNull(httpsUrl(raw))
        val source = digest(url.toString())
        val request = Request.Builder().url(url)
        val validator = old?.takeIf { it.parserVersion == RSS_PARSER_VERSION }?.validator?.let(Addresses::open)
        if (validator != null) {
            request.header(if (validator.startsWith("E")) "If-None-Match" else "If-Modified-Since", validator.drop(1))
        }
        val (xml, next) = client.newCall(request.build()).execute().use {
            if (it.code == 304 && old != null && validator != null) {
                store(old.copy(refreshed = System.currentTimeMillis(), failure = null, retryAfter = null), false)
                return
            }
            if (it.code != 200) throw HttpFailure(it.code, retryDeadline(it.header("Retry-After"), System.currentTimeMillis()))
            val stream = requireNotNull(it.body).source()
            require(!stream.request(16L * 1024 * 1024 + 1))
            val tag = it.header("ETag")?.let { value -> "E$value" }
                ?: it.header("Last-Modified")?.let { value -> "D$value" }
            stream.readUtf8().removePrefix("\uFEFF") to tag
        }
        val hash = digest(xml)
        if (old?.parserVersion == RSS_PARSER_VERSION && old.rssHash == hash) {
            store(old.copy(refreshed = System.currentTimeMillis(), failure = null, retryAfter = null,
                validator = if (next == validator) old.validator else next?.let(Addresses::seal)), false)
            return
        }
        save(url.toString(), source, parseRss(xml, url.toString()), next, old, rssHash = hash)
    }

    private fun save(address: String, source: String, feed: Feed, next: String?, old: Subscription?,
                     rssHash: String? = null, fullRefresh: Long? = null) {
        require(feed.posts.isNotEmpty())
        val previous = dao.revisions(source).associate { it.id to it.contentHash }
        val sealMedia by lazy(LazyThreadSafetyMode.NONE) { Addresses.mediaBatch() }
        val rows = feed.posts.associateBy { it.identity }.values.mapNotNull {
            val id = digest(source + it.identity)
            val revision = it.revision(feed.title)
            if (previous[id] == revision) return@mapNotNull null
            Episode(id, source, it.title, feed.title, it.body, it.date,
                sealMedia(it.audio), it.artwork?.let(sealMedia), it.duration, revision, it.postUrl?.let(sealMedia))
        }
        store(Subscription(source, feed.title, old?.address ?: Addresses.seal(address),
            feed.artwork?.let(Addresses::seal), System.currentTimeMillis(), RSS_PARSER_VERSION,
            next?.let(Addresses::seal), rssHash = rssHash, fullRefresh = fullRefresh), old == null, rows)
    }

    private fun store(feed: Subscription, adding: Boolean, rows: List<Episode> = emptyList()) {
        db.runInTransaction {
            // A response may arrive after the listener has unsubscribed.
            if (!adding && dao.feed(feed.id) == null) return@runInTransaction
            dao.save(feed)
            if (rows.isNotEmpty()) {
                dao.save(rows)
                dao.initialize(rows.map { Listening(it.id) })
            }
        }
    }
}

internal val syncIntervals = listOf(0, 1, 3, 6, 12, 24)
internal fun Context.syncHours() = getSharedPreferences("library", 0).getInt("syncHours", 0)
    .takeIf { it in syncIntervals } ?: 0

class FeedWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val db = Library.get(applicationContext)
        val refresh = FeedRefresh(db)
        val failed = refresh.syncAll(db.dao().feeds().first(), automatic = true) { applicationContext.syncHours() != 0 }
        if (failed.isNotEmpty() && runAttemptCount < 3 && applicationContext.syncHours() != 0)
            Result.retry() else Result.success()
    }

    companion object {
        private const val NAME = "periodic-rss"
        fun schedule(context: Context, hours: Int) {
            val manager = WorkManager.getInstance(context)
            if (hours == 0) {
                manager.cancelUniqueWork(NAME)
                return
            }
            val work = PeriodicWorkRequestBuilder<FeedWorker>(hours.toLong(), TimeUnit.HOURS)
                .setInitialDelay(hours.toLong(), TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()
            manager.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, work)
        }
    }
}
