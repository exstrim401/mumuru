package io.github.exstrim401.mumuru

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

internal val feedClient = OkHttpClient.Builder().followSslRedirects(false)
    .callTimeout(60, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
private val syncLock = Mutex()
internal class HttpFailure(val code: Int, val deadline: Long?) : Exception()

internal fun retryDeadline(header: String?, now: Long): Long? {
    if (header == null) return null
    header.toLongOrNull()?.takeIf { it >= 0 }?.let {
        return now + it.coerceAtMost((Long.MAX_VALUE - now) / 1000) * 1000
    }
    return runCatching {
        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.getOrNull()
}

internal class FeedRefresh(private val db: Library, private val client: OkHttpClient = feedClient) {
    private val dao = db.dao()

    suspend fun add(raw: String) = syncLock.withLock { fetch(raw, null) }

    suspend fun sync(id: String, automatic: Boolean = false): Boolean = syncLock.withLock {
        val old = dao.feed(id) ?: return@withLock true
        val now = System.currentTimeMillis()
        if ((old.retryAfter ?: 0) > now) return@withLock false
        if (automatic && old.parserVersion == RSS_PARSER_VERSION && old.failure == null &&
            now - (old.refreshed ?: 0) < 15 * 60_000L) return@withLock true
        try {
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
            save(raw, patreonSource(raw), Patreon(client).feed(raw), null, old == null)
            return
        }
        val url = requireNotNull(httpsUrl(raw))
        val source = digest(url.toString())
        val request = Request.Builder().url(url)
        val validator = old?.takeIf { it.parserVersion == RSS_PARSER_VERSION }?.validator?.let(Addresses::open)
        if (validator != null) {
            request.header(if (validator.startsWith("E")) "If-None-Match" else "If-Modified-Since", validator.drop(1))
        }
        val (feed, next) = client.newCall(request.build()).execute().use {
            if (it.code == 304 && old != null && validator != null) {
                store(old.copy(refreshed = System.currentTimeMillis(), failure = null, retryAfter = null), false)
                return
            }
            if (it.code != 200) throw HttpFailure(it.code, retryDeadline(it.header("Retry-After"), System.currentTimeMillis()))
            val stream = requireNotNull(it.body).source()
            require(!stream.request(16L * 1024 * 1024 + 1))
            val tag = it.header("ETag")?.let { value -> "E$value" }
                ?: it.header("Last-Modified")?.let { value -> "D$value" }
            parseRss(stream.readUtf8().removePrefix("\uFEFF")) to tag
        }
        save(url.toString(), source, feed, next, old == null)
    }

    private fun save(address: String, source: String, feed: Feed, next: String?, adding: Boolean) {
        require(feed.posts.isNotEmpty())
        val rows = feed.posts.map {
            Episode(digest(source + it.identity), source, it.title, feed.title, it.body, it.date,
                Addresses.seal(it.audio), it.artwork?.let(Addresses::seal), it.duration)
        }
        store(Subscription(source, feed.title, Addresses.seal(address),
            feed.artwork?.let(Addresses::seal), System.currentTimeMillis(), RSS_PARSER_VERSION,
            next?.let(Addresses::seal)), adding, rows)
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
        var failed = false
        for (feed in db.dao().feeds().first()) {
            ensureActive()
            if (applicationContext.syncHours() == 0) return@withContext Result.success()
            if (!refresh.sync(feed.id, automatic = true)) failed = true
        }
        if (failed && runAttemptCount < 3) Result.retry() else Result.success()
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
