package io.github.exstrim401.mumuru

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SHOW_PLAYER = "io.github.exstrim401.mumuru.SHOW_PLAYER"

class MainActivity : ComponentActivity() {
    private val model by viewModels<MumuruModel>()
    private var showPlayer by mutableStateOf(false)
    private fun handleIntent(request: Intent) {
        when (request.action) {
            SHOW_PLAYER -> showPlayer = true
            Intent.ACTION_VIEW -> if (request.scheme == "podcast") {
                val address = feedAddress(request.dataString.orEmpty())
                request.data = null
                if (address == null) model.error.value = R.string.feed_error
                else model.feedDraft.value = address
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }
    override fun onResume() {
        super.onResume()
        model.checkDownloads()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            var theme by remember { mutableIntStateOf(prefs.getInt("theme", 2)) }
            val dark = theme == 1 || (theme == 2 && isSystemInDarkTheme())
            MaterialTheme(if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)) {
                LibraryScreen(model, theme, showPlayer, { showPlayer = false }) {
                    theme = it
                    prefs.edit { putInt("theme", it) }
                }
            }
        }
    }
}

private val tabs = listOf(
    R.string.feed to Icons.Rounded.GraphicEq,
    R.string.favorites to Icons.Rounded.Favorite,
    R.string.subscriptions to Icons.Rounded.Subscriptions,
    R.string.downloads to Icons.Rounded.Download
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryScreen(model: MumuruModel, theme: Int, showPlayer: Boolean,
                          consumePlayerRequest: () -> Unit, changeTheme: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feeds by model.feeds.collectAsStateWithLifecycle(emptyList())
    val entries by model.entries.collectAsStateWithLifecycle(emptyList())
    val queue = remember { PlaybackQueue.get(context) }
    val queued by queue.ids.collectAsStateWithLifecycle()
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    val tagRows by model.tags.collectAsStateWithLifecycle(null)
    val tags = tagRows.orEmpty()
    val folderRows by model.folders.collectAsStateWithLifecycle(null)
    val folders = folderRows.orEmpty()
    var folderId by rememberSaveable { mutableLongStateOf(MAIN_FEED) }
    var folderAction by rememberSaveable { mutableStateOf<FolderAction?>(null) }
    LaunchedEffect(folderRows, folderId) {
        if (folderRows != null && folderId > 0 && folders.none { it.folder.id == folderId }) {
            folderId = MAIN_FEED
        }
    }
    val byEpisode = remember(tags) {
        tags.groupBy { it.episodeId }.mapValues { (_, rows) -> rows.mapTo(hashSetOf()) { it.normalized } }
    }
    val names = remember(tags) { tags.associate { it.normalized to it.label } }
    val busy by model.busy.collectAsStateWithLifecycle()
    val transfers by model.downloads.transfers.collectAsStateWithLifecycle(emptyMap())
    val scheduled = transfers.keys
    val error by model.error.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var author by rememberSaveable { mutableStateOf<String?>(null) }
    var history by rememberSaveable { mutableStateOf(false) }
    var libraryQuery by rememberSaveable { mutableStateOf("") }
    var historyQuery by rememberSaveable { mutableStateOf("") }
    val query = if (history) historyQuery else libraryQuery
    var libraryFilter by rememberSaveable { mutableStateOf(TagFilter()) }
    var historyFilter by rememberSaveable { mutableStateOf(TagFilter()) }
    var choosingTags by rememberSaveable { mutableStateOf(false) }
    val filter = if (history) historyFilter else libraryFilter
    fun changeFilter(value: TagFilter) {
        if (history) historyFilter = value else libraryFilter = value
    }
    val expression = remember(query) { searchExpression(query) }
    val found = key(expression) {
        if (expression.isBlank()) null else {
            val hits by remember(expression) { model.search(expression) }.collectAsStateWithLifecycle(emptyList())
            remember(hits) { hits.toHashSet() }
        }
    }
    fun changeQuery(value: String) {
        if (history) historyQuery = value else libraryQuery = value
    }
    var unplayed by rememberSaveable { mutableStateOf(false) }
    var offline by rememberSaveable { mutableStateOf(false) }
    val prefs = remember { context.getSharedPreferences("library", 0) }
    var order by remember {
        mutableStateOf(FavoriteOrder.entries.find { it.name == prefs.getString("order", null) } ?: FavoriteOrder.ADDED)
    }
    val lists = rememberSaveableStateHolder()
    var settings by rememberSaveable { mutableStateOf(false) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }
    val feedDraft by model.feedDraft.collectAsStateWithLifecycle()
    var patreon by rememberSaveable { mutableStateOf(false) }
    var confirmPatreon by rememberSaveable { mutableStateOf(false) }
    var download by remember { mutableStateOf<Episode?>(null) }
    fun requestDownload(episode: Episode) {
        if (prefs.getBoolean("sharedDownloadsConfirmed", false)) {
            model.downloads.enqueue(episode.id)
        } else {
            download = episode
        }
    }
    var remove by remember { mutableStateOf<Entry?>(null) }
    var player by remember { mutableStateOf<MediaController?>(null) }
    var pendingPlay by remember { mutableStateOf<Job?>(null) }
    var current by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    BackHandler(enabled = history && !expanded) { history = false }

    DisposableEffect(context) {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        val listener = object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                current = p.currentMediaItem?.mediaId
                playing = p.playWhenReady && p.playerError == null
            }
            override fun onPlayerError(exception: PlaybackException) {
                model.error.value = R.string.play_error
            }
        }
        future.addListener({
            if (!future.isCancelled) runCatching {
                val controller = future.get()
                player = controller
                controller.addListener(listener)
                current = controller.currentMediaItem?.mediaId
                playing = controller.playWhenReady && controller.playerError == null
            }.onFailure { model.error.value = R.string.play_error }
        }, context.mainExecutor)
        onDispose {
            player?.removeListener(listener)
            MediaController.releaseFuture(future)
        }
    }
    val message = error?.let { stringResource(it) }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            model.error.value = null
        }
    }
    fun play(entry: Entry, resumeAt: Long? = null, fromFeed: Boolean = false) {
        val controller = player ?: return
        pendingPlay?.cancel()
        val same = current == entry.episode.id
        val loadedOffline = controller.currentMediaItem?.mediaMetadata?.extras?.getBoolean("offline") == true
        val sourceChanged = loadedOffline != (entry.local != null)
        fun startPlayback() {
            if (fromFeed) {
                queue.clear()
                expanded = true
            }
            controller.play()
        }
        if (same && playing && resumeAt == null) {
            controller.pause()
        } else if (same && controller.playerError == null && !sourceChanged &&
            controller.playbackState != Player.STATE_IDLE) {
            if (resumeAt != null) controller.seekTo(resumeAt)
            startPlayback()
        } else pendingPlay = scope.launch {
            try {
                // Resolve the latest enclosure or download after an idle restore.
                val point = if (same) controller.currentMediaItem?.resumePoint(entry) ?: 0L else entry.position
                val item = withContext(Dispatchers.IO) { entry.mediaItem(point) }
                val start = resumeAt ?: if (same) controller.currentPosition.coerceAtLeast(0) else 0L
                controller.setMediaItem(item, start)
                controller.prepare()
                startPlayback()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                model.error.value = R.string.play_error
            }
        }
    }
    val subscribed = remember(feeds) { feeds.mapTo(mutableSetOf()) { it.id } }
    fun openFeed(source: String) {
        expanded = false
        history = false
        tab = 0
        author = source
        unplayed = false
        libraryQuery = ""
        libraryFilter = TagFilter()
    }
    fun refresh() = model.sync(feeds.filter { author == null || it.id == author })
    val folderFilter = remember(folders, folderId) { FolderFilter(folders, folderId) }
    val foldersReady = folderRows != null && tagRows != null
    val section = remember(entries, subscribed, tab, author, scheduled, history, unplayed, offline, order,
        folderFilter, byEpisode, foldersReady) {
        entries.filter {
            val ep = it.episode
            when {
                history -> !it.unplayed
                tab == 0 -> ep.source in subscribed && (!unplayed || it.unplayed) &&
                    if (author != null) ep.source == author
                    else foldersReady && folderFilter.matches(byEpisode[ep.id].orEmpty())
                tab == 1 -> it.favorite && (!offline || it.local != null)
                tab == 3 -> it.local != null || ep.id in scheduled
                else -> false
            }
        }.let { rows ->
            when {
                history -> rows.sortedByDescending { it.lastPlayed }
                tab == 1 -> order.sorted(rows)
                tab == 3 -> rows.sortedBy { it.local != null }
                else -> rows
            }
        }
    }
    val visible = remember(section, found, filter, byEpisode, query) {
        val literal = if (found == null) searchKey(query) else ""
        section.filter { entry ->
            val ep = entry.episode
            (found == null || ep.id in found) &&
                (literal.isEmpty() || searchKey("${ep.title} ${ep.author} ${ep.body}").contains(literal)) &&
                (!filter.favorites || entry.favorite) && (!filter.downloaded || entry.local != null) &&
                filter.matches(byEpisode[ep.id].orEmpty())
        }
    }
    val active = entries.find { it.episode.id == current }
    LaunchedEffect(showPlayer, player, active?.episode?.id, current) {
        if (!showPlayer || player == null) return@LaunchedEffect
        if (active != null) {
            settings = false
            diagnostics = false
            choosingTags = false
            folderAction = null
            expanded = true
            consumePlayerRequest()
        }
    }
    val header = remember(tab, history, author, folderId, filter, query, visible.isEmpty()) {
        TopAppBarState(0f, 0f, 0f)
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Column {
                if (active != null && player != null) {
                    PlayerBar(active, playing, { play(active) }, { expanded = true })
                }
                NavigationBar {
                    tabs.forEachIndexed { index, (label, icon) ->
                        NavigationBarItem(!history && tab == index, {
                            history = false
                            tab = index
                            author = null
                            libraryQuery = ""
                            libraryFilter = TagFilter()
                        }, { Icon(icon, null) }, label = { Text(stringResource(label)) })
                    }
                }
            }
        },
        floatingActionButton = {
            if (!history && tab == 2 && feeds.isNotEmpty()) FloatingActionButton({ model.feedDraft.value = "" }) {
                Icon(Icons.Rounded.Add, stringResource(R.string.add))
            }
        }
    ) { padding ->
        Column(Modifier.padding(padding)) {
            LibraryHeader(header) {
                TopAppBar(windowInsets = WindowInsets(0), navigationIcon = {
                    if (history) IconButton({ history = false }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back))
                    }
                }, title = {
                    Text(if (history) stringResource(R.string.history)
                        else feeds.find { it.id == author }?.title ?: stringResource(tabs[tab].first),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }, actions = {
                    QueueButton(queued.size) { queueOpen = true }
                    if (!history && author != null) IconButton({ author = null }) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.close))
                    }
                    if (!history) IconButton({ historyQuery = ""; historyFilter = TagFilter(); history = true }) {
                        Icon(Icons.Rounded.History, stringResource(R.string.history))
                    }
                    if (!history && feeds.isNotEmpty()) IconButton(::refresh, enabled = !busy) {
                        Icon(Icons.Rounded.Refresh, stringResource(R.string.refresh))
                    }
                    IconButton({ settings = true }) {
                        Icon(Icons.Rounded.Settings, stringResource(R.string.settings))
                    }
                })
                if ((history || tab != 2) && entries.isNotEmpty()) {
                    OutlinedTextField(query, ::changeQuery, singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = MaterialTheme.shapes.extraLarge,
                        placeholder = { Text(stringResource(R.string.search), maxLines = 1) },
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = {
                            Row {
                                if (query.isNotEmpty()) IconButton({ changeQuery("") }) {
                                    Icon(Icons.Rounded.Close, stringResource(R.string.close))
                                }
                                IconButton({ choosingTags = true }) {
                                    Icon(Icons.Rounded.Tune, stringResource(R.string.filters),
                                        tint = if (filter.count > 0) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        })
                    if (filter.count > 0) ActiveTags(filter, names, ::changeFilter)
                    if (!history && tab == 0) {
                        if (author == null) FolderBar(folders, folderId, { folderId = it }, { folderAction = it })
                        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!unplayed, { unplayed = false }, { Text(stringResource(R.string.all_episodes)) })
                            FilterChip(unplayed, { unplayed = true }, { Text(stringResource(R.string.unplayed)) })
                        }
                    }
                    if (!history && tab == 1) FavoriteControls(order, offline, {
                        order = it
                        prefs.edit { putString("order", it.name) }
                    }, { offline = it })
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val canPull = !history && (tab == 0 || tab == 2) && feeds.isNotEmpty()
            RefreshArea(canPull, busy, ::refresh, Modifier.weight(1f).fillMaxWidth()) {
            if (!history && tab == 2 && feeds.isNotEmpty()) {
                val listState = rememberLazyListState()
                LazyColumn(Modifier.libraryScroll(header, listState), state = listState,
                    contentPadding = PaddingValues(bottom = 96.dp)) {
                    items(feeds, key = { it.id }) { feed ->
                        SubscriptionRow(feed, busy, open = { openFeed(feed.id) },
                            refresh = { model.sync(listOf(feed)) }, unsubscribe = { model.unsubscribe(feed.id) })
                    }
                }
            } else if (visible.isEmpty()) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(32.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(if (history) Icons.Rounded.History else tabs[tab].second, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(16.dp))
                    if (!history && feeds.isEmpty() && (tab == 0 || tab == 2)) {
                        Text(stringResource(R.string.welcome), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.start), Modifier.padding(vertical = 12.dp), textAlign = TextAlign.Center)
                        FilledTonalButton({ model.feedDraft.value = "" }, enabled = !busy) {
                            Icon(Icons.Rounded.Add, null)
                            Text(stringResource(R.string.add))
                        }
                    } else Text(stringResource(when {
                        query.isNotBlank() || filter.count > 0 -> R.string.none
                        history -> R.string.empty_history
                        tab == 1 && offline -> R.string.none
                        tab == 1 -> R.string.empty_favorites
                        tab == 3 -> R.string.empty_downloads
                        else -> R.string.none
                    }), textAlign = TextAlign.Center)
                }
            } else lists.SaveableStateProvider(if (history) "history" else
                "$tab:${author ?: if (tab == 0) folderId else null}:$unplayed:$offline:${order.name}") {
                val listState = rememberLazyListState()
                LazyColumn(Modifier.fillMaxSize().libraryScroll(header, listState), state = listState,
                    contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    itemsIndexed(visible, key = { _, entry -> entry.episode.id }) { index, entry ->
                        EpisodeCard(entry, current == entry.episode.id && playing, player != null,
                            transfers[entry.episode.id], { play(entry, fromFeed = !history && tab == 0) },
                            { model.toggle(entry.episode.id) },
                            { requestDownload(entry.episode) }, { changeFilter(filter.include(searchKey(it))) }, history = history,
                            addToFolder = { folderAction = FolderAction.AddTag(searchKey(it)) },
                            cancel = { model.downloads.enqueue(entry.episode.id, cancel = true) },
                            retry = { model.downloads.enqueue(entry.episode.id) },
                            remove = { remove = entry },
                            queued = entry.episode.id in queued,
                            toggleQueue = {
                                val id = entry.episode.id
                                when {
                                    id in queued -> queue.remove(id)
                                    id == current -> queueOpen = true
                                    else -> queue.add(id)
                                }
                            },
                            current = current == entry.episode.id,
                            onCollapse = {
                                // Anchor the card in the same layout pass that removes the long text.
                                val layout = listState.layoutInfo
                                val card = layout.visibleItemsInfo.firstOrNull { it.key == entry.episode.id }
                                if (card != null && card.offset < layout.viewportStartOffset) {
                                    listState.requestScrollToItem(index)
                                }
                            })
                    }
                }
            }
            }
        }
    }
    if (foldersReady) folderAction?.let { action ->
        val subscribedTags = remember(entries, subscribed, byEpisode) {
            entries.filter { it.episode.source in subscribed }.map { byEpisode[it.episode.id].orEmpty() }
        }
        FolderDialog(model, action, folders, names, subscribedTags) { folderAction = it }
    }
    if (choosingTags) {
        val counts = remember(section, byEpisode) {
            section.flatMap { byEpisode[it.episode.id].orEmpty() }.groupingBy { it }.eachCount()
        }
        TagPicker(filter, names, counts, showFavorites = history || tab != 1,
            showDownloads = history || tab != 1, close = { choosingTags = false }, apply = {
                changeFilter(it)
                choosingTags = false
            })
    }
    if (expanded && active != null) player?.let {
        PlayerSheet(it, active, playing, { play(active) }, { expanded = false },
            favorite = { model.toggle(active.episode.id) },
            download = { if (active.local != null) remove = active else requestDownload(active.episode) },
            transfer = transfers[active.episode.id],
            cancel = { model.downloads.enqueue(active.episode.id, cancel = true) },
            retry = { model.downloads.enqueue(active.episode.id) },
            queueSize = queued.size, openQueue = { queueOpen = true },
            openAuthor = if (active.episode.source in subscribed) ({ openFeed(active.episode.source) }) else null,
            resume = { position -> play(active, resumeAt = position) })
    }
    if (queueOpen) QueueSheet(queue, entries, player != null, current, playing, {
        queueOpen = false
        queue.selectFromQueue(it.episode.id)
        play(it)
    }, clear = {
        pendingPlay?.cancel()
        queue.clearAll()
        player?.apply {
            pause()
            stop()
            clearMediaItems()
        }
        expanded = false
    }) { queueOpen = false }
    if (diagnostics) DiagnosticsDialog { diagnostics = false }
    if (settings) ModalBottomSheet(onDismissRequest = { settings = false },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(stringResource(R.string.settings), Modifier.padding(20.dp), style = MaterialTheme.typography.headlineSmall)
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(R.string.light, R.string.dark, R.string.system).forEachIndexed { index, label ->
                FilterChip(theme == index, { changeTheme(index) }, { Text(stringResource(label)) })
            }
        }
        val hours by model.backgroundHours.collectAsStateWithLifecycle()
        SyncIntervalSetting(hours, model::setSyncHours)
        ListItem(headlineContent = { Text(stringResource(R.string.diagnostics)) },
            modifier = Modifier.clickable { diagnostics = true })
        ListItem(headlineContent = { Text(stringResource(R.string.language)) },
            modifier = Modifier.clickable {
                context.startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, "package:${context.packageName}".toUri()))
            })
        StorageSettings(entries)
        PatreonSessionSetting()
        }
    }
    if (confirmPatreon) AlertDialog(
        onDismissRequest = { confirmPatreon = false },
        title = { Text(stringResource(R.string.patreon_login)) },
        text = { Text(stringResource(R.string.patreon_warning)) },
        confirmButton = {
            TextButton({
                confirmPatreon = false
                model.feedDraft.value = null
                patreon = true
            }) { Text(stringResource(R.string.patreon_login)) }
        },
        dismissButton = {
            TextButton({ confirmPatreon = false }) { Text(stringResource(R.string.cancel)) }
        })
    if (patreon) PatreonLogin(busy, { patreon = false }) {
        model.sync(emptyList(), it)
        patreon = false
    }
    if (!confirmPatreon) feedDraft?.let { url ->
        val address = remember(url) { feedAddress(url) }
        AlertDialog(onDismissRequest = { model.feedDraft.value = null }, title = { Text(stringResource(R.string.add)) },
            text = {
                Column {
                    OutlinedTextField(url, { model.feedDraft.value = it }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        label = { Text(stringResource(R.string.address)) })
                    TextButton({ confirmPatreon = true }, enabled = !busy) {
                        Text(stringResource(R.string.patreon_login))
                    }
                }
            }, confirmButton = {
                TextButton({
                    if (address != null) {
                        model.sync(emptyList(), address)
                        model.feedDraft.value = null
                    }
                }, enabled = !busy && address != null) {
                    Text(stringResource(R.string.add))
                }
            }, dismissButton = { TextButton({ model.feedDraft.value = null }) { Text(stringResource(R.string.cancel)) } })
    }
    download?.let { item ->
        AlertDialog(onDismissRequest = { download = null }, text = { Text(stringResource(R.string.shared)) },
            confirmButton = {
                TextButton({
                    prefs.edit { putBoolean("sharedDownloadsConfirmed", true) }
                    model.downloads.enqueue(item.id)
                    download = null
                }) { Text(stringResource(R.string.download)) }
            },
            dismissButton = { TextButton({ download = null }) { Text(stringResource(R.string.cancel)) } })
    }
    remove?.let { entry ->
        AlertDialog(onDismissRequest = { remove = null },
            title = { Text(stringResource(R.string.remove_download)) },
            text = { Text(stringResource(R.string.remove_details, labels(entry.episode.title, "").title)) },
            confirmButton = {
                TextButton({
                    if (current == entry.episode.id) {
                        player?.pause()
                        player?.clearMediaItems()
                    }
                    model.removeDownload(entry)
                    remove = null
                }) { Text(stringResource(R.string.remove)) }
            },
            dismissButton = { TextButton({ remove = null }) { Text(stringResource(R.string.cancel)) } })
    }
}
