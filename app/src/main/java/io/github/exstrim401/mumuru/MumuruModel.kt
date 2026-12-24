package io.github.exstrim401.mumuru

import android.app.Application
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.FileNotFoundException

class MumuruModel(app: Application) : AndroidViewModel(app) {
    private val db = Library.get(app)
    private val resolver = app.contentResolver
    private val refresh = FeedRefresh(db)
    val feeds = db.dao().feeds()
    val entries = db.dao().entries()
    val tags = db.dao().tags()
    val folders = db.folderDao().folders()
    fun search(expression: String) = db.dao().search(expression)
    val busy = MutableStateFlow(false)
    val downloads = Downloads(app)
    val error = MutableStateFlow<Int?>(null)
    // Keep private drafts across rotation without writing them to saved instance state.
    val feedDraft = MutableStateFlow<String?>(null)
    private val interval = MutableStateFlow<Int>(app.syncHours())
    val backgroundHours = interval.asStateFlow()

    fun setSyncHours(hours: Int) {
        require(hours in syncIntervals)
        getApplication<Application>().getSharedPreferences("library", 0).edit { putInt("syncHours", hours) }
        interval.value = hours
    }

    init {
        viewModelScope.launch(Dispatchers.IO) { db.dao().rebuildSearch() }
        viewModelScope.launch {
            feeds.combine(interval) { rows, hours -> if (rows.isEmpty()) 0 else hours }.distinctUntilChanged().collect {
                FeedWorker.schedule(app, it)
            }
        }
        viewModelScope.launch {
            val stale = feeds.first().filter {
                it.parserVersion != RSS_PARSER_VERSION || it.refreshed == null ||
                    System.currentTimeMillis() - it.refreshed >= 15 * 60_000L
            }
            if (stale.isNotEmpty()) sync(stale, automatic = true)
        }
    }

    fun toggle(id: String) = viewModelScope.launch { db.dao().toggle(id) }

    fun saveFolder(id: Long, name: String, hide: Boolean, tags: Set<String>) =
        changeFolders { save(id, name, hide, tags) }

    fun addFolderTag(id: Long, tag: String) = changeFolders { addTags(listOf(TagFolderTag(id, tag))) }

    fun moveFolder(id: Long, delta: Int) = changeFolders { move(id, delta) }

    fun deleteFolder(id: Long) = changeFolders { delete(id) }

    private fun changeFolders(change: FolderDao.() -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try {
            db.folderDao().change()
        } catch (_: android.database.SQLException) {
            error.value = R.string.folder_error
        }
    }

    fun sync(addresses: List<Subscription>, add: String? = null, automatic: Boolean = false) {
        if (!busy.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                if (add != null) refresh.add(add)
                else for (feed in refresh.syncAll(addresses, automatic)) {
                    error.value =
                        if (feed.id.startsWith(PATREON)) R.string.patreon_error else R.string.sync_failed
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error.value = if (add?.startsWith(PATREON) == true) R.string.patreon_error else R.string.feed_error
            } finally {
                busy.value = false
            }
        }
    }

    fun unsubscribe(id: String) = viewModelScope.launch(Dispatchers.IO) { db.dao().unsubscribe(id) }

    fun checkDownloads() = viewModelScope.launch(Dispatchers.IO) {
        for (file in db.dao().savedFiles()) {
            val uri = file.local ?: continue
            try {
                resolver.openFileDescriptor(uri.toUri(), "r")?.close()
            } catch (_: FileNotFoundException) {
                db.dao().detach(file.id, uri)
            } catch (_: SecurityException) {
                error.value = R.string.download_error
            }
        }
    }

    fun removeDownload(entry: Entry) = viewModelScope.launch(Dispatchers.IO) {
        try {
            removePublished(resolver, db.dao(), entry)
        } catch (_: Exception) {
            error.value = R.string.remove_error
        }
    }
}
