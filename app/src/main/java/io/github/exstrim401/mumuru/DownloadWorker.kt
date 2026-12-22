package io.github.exstrim401.mumuru

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val AUDIO = "manual-audio"
private const val PREFIX = "episode:"
private const val CANCEL = "discard-partial"
private const val RETRIES = 3

data class Transfer(val running: Boolean, val failed: Boolean, val bytes: Long, val total: Long, val error: String?,
                    val encoding: Boolean = false)

internal fun downloadInput(id: String, cancel: Boolean): Data {
    require(id.matches(Regex("[0-9a-f]{64}")))
    return workDataOf("id" to id, CANCEL to cancel)
}

class Downloads(context: Context) {
    private val manager = WorkManager.getInstance(context)
    val transfers = manager.getWorkInfosByTagFlow(AUDIO).map { jobs ->
        jobs.filter { !it.state.isFinished || it.state == WorkInfo.State.FAILED }
            .associate { job ->
                val id = job.tags.first { it.startsWith(PREFIX) }.removePrefix(PREFIX)
                id to Transfer(job.state == WorkInfo.State.RUNNING, job.state == WorkInfo.State.FAILED,
                    job.progress.getLong("bytes", 0), job.progress.getLong("total", -1),
                    job.outputData.getString("error"), job.progress.getBoolean("encoding", false))
            }
    }

    fun enqueue(id: String, cancel: Boolean = false) {
        val work = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(downloadInput(id, cancel))
            .addTag(AUDIO).addTag(PREFIX + id)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        if (!cancel) {
            work.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        }
        // Replacement cancels the running transfer and schedules cleanup even when offline.
        manager.enqueueUniqueWork(PREFIX + id,
            if (cancel) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, work.build())
    }
}

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private val client = OkHttpClient.Builder().followSslRedirects(false)
            .readTimeout(30, TimeUnit.SECONDS).build()
        private val locks = Array(32) { Mutex() }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("id") ?: return@withContext Result.failure()
        val db = Library.get(applicationContext)
        val storage = AudioDownload(db, applicationContext, client, encodingProgress = { bytes, total ->
            setProgress(workDataOf("bytes" to bytes, "total" to total, "encoding" to true))
        })
        locks[id.hashCode().mod(locks.size)].withLock {
            try {
                if (inputData.getBoolean(CANCEL, false)) {
                    storage.discard(id)
                } else {
                    val entry = db.dao().entry(id) ?: return@withLock Result.failure()
                    if (entry.local == null) storage.fetch(entry.episode) { bytes, total ->
                        setProgress(workDataOf("bytes" to bytes, "total" to total))
                    }
                }
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadFailure) {
                Result.failure(workDataOf("error" to e.reason))
            } catch (e: Exception) {
                val full = generateSequence<Throwable>(e) { it.cause }.any {
                    it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC ||
                        it is android.database.sqlite.SQLiteFullException
                }
                when {
                    full -> Result.failure(workDataOf("error" to "space"))
                    e is IOException && runAttemptCount < RETRIES -> Result.retry()
                    else -> Result.failure()
                }
            }
        }
    }
}
