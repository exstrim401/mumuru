package io.github.exstrim401.mumuru

import android.webkit.CookieManager
import android.webkit.WebStorage
import androidx.compose.foundation.clickable
import androidx.compose.runtime.saveable.rememberSaveable
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

internal class PatreonLoginClient(private val scope: CoroutineScope, private val select: (String?) -> Unit) :
    WebViewClient() {
    private var path: String? = null

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        val next = httpsUrl(url)?.encodedPath
        if (path != next) select(null)
        path = next
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = httpsUrl(request.url.toString()) ?: return true
        return url.port != 443 || (url.host != "patreon.com" && !url.host.endsWith(".patreon.com"))
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET" || request.url.path !in listOf("/api/posts", CREATOR_FEED)) return null
        val api = httpsUrl(request.url.toString()) ?: return null
        val referer = request.requestHeaders.entries.find { it.key.equals("Referer", true) }?.value
        scope.launch {
            val page = httpsUrl(referer ?: view.url.orEmpty()) ?: return@launch
            if (api.host != "www.patreon.com" || patreonCookies(api) == null) return@launch
            val address = withContext(Dispatchers.IO) {
                patreonAddress(api, page) {
                    // The landing page feed only supplies the campaign ID.
                    runCatching { Patreon(feedClient).currentUser(page.encodedPath) }.getOrNull()
                }
            } ?: return@launch
            val current = httpsUrl(view.url.orEmpty()) ?: return@launch
            if (current.host == page.host && current.encodedPath == page.encodedPath) select(address)
        }
        return null
    }
}

@Composable
internal fun PatreonSessionSetting() {
    var confirm by rememberSaveable { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var cleared by remember { mutableStateOf(false) }
    ListItem(headlineContent = { Text(stringResource(R.string.patreon_clear)) },
        supportingContent = { if (cleared) Text(stringResource(R.string.patreon_cleared)) },
        modifier = Modifier.clickable(enabled = !clearing) { confirm = true })
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.patreon_clear)) },
        text = { Text(stringResource(R.string.patreon_clear_details)) },
        confirmButton = {
            TextButton({
                confirm = false
                clearing = true
                // Patreon is the only WebView in this app. This does not affect external browsers.
                WebStorage.getInstance().deleteAllData()
                val cookies = CookieManager.getInstance()
                cookies.removeAllCookies {
                    cookies.flush()
                    clearing = false
                    cleared = true
                }
            }) { Text(stringResource(R.string.patreon_clear)) }
        },
        dismissButton = { TextButton({ confirm = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun PatreonLogin(busy: Boolean, close: () -> Unit, add: (String) -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var browser by remember { mutableStateOf<WebView?>(null) }
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Text(stringResource(R.string.patreon_help), Modifier.padding(12.dp))
                AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { context ->
                    WebView(context).apply {
                        browser = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        webViewClient = PatreonLoginClient(scope) { selected = it }
                        loadUrl("$PATREON_HOME/login")
                    }
                }, onRelease = { it.destroy() }, update = {})
                selected?.let { Text(it.split(':', limit = 4).last(), Modifier.padding(horizontal = 12.dp)) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(close) { Text(stringResource(R.string.cancel)) }
                    TextButton({ browser?.goBack() }) { Text(stringResource(R.string.back)) }
                    TextButton({
                        CookieManager.getInstance().flush()
                        selected?.let(add)
                    }, enabled = selected != null && !busy) { Text(stringResource(R.string.add)) }
                }
            }
        }
    }
}
