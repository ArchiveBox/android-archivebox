package io.archivebox.app.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.SoftwareKeyboardControllerCompat
import io.archivebox.app.data.*
import io.archivebox.app.BuildConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import java.net.URI
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun allowedArchiveOrigin(url: String, server: String, adminUrl: String): Boolean {
    val target = url.toHttpUrlOrNull() ?: return false
    if (target.username.isNotEmpty() || target.password.isNotEmpty()) return false
    if (sameOrigin(url, server) || sameOrigin(url, adminUrl)) return true
    val source = server.toHttpUrlOrNull() ?: return false
    val base = source.host.replace(Regex("^(admin|web|api)\\."), "")
    return target.scheme == source.scheme && target.port == source.port &&
        (target.host == "web.$base" ||
            Regex("snap-[0-9a-f]{12}\\.${Regex.escape(base)}").matches(target.host))
}

internal const val SNAPSHOT_GRID_PATH = "admin/core/snapshot/grid/"

// OkHttp and Android expose encoded paths; compare the reverse proxy's prefix
// in the same representation so spaces and reserved delimiters survive rotation.
internal fun searchRoute(base: URI, encodedPath: String?): String? = when (encodedPath) {
    base.resolve("core/snapshot/").rawPath -> "admin/core/snapshot/"
    base.resolve("core/snapshot/grid/").rawPath -> SNAPSHOT_GRID_PATH
    base.resolve("../$SEARCH_EDITOR_PATH").rawPath -> SEARCH_EDITOR_PATH
    else -> null
}

internal enum class SnapshotTransferMenu(val menuID: String) {
    Import("library-import-menu"),
    Export("snapshot-export-menu");

    // Use the existing server control. No href, status, data attribute, or key
    // is returned to native code, and opening this menu itself submits no job.
    fun openScript(destination: String): String = """
        (() => {
            if (location.href !== ${JSONObject.quote(destination)}) return false;
            for (const id of ['$menuID-sidebar', '$menuID-list']) {
                const menu = document.getElementById(id);
                const button = document.querySelector('button[type="button"][popovertarget="' + id + '"]');
                if (!menu || !menu.hasAttribute('popover') || menu.getAttribute('role') !== 'menu' ||
                    typeof menu.showPopover !== 'function' || !button ||
                    button.disabled || !button.getClientRects().length) continue;
                if (!menu.matches(':popover-open')) button.click();
                return menu.matches(':popover-open');
            }
            // In narrow tablet windows both transfer triggers can be hidden
            // inside the collapsed folder pane. Reveal it using the Library's
            // own control before looking for the visible menu button again.
            const pane = document.querySelector('.snapshot-library:not(.sidebar-hidden) #folder-sidebar.is-collapsed');
            if (pane?.querySelector('#$menuID-sidebar')) {
                pane.querySelector('button.folder-mobile-toggle[aria-expanded="false"]')?.click();
            }
            return false;
        })();
    """.trimIndent()
}

// Keep one renderer across native tabs, scoped to the active connection and
// Activity. Recreating it on every visit repeats Chromium startup and discards
// unfinished search input even when all of the page's assets are HTTP-cached.
internal class ServerBrowserState(val session: MutableState<BrowserSession?> = mutableStateOf(null)) {
    val browser = mutableStateOf<WebView?>(null)
    val error = mutableStateOf<String?>(null)
    val ready = mutableStateOf(false)
    val progress = mutableIntStateOf(0)
    val canBack = mutableStateOf(false)
    var path by mutableStateOf<String?>(null)
    var activity = false
    var transferMenu: SnapshotTransferMenu? = null
    var resetHistory = false

    fun reload() {
        // Only an explicit refresh should bypass the server's HTTP cache.
        browser.value?.apply { clearCache(true); reload() }
    }

    fun openInBrowser() {
        val view = browser.value ?: return
        val url = view.url?.takeUnless { it == "about:blank" } ?: view.tag as? String ?: return
        view.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    fun releaseView() {
        browser.value?.apply { stopLoading(); destroy() }
        browser.value = null
        ready.value = false
        canBack.value = false
    }

    fun close() {
        // Do not initialize the WebView provider just to dispose an unused state.
        if (browser.value == null && session.value == null) return
        releaseView()
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ServerBrowser(
    repository: ArchiveRepository,
    connection: ServerConfiguration,
    path: String,
    state: ServerBrowserState,
    visible: Boolean = true,
    showActions: Boolean = true,
    prepare: Boolean = false,
    activity: Boolean = false,
    transferMenu: SnapshotTransferMenu? = null,
    onSearchPage: ((String, String?) -> Unit)? = null,
    focusSearch: ((Boolean) -> Unit)? = null,
) {
    val context = LocalContext.current
    val searchPageCallback by rememberUpdatedState(onSearchPage)
    val currentPath by rememberUpdatedState(path)
    val currentActivity by rememberUpdatedState(activity)
    val currentVisible by rememberUpdatedState(visible)
    var browser by state.browser
    var session by state.session
    var error by state.error
    var ready by state.ready
    var progress by state.progress
    var canBack by state.canBack
    var reload by remember { mutableIntStateOf(0) }
    var rerouting by remember(connection.id) { mutableStateOf(false) }
    // Opening Search while Home is preparing it must keep the same request;
    // cancelling and restarting authentication makes an early tap slower.
    val active = visible || prepare
    LaunchedEffect(connection, reload, active) {
        if (!active) return@LaunchedEffect
        // A native tab switch is not a new login. Renew only when the cookie
        // expires or the user explicitly retries a failed browser session.
        if (reload == 0 && session?.cookie?.expires?.let { it > System.currentTimeMillis() / 1000 + 60 } == true) return@LaunchedEffect
        session = null; ready = false; error = null
        try {
            val value = repository.api.browserSession(connection)
            withContext(Dispatchers.Main.immediate) {
                val cookies = CookieManager.getInstance()
                // No bearer token is ever exposed to HTML, JavaScript, browser storage, or a URL.
                suspendCancellableCoroutine<Unit> { continuation -> cookies.removeAllCookies { if (continuation.isActive) continuation.resume(Unit) } }
                cookies.setAcceptCookie(true)
                val cookie = "${value.cookie.name}=${value.cookie.value}; Path=/; HttpOnly; SameSite=Lax" + if (value.cookie.secure) "; Secure" else ""
                suspendCancellableCoroutine<Unit> { continuation -> cookies.setCookie(value.admin_url, cookie) { if (continuation.isActive) continuation.resume(Unit) } }
            }
            session = value
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "Couldn't open your server's browser session." }
    }
    LaunchedEffect(focusSearch, ready, error, session, browser) {
        val complete = focusSearch ?: return@LaunchedEffect
        if (!ready && error == null) return@LaunchedEffect
        val view = browser
        val admin = session?.admin_url
        if (error != null || view == null || admin == null || !sameOrigin(view.url.orEmpty(), admin)) {
            complete(false)
            return@LaunchedEffect
        }
        // Keep the server's form in place: it owns the active folder, tags, domain,
        // filters and sort. The client never has to reconstruct a search scope.
        val focusEditor = """
            (() => {
                if (location.origin !== new URL(${JSONObject.quote(admin)}).origin) return false;
                if (typeof window.archiveBoxFocusSearch === 'function') {
                    const focused = window.archiveBoxFocusSearch();
                    return focused === false && document.querySelector('[aria-busy="true"]') ? null : focused;
                }
                // Older ArchiveBox servers do not expose the search focus hook.
                const selectors = [
                    '[role="search"] [role="combobox"][contenteditable="true"]',
                    '[role="search"] input[name="q"]',
                    '#content-main input[type="search"]'
                ];
                for (const selector of selectors) {
                    const field = [...document.querySelectorAll(selector)].find(el =>
                        !el.disabled && el.getClientRects().length && getComputedStyle(el).visibility === 'visible');
                    if (field) {
                        field.focus();
                        field.scrollIntoView({block:'nearest'});
                        return document.activeElement === field;
                    }
                }
                // Some library pages (such as Domains) load their table and its
                // search form together after the top-level document finishes.
                return document.readyState !== 'complete' || document.querySelector('[aria-busy="true"]') ? null : false;
            })();
        """.trimIndent()
        view.requestFocus()
        val deadline = SystemClock.uptimeMillis() + 4_000
        var result: String
        do {
            result = suspendCancellableCoroutine { continuation ->
                view.evaluateJavascript(focusEditor) { value ->
                    if (continuation.isActive) continuation.resume(value)
                }
            }
            if (result != "null" || SystemClock.uptimeMillis() >= deadline) break
            delay(120)
        } while (true)
        if (result == "true") SoftwareKeyboardControllerCompat(view).show()
        // A stalled library table still owns its search. Only a confirmed
        // absence may move the user to the whole-archive editor.
        complete(result != "false")
    }
    DisposableEffect(browser, visible) {
        if (visible) browser?.onResume() else browser?.onPause()
        onDispose { }
    }
    BackHandler(visible && canBack) { browser?.goBack() }
    Column(Modifier.fillMaxSize().alpha(if (visible) 1f else 0f)
        .then(if (visible) Modifier else Modifier.clearAndSetSemantics { })) {
        error?.let { message -> Column(Modifier.padding(20.dp)) { ErrorCard(message); TextButton(enabled = visible, onClick = { reload++ }) { Text("Try again") } } }
        run {
            // Resolve paths structurally: an admin.* hostname must never be mistaken for /admin/.
            // Keep authenticated pages on the validated cookie host, including split-host deployments.
            val base = session?.let { URI(it.admin_url.trimEnd('/') + "/") }
            val destination = base?.resolve(if (path.startsWith("admin/")) path.removePrefix("admin/") else "../$path")?.toString() ?: "about:blank"
            val currentSession by rememberUpdatedState(session)
            val currentBase by rememberUpdatedState(base)
            val currentDestination by rememberUpdatedState(destination)
            Box(Modifier.weight(1f).fillMaxWidth()) { key(connection.id, connection.server, connection.token) { AndroidView(
                modifier = Modifier.fillMaxSize().then(if (visible) Modifier.testTag(if (ready && error == null && browser?.tag == destination) "browser.ready" else "browser.loading") else Modifier),
                factory = { ctx ->
                    WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                    (browser ?: WebView(ctx)).apply {
                        onResume()
                        browser = this
                        // A wrap-content WebView reports a zero CSS percentage-height viewport.
                        // Server replay frames and dialogs need the actual bounded Compose viewport.
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        if (!settings.userAgentString.endsWith(" ArchiveBoxNative/Android")) settings.userAgentString += " ArchiveBoxNative/Android"
                        settings.javaScriptEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.domStorageEnabled = true
                        // Honor the server's Cache-Control headers so navigation can reuse
                        // static assets across native tabs as well as web navigations.
                        // Authenticated responses still obey no-store; cookies and DOM
                        // storage are cleared separately when the active connection changes.
                        settings.cacheMode = WebSettings.LOAD_DEFAULT
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setSupportMultipleWindows(false)
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.safeBrowsingEnabled = true
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView, newProgress: Int) {
                                if (view.url != "about:blank") progress = newProgress
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            private var fallbackPage: String? = null
                            private var missingPage: String? = null
                            private var transferOpened = false
                            private var pageGeneration = 0
                            private var transferStartedOn = -1
                            private fun openTransferMenu(view: WebView, url: String) {
                                val authenticated = currentSession ?: return
                                val menu = state.transferMenu ?: return
                                if (!ready || transferOpened || transferStartedOn == pageGeneration || currentPath != SNAPSHOT_GRID_PATH ||
                                    url != currentDestination || url != view.url || !sameOrigin(url, authenticated.admin_url)) return
                                val generation = pageGeneration
                                transferStartedOn = generation
                                val deadline = SystemClock.uptimeMillis() + 4_000
                                val script = menu.openScript(currentDestination)
                                fun currentPage() = browser === view && currentVisible && view.isAttachedToWindow && pageGeneration == generation && state.transferMenu == menu
                                fun attempt() {
                                    if (!currentPage() || !ready || view.url != url || SystemClock.uptimeMillis() >= deadline) return
                                    view.evaluateJavascript(script) { result ->
                                        if (!currentPage()) return@evaluateJavascript
                                        if (result == "true") {
                                            transferOpened = true
                                        } else {
                                            view.postDelayed({ attempt() }, 150)
                                        }
                                    }
                                }
                                // onPageFinished can precede progressive DOM initialization.
                                // Stop on navigation, release, successful opening, or deadline.
                                attempt()
                            }
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val url = request.url.toString()
                                val authenticated = currentSession ?: return true
                                if (allowedArchiveOrigin(url, connection.server, authenticated.admin_url)) return false
                                // Replay may embed external HTTP(S) content. Let the browser enforce its
                                // same-origin policy; the administrator cookie remains host-only.
                                if (!request.isForMainFrame && request.url.scheme in listOf("https", "http")) return false
                                if (request.isForMainFrame && request.url.scheme in listOf("https", "http")) {
                                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                                }
                                return true
                            }
                            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                pageGeneration++
                                if (state.resetHistory) transferOpened = false
                                ready = false; error = null; canBack = !state.resetHistory && view.canGoBack()
                            }
                            override fun onPageFinished(view: WebView, url: String) {
                                // The hidden Search warmup can finish after a native tab has
                                // called loadUrl. Only the requested document (including its
                                // redirects) may consume that tab's history reset.
                                if (url != view.url) return
                                if (state.resetHistory && url != currentDestination &&
                                    view.originalUrl != currentDestination && url != fallbackPage) return
                                if (fallbackPage != null && url == missingPage) return
                                if (url == fallbackPage) {
                                    state.resetHistory = true
                                    fallbackPage = null
                                    missingPage = null
                                }
                                // Native navigation starts a new browser history.
                                // Back must not reopen the warmup page or a different
                                // native tab under the current screen's title.
                                if (url != "about:blank" && state.resetHistory) {
                                    view.clearHistory()
                                    state.resetHistory = false
                                    canBack = false
                                } else {
                                    canBack = view.canGoBack()
                                }
                                ready = currentSession != null && url != "about:blank" && error == null
                                openTransferMenu(view, url)
                                if (ready) {
                                    rerouting = false
                                    rememberSearchPage(view, url)
                                }
                            }
                            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                                // The results stream can replace its query URL without loading another document.
                                if (ready) rememberSearchPage(view, url)
                            }
                            private fun rememberSearchPage(view: WebView, url: String) {
                                val record = searchPageCallback ?: return
                                val authenticated = currentSession ?: return
                                val base = currentBase ?: return
                                if (view !== browser || url != view.url || !sameOrigin(url, authenticated.admin_url)) return
                                val page = url.toHttpUrlOrNull() ?: return
                                val route = searchRoute(base, page.encodedPath) ?: return
                                // Remember the URL for rotation. Mark this navigation as already loaded
                                // so Compose's update block does not restart an active result stream.
                                view.tag = url
                                record(route + (page.encodedQuery?.let { "?$it" } ?: ""), if (route == SEARCH_EDITOR_PATH) null else page.queryParameter("q").orEmpty())
                            }
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                                if (!request.isForMainFrame) return
                                ready = false
                                // Only a read can be reopened safely after losing the network.
                                // Reauthenticate on the new origin rather than moving its cookie.
                                if (!rerouting && connection.endpoints.size > 1 && request.method == "GET" &&
                                    failure.errorCode in listOf(ERROR_CONNECT, ERROR_TIMEOUT, ERROR_HOST_LOOKUP, ERROR_IO)) {
                                    rerouting = true
                                    reload++
                                } else error = "Couldn't load this page. ${failure.description}"
                            }
                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                if (!request.isForMainFrame) return
                                val authenticated = currentSession ?: return
                                val base = currentBase ?: return
                                val failedUrl = request.url.toString()
                                if (response.statusCode == 404 && sameOrigin(failedUrl, authenticated.admin_url)) {
                                    val fallback = when {
                                        // Older servers only offer the inline monitor on the admin page.
                                        currentActivity && failedUrl == currentDestination -> base.toString()
                                        searchRoute(base, request.url.encodedPath) == SEARCH_EDITOR_PATH ->
                                            base.resolve(archiveSearchPath(request.url.getQueryParameter("q").orEmpty()).removePrefix("admin/")).toString()
                                        else -> null
                                    }
                                    if (fallback != null) {
                                        ready = false
                                        fallbackPage = fallback
                                        missingPage = failedUrl
                                        view.post { view.loadUrl(fallback) }
                                        return
                                    }
                                }
                                ready = false; error = "Server returned HTTP ${response.statusCode}."
                            }
                            // The default SSL handler cancels certificate errors; never bypass certificate validation.
                        }
                    }
                },
                onReset = null,
                onRelease = { view ->
                    // Ordinary native tab switches keep this AndroidView attached.
                    view.stopLoading()
                    view.webViewClient = WebViewClient()
                    view.webChromeClient = null
                    view.onPause()
                },
                update = { view ->
                    // Invisible keeps the surface attached while preventing hidden
                    // browser content from receiving touches or accessibility focus.
                    view.visibility = if (visible) View.VISIBLE else View.INVISIBLE
                    // Both menus use the Library URL. Changing the AndroidView
                    // key would try to attach its retained WebView to a second
                    // parent. Invalidate the loaded URL even when leaving a
                    // menu for Home, so Library won't inherit its open popover.
                    if (state.transferMenu != transferMenu) {
                        state.transferMenu = transferMenu
                        view.tag = null
                    }
                    if (active && view.tag != destination) {
                        ready = false; canBack = false; state.resetHistory = true
                        progress = 0
                        view.tag = destination
                        view.loadUrl(destination)
                    }
                },
            )
            }
                // Loading must not continuously animate over Chromium's first draw,
                // or resize its viewport when the indicator disappears. Both force
                // extra rendering while the page is already doing its heaviest work.
                if (visible && !ready && error == null) LinearProgressIndicator(
                    progress = { progress / 100f }, modifier = Modifier.fillMaxWidth(),
                )
            }
            // Give the editor the keyboard's remaining viewport. These actions
            // return when the IME closes, without replacing or reloading WebView.
            if (showActions && !activity && session != null && !WindowInsets.isImeVisible) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(enabled = visible, onClick = state::reload) { Icon(Icons.Outlined.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Reload") }
                TextButton(enabled = visible, onClick = state::openInBrowser) { Icon(Icons.Outlined.OpenInNew, null); Spacer(Modifier.width(6.dp)); Text("Open in browser") }
            }
        }
    }
}
