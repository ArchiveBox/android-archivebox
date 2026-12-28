package io.archivebox.app.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import io.archivebox.app.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import io.archivebox.app.data.*
import kotlinx.coroutines.launch

internal data class ServerRoute(val name: String, val path: String, val icon: ImageVector = Icons.Outlined.Folder)
private val agentRoute = ServerRoute("AI Agent", "admin/agent/", Icons.Outlined.AutoAwesome)
private val libraryRoute = ServerRoute("Library", SNAPSHOT_GRID_PATH, Icons.Outlined.LibraryBooks)
// Keep the same Collection order on phones and tablets as on iOS and macOS.
internal val collectionRoutes = listOf(
    libraryRoute,
    ServerRoute("Importers", "admin/importers/", Icons.Outlined.MoveToInbox),
    ServerRoute("Domains", "admin/domains/", Icons.Outlined.Public),
    ServerRoute("Personas", "admin/personas/persona/", Icons.Outlined.AccountCircle),
    ServerRoute("Scheduled Crawls", "admin/crawls/crawlschedule/", Icons.Outlined.CalendarMonth),
    ServerRoute("Crawl Jobs", "admin/crawls/crawl/", Icons.Outlined.AccountTree),
    ServerRoute("Tags", "admin/core/tag/", Icons.Outlined.Sell),
)
private val adminRoute = ServerRoute("Admin", "admin/", Icons.Outlined.NorthEast)
internal val adminRoutes = listOf(
    ServerRoute("Users", "admin/auth/user/", Icons.Outlined.Group),
    ServerRoute("API Keys", "admin/api/apitoken/", Icons.Outlined.Key),
    ServerRoute("Rules Engine", "admin/rules/", Icons.Outlined.Webhook),
    ServerRoute("Processes", "admin/machine/process/", Icons.Outlined.Memory),
    ServerRoute("Machines", "admin/machine/machine/", Icons.Outlined.Computer),
    ServerRoute("Network Interfaces", "admin/machine/networkinterface/", Icons.Outlined.Lan),
    ServerRoute("Binaries", "admin/machine/binary/", Icons.Outlined.Terminal),
    ServerRoute("Plugins", "admin/environment/plugins/", Icons.Outlined.Extension),
    ServerRoute("Workers", "admin/environment/workers/", Icons.Outlined.Settings),
    ServerRoute("Archive Results", "admin/core/archiveresult/", Icons.Outlined.Description),
    ServerRoute("Logs", "admin/environment/logs/", Icons.Outlined.ReceiptLong),
)

private const val ACTIVITY_PATH = "admin/activity/"

internal class NavigationState : ViewModel() {
    val shareRequest = mutableStateOf<IncomingRequest?>(null)
    val connectionRequest = mutableStateOf<IncomingRequest?>(null)
    var userNavigationVersion = 0
        private set

    fun noteUserNavigation() { userNavigationVersion++ }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ArchiveBoxApp(repository: ArchiveRepository, incoming: IncomingRequest?, onConsumed: () -> Unit, onFinishShare: () -> Unit) {
    val registry by repository.registry.collectAsStateWithLifecycle()
    val connection = registry.active_server?.takeIf { it.token.isNotBlank() }
    val setupDismissed by repository.setupDismissed.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var screen by rememberSaveable { mutableStateOf("Archive") }
    var showGuide by rememberSaveable { mutableStateOf(false) }
    val local: LocalServer = viewModel()
    RequestSharingAccess(local)
    var localSetup by rememberSaveable { mutableStateOf(false) }
    var skipLocal by remember(connection?.id) { mutableStateOf(false) }
    val savedLocal = connection?.server == local.address && local.installed
    // Start the same loopback listener before the client or share sheet
    // attempts a saved connection. Never send its key to an unbound port.
    if (localSetup || (savedLocal && !local.running && !skipLocal)) {
        LaunchedEffect(localSetup, local.running, local.status, savedLocal) {
            if (savedLocal && local.running && local.status == null) {
                showGuide = false
                localSetup = false
                screen = "Archive"
            } else if (savedLocal && !localSetup && local.error == null) local.start(repository, "")
        }
        val needsPassword = !local.installed || registry.servers.none { it.server == local.address }
        LocalServerSetup(local, repository, needsPassword) {
            local.stop()
            localSetup = false
            skipLocal = true
            showGuide = true
        }
        return
    }
    var discoverOnOpen by rememberSaveable { mutableStateOf(false) }
    var browserPath by rememberSaveable { mutableStateOf<String?>(null) }
    var browserTitle by rememberSaveable { mutableStateOf("") }
    // A share can target another saved server. Open its page in the usual
    // browser without changing the server selected for the rest of the app.
    var browserServerId by rememberSaveable { mutableStateOf<String?>(null) }
    val browserConnection = if (browserPath == null || browserServerId == null) connection
        else registry.servers.firstOrNull { it.id == browserServerId && it.token.isNotBlank() }
    val browserState = remember(browserConnection?.id, browserConnection?.server, browserConnection?.token) { ServerBrowserState() }
    DisposableEffect(browserState) { onDispose { browserState.close() } }
    var transferMenu by rememberSaveable { mutableStateOf<SnapshotTransferMenu?>(null) }
    var focusViewSearch by remember(connection?.id) { mutableStateOf<((Boolean) -> Unit)?>(null) }
    var searchText by rememberSaveable(connection?.id) { mutableStateOf("") }
    var searchPath by rememberSaveable(connection?.id) { mutableStateOf(searchEditorPath("")) }
    var previousServerId by rememberSaveable { mutableStateOf(connection?.id) }
    var menuServerId by rememberSaveable { mutableStateOf(connection?.id) }
    LaunchedEffect(connection?.id) {
        if (previousServerId == connection?.id) return@LaunchedEffect
        previousServerId = connection?.id
        browserServerId = null
        browserPath = null
        transferMenu = null
    }
    val navigation: NavigationState = viewModel()
    var shareRequest by navigation.shareRequest
    var connectionRequest by navigation.connectionRequest
    var addPath by remember(connection?.id) { mutableStateOf("add/") }
    var routeError by remember { mutableStateOf<String?>(null) }
    var recovery by remember { mutableStateOf<ServerConfiguration?>(null) }
    var settingsDraftVersion by rememberSaveable { mutableIntStateOf(0) }
    val latestIncoming by rememberUpdatedState(incoming)
    fun noteUserNavigation() {
        focusViewSearch = null
        navigation.noteUserNavigation()
        recovery = null
    }
    fun navigateTo(destination: String, closeBrowser: Boolean = false) {
        noteUserNavigation()
        if (destination == "Search") searchPath = searchEditorPath(searchText)
        screen = destination
        if (closeBrowser) { browserPath = null; browserServerId = null; transferMenu = null }
    }
    // Keep the dialog's coroutine alive through the same connection's key
    // replacement, but never leave it attached to a different server.
    recovery?.takeIf { it.id == connection?.id && it.server == connection.server }?.let { saved ->
        RecoverySignIn(repository, saved, onDismiss = { recovery = null }, onRecovered = {
            if (recovery == saved) {
                // The fresh Settings draft reads the verified, durably saved key.
                settingsDraftVersion++
                recovery = null
            }
        })
    }
    LaunchedEffect(connection?.id, connection?.token) {
        val saved = connection ?: return@LaunchedEffect
        val launchNavigation = navigation.userNavigationVersion
        // Only offer automatic recovery while the original cold launch still
        // owns navigation. A restored Settings draft is already owned by the user.
        if (launchNavigation != 0 || screen != "Archive" || browserPath != null ||
            latestIncoming != null || saved.token.isBlank()) return@LaunchedEffect
        try {
            repository.verifySavedConnection(saved)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: io.archivebox.app.data.ApiKeyRejectedException) {
            if (navigation.userNavigationVersion != launchNavigation || latestIncoming != null ||
                repository.registry.value.active_server != saved) return@LaunchedEffect
            browserPath = null
            screen = "Settings"
            // Clear only the editable draft. Registry credentials remain intact
            // until Test & save verifies and durably commits a replacement.
            connectionRequest = IncomingRequest("connect", server = saved.server)
            recovery = saved
        } catch (_: Exception) {
            // Network, HTTP authorization, and malformed-response errors are
            // not proof that the saved key was revoked. Keep the normal UI.
        }
    }
    LaunchedEffect(incoming?.nonce) {
        incoming ?: return@LaunchedEffect
        noteUserNavigation()
        repository.dismissSetup()
        when (incoming.action) {
            "add" -> if (incoming.externalShare) {
                shareRequest = incoming
            } else {
                addPath = if (incoming.text.isBlank()) "add/" else "add/?url=" + Uri.encode(incoming.text)
                navigateTo("Add", closeBrowser = true)
            }
            "search" -> {
                browserServerId = null
                searchText = incoming.text
                searchPath = if (searchText.isBlank()) searchEditorPath("") else archiveSearchPath(searchText)
                browserPath = null
                screen = "Search"
            }
            "connect" -> { connectionRequest = incoming; screen = "Settings" }
            "snapshot" -> {
                browserServerId = null
                val c = connection
                if (c == null) { routeError = "Connect to your server before opening an archived page."; screen = "Settings" }
                else if (incoming.server != null && runCatching { normalizeServer(incoming.server) }.getOrNull() !in c.endpoints) {
                    routeError = "This page belongs to a different server. Connect to that server in Settings first."
                } else if (incoming.snapshot?.let(ArchiveApi::validId) == true) {
                    transferMenu = null
                    browserPath = "snapshot/${incoming.snapshot}/index.html"; browserTitle = "Archived page"
                } else routeError = "This archived-page link has no valid snapshot ID."
            }
        }
        onConsumed()
    }
    if ((!setupDismissed && connection == null && incoming == null && shareRequest == null && connectionRequest == null) || showGuide) {
        SetupGuide(onLocal = { localSetup = true }, onScan = {
            connectionRequest = it
            showGuide = false
            screen = "Settings"
        }, onConnect = { scope.launch { repository.dismissSetup(); showGuide = false; screen = "Settings" } }, onDiscover = {
            repository.dismissSetup(); showGuide = false; discoverOnOpen = true; screen = "Settings"
        }, onDismiss = {
            scope.launch { repository.dismissSetup(); showGuide = false }
        })
        return
    }
    val tabs = listOf("Archive" to Icons.Outlined.Inventory2, "Search" to Icons.Outlined.Search, "Add" to Icons.Outlined.AddCircleOutline, "Settings" to Icons.Outlined.Settings)
    BackHandler(browserPath != null || screen !in listOf("Archive")) {
        navigateTo(if (browserPath != null) screen else "Archive", closeBrowser = true)
    }
    BoxWithConstraints {
        val wide = maxWidth >= 700.dp
        val home = screen == "Archive" && browserPath == null
        val phoneHome = !wide && home
        val tabletHome = wide && home
        val showBrowser = browserConnection != null && (browserPath != null || screen == "Search" || screen == "Activity")
        val showAdd = connection != null && browserPath == null && screen == "Add"
        val tabletBrowser = wide && (showBrowser || showAdd)
        // The Add form must not navigate the retained Search document away
        // from an unfinished query. Both pages use the same signed-in session.
        val addState = remember(browserState) { ServerBrowserState(browserState.session) }
        val visibleBrowser = if (showAdd) addState else browserState
        val compactActions = maxWidth / LocalDensity.current.fontScale < 880.dp
        val menuState = rememberLazyListState()
        LaunchedEffect(phoneHome, connection?.id) {
            if (phoneHome && menuServerId != connection?.id) {
                menuState.scrollToItem(0)
                menuServerId = connection?.id
            }
        }
        val savedServers = registry.servers
        // Don't compete with the initial share POST by warming up Search
        // and authenticating the Home status card behind the sheet.
        val sharing = incoming?.externalShare == true || shareRequest != null
        val progress = rememberHomeProgress(repository, connection, home && !sharing)
        fun selectTab(destination: String) {
            if (destination == "Add") addPath = "add/"
            if (destination != "Search" || connection == null) {
                navigateTo(destination, closeBrowser = true)
                return
            }
            if (browserPath == null && screen != "Search") {
                navigateTo("Search", closeBrowser = true)
                // Opening the search route does not itself focus the editor.
                // Queue the same one-shot request and use the live form once it is ready.
                focusViewSearch = { focusViewSearch = null }
                return
            }
            noteUserNavigation()
            val revision = navigation.userNavigationVersion
            // A late WebView response must not change tabs after the user has moved on.
            focusViewSearch = { found ->
                if (navigation.userNavigationVersion == revision) {
                    focusViewSearch = null
                    if (!found) {
                        navigateTo("Search", closeBrowser = true)
                        focusViewSearch = { focusViewSearch = null }
                    }
                }
            }
        }
        val openSearch = { selectTab("Search") }
        fun openTransfer(menu: SnapshotTransferMenu) {
            noteUserNavigation()
            transferMenu = menu
            browserTitle = libraryRoute.name
            browserPath = libraryRoute.path
        }
        val switchServer: (ServerConfiguration) -> Unit = { selected ->
            noteUserNavigation()
            if (selected.token.isBlank()) {
                connectionRequest = IncomingRequest("connect", server = selected.server, addresses = selected.endpoints)
                navigateTo("Settings", closeBrowser = true)
            } else scope.launch {
                try { repository.selectConnection(selected.id) }
                catch (e: Exception) { routeError = e.message ?: "Couldn't switch servers." }
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (wide) NavigationRail(Modifier.fillMaxHeight().testTag("navigation.rail"), header = {
                if (tabletBrowser) {
                    IconButton(onClick = { navigateTo("Archive", closeBrowser = true) }, modifier = Modifier.testTag("navigation.back")) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to archive")
                    }
                } else BrandMark(Modifier.padding(vertical = 8.dp))
            }) {
                // Keep Back in reach even in a short landscape window.
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tabs.forEach { (name, icon) -> NavigationRailItem(selected = screen == name, onClick = { selectTab(name) }, icon = { Icon(icon, name) }, label = { Text(name) }, modifier = Modifier.testTag("tab.$name")) }
                    if (tabletBrowser && screen != "Activity" && browserState.session.value != null) {
                        HorizontalDivider(Modifier.width(40.dp).padding(vertical = 8.dp))
                        IconButton(onClick = visibleBrowser::reload) { Icon(Icons.Outlined.Refresh, "Reload") }
                        IconButton(onClick = visibleBrowser::openInBrowser) { Icon(Icons.Outlined.OpenInNew, "Open in browser") }
                    }
                }
            }
            Scaffold(
                // The IME can be only its hardware-keyboard navigation strip.
                // It still occupies space beyond navigationBars; keep the tabs
                // above it instead of letting it cover their labels.
                modifier = Modifier.weight(1f).imePadding(),
                topBar = {
                    // On tablets the page already has its own header. Let Scaffold
                    // reserve just the system insets while the rail handles navigation.
                    if (!tabletBrowser) TopAppBar(expandedHeight = if (tabletHome) 56.dp else 40.dp,
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                Text(browserPath?.let { browserTitle } ?: when (screen) {
                                    "Archive" -> "ArchiveBox"
                                    "Search" -> "Search Archive"
                                    "Add" -> "Add URLs"
                                    else -> screen
                                }, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                if (tabletHome) SearchEntry(openSearch, Modifier.weight(1f).padding(end = 12.dp))
                            }
                        },
                        navigationIcon = { if (browserPath != null) IconButton(onClick = { navigateTo(screen, closeBrowser = true) }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to archive") } else if (!wide && screen == "Activity") IconButton(onClick = { navigateTo("Archive") }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to archive") } else if (phoneHome) IconButton(onClick = { scope.launch { menuState.scrollToItem(0) } }, modifier = Modifier.testTag("tab.Archive")) {
                            BrandMark()
                        } else if (!wide) BrandMark(Modifier.padding(start = 16.dp, end = 8.dp)) },
                        actions = {
                            if (tabletHome) {
                                Button(onClick = { selectTab("Add") }, modifier = Modifier.testTag("home.add")) {
                                    Icon(Icons.Outlined.Add, null)
                                    Text("Add URLs")
                                }
                                // Keep search usable in split screen and at large font sizes.
                                for (menu in SnapshotTransferMenu.entries) {
                                    val importing = menu == SnapshotTransferMenu.Import
                                    val label = if (importing) "Import" else "Export"
                                    val tag = if (importing) "home.import" else "home.export"
                                    if (compactActions) {
                                        IconButton(onClick = { openTransfer(menu) }, enabled = connection != null, modifier = Modifier.testTag(tag)) {
                                            Icon(if (importing) Icons.Outlined.FileUpload else Icons.Outlined.FileDownload, label)
                                        }
                                    } else {
                                        TextButton(onClick = { openTransfer(menu) }, enabled = connection != null, modifier = Modifier.testTag(tag)) {
                                            Text(label)
                                            Icon(Icons.Outlined.ArrowDropDown, null)
                                        }
                                    }
                                }
                            }
                            if (phoneHome) {
                                if (savedServers.size > 1) ServerSwitcher(connection, savedServers, switchServer, compact = true)
                                IconButton(onClick = { navigateTo("Settings") }, modifier = Modifier.testTag("tab.Settings")) {
                                    Icon(Icons.Outlined.Settings, "Settings")
                                }
                            }
                            if (screen == "Archive") IconButton(onClick = { noteUserNavigation(); showGuide = true }, modifier = Modifier.testTag("setup.reopen")) { Icon(Icons.Outlined.HelpOutline, "Setup guide") }
                        })
                },
                bottomBar = {
                    if (phoneHome) HomeActions(openSearch) { selectTab("Add") }
                    // Keep 48dp touch targets and system navigation insets while
                    // omitting the extra label row; icons retain spoken names.
                    else if (!wide && screen != "Activity") NavigationBar(
                        modifier = Modifier.windowInsetsPadding(NavigationBarDefaults.windowInsets).height(48.dp),
                        windowInsets = WindowInsets(0, 0, 0, 0),
                    ) { tabs.forEach { (name, icon) -> NavigationBarItem(selected = screen == name && browserPath == null, onClick = { selectTab(name) }, icon = { Icon(icon, name) }, alwaysShowLabel = false, modifier = Modifier.testTag("tab.$name")) } }
                }
            ) { padding ->
                Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                    val c = browserConnection
                    LaunchedEffect(c?.id, phoneHome, sharing) {
                        if (c != null && phoneHome && !sharing && browserState.path == null) {
                            // Let Home paint before preparing Search. Loading its
                            // small server-owned document here keeps authentication,
                            // parsing and script initialization off the first tap.
                            withFrameNanos { }
                            withFrameNanos { }
                            browserState.path = searchEditorPath("")
                        }
                    }
                    if (showBrowser) {
                        browserState.path = browserPath ?: if (screen == "Activity") ACTIVITY_PATH else searchPath
                        browserState.activity = browserPath == null && screen == "Activity"
                    }
                    // Keep the AndroidView at one composition location. Detaching a
                    // retained WebView still tears down Chromium's rendering surface
                    // and makes returning to an already-loaded page paint from blank.
                    browserState.path?.takeIf { c != null }?.let { path ->
                        // Home already checks connectivity. Do not start another
                        // login while offline or before that connection is ready.
                        ServerBrowser(repository, c!!, path, browserState, visible = showBrowser, showActions = !wide,
                            prepare = phoneHome && !sharing && progress.data != null && !progress.offline && !progress.unavailable,
                            activity = browserState.activity, transferMenu = if (browserPath != null) transferMenu else null,
                            focusSearch = if (showBrowser) focusViewSearch else null,
                            onSearchPage = if (!showBrowser || screen == "Activity" && browserPath == null) null else { page, query ->
                                if (browserPath != null) browserPath = page
                                else {
                                    searchPath = page
                                    if (query != null) searchText = query
                                }
                            })
                    }
                    when {
                        showBrowser -> Unit
                        screen == "Settings" -> key(settingsDraftVersion) {
                            ConnectionSettings(repository, connectionRequest, onRequestConsumed = { connectionRequest = null }, onGuide = { showGuide = true }, discoverOnOpen = discoverOnOpen, onDiscoveryStarted = { discoverOnOpen = false })
                        }
                        showAdd -> {
                            DisposableEffect(addState) {
                                onDispose { addState.releaseView() }
                            }
                            ServerBrowser(repository, connection, addPath, addState, showActions = !wide)
                        }
                        screen == "Add" -> ConnectPrompt { navigateTo("Settings") }
                        screen == "Search" -> ConnectPrompt { navigateTo("Settings") }
                        screen == "Activity" -> ConnectPrompt { navigateTo("Settings") }
                        else -> HomeScreen(c, savedServers,
                            phoneHome = phoneHome, progress = progress.takeUnless { sharing }, listState = menuState, onSwitch = switchServer,
                            onActivity = { navigateTo("Activity") }, onConnect = { navigateTo("Settings") },
                            onRoute = { noteUserNavigation(); transferMenu = null; browserTitle = it.name; browserPath = it.path })
                    }
                }
            }
        }
    }
    shareRequest?.let { request ->
        key(request.nonce) {
            ShareSheet(repository, registry, request,
                onOpen = { destination, route ->
                    shareRequest = null
                    navigateTo("Archive", closeBrowser = true)
                    browserServerId = destination.id
                    browserTitle = route.name
                    browserPath = route.path
                },
                onConnect = { shareRequest = null; navigateTo("Settings", closeBrowser = true) },
                onDismiss = { shareRequest = null; onFinishShare() })
        }
    }
    routeError?.let { error -> AlertDialog(onDismissRequest = { routeError = null }, title = { Text("Couldn't open link") }, text = { Text(error) }, confirmButton = { TextButton(onClick = { routeError = null }) { Text("OK") } }) }
}

@Composable internal fun BrandMark(modifier: Modifier = Modifier, large: Boolean = false) {
    Surface(modifier.size(if (large) 84.dp else 28.dp), color = MaterialTheme.colorScheme.primary, shape = RoundedCornerShape(if (large) 24.dp else 8.dp)) {
        Image(painterResource(R.drawable.archivebox_logo), "ArchiveBox", modifier = Modifier.fillMaxSize())
    }
}

@Composable private fun HomeScreen(
    connection: ServerConfiguration?, servers: List<ServerConfiguration>, phoneHome: Boolean, progress: HomeProgressState?,
    listState: androidx.compose.foundation.lazy.LazyListState,
    onSwitch: (ServerConfiguration) -> Unit,
    onActivity: () -> Unit, onConnect: () -> Unit, onRoute: (ServerRoute) -> Unit,
) {
    val context = LocalContext.current
    val padding = if (phoneHome) PaddingValues(20.dp) else PaddingValues(horizontal = 16.dp, vertical = 4.dp)
    LazyColumn(Modifier.fillMaxSize().testTag("home"), state = listState, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (progress != null) item {
            if (connection == null) {
                Surface(onClick = onConnect, shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    ListItem(
                        headlineContent = { Text("Connect your server") },
                        supportingContent = { Text("Your data. Your devices. Your archive.") },
                        leadingContent = { Icon(Icons.Outlined.Link, null) },
                        trailingContent = { Icon(Icons.Outlined.ChevronRight, null) },
                    )
                }
            } else if (phoneHome) {
                HomeProgressStrip(progress, onActivity)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (servers.size > 1) ServerSwitcher(connection, servers, onSwitch)
                        else TextButton(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                            Icon(Icons.Outlined.Dns, null)
                            Text(connection.displayName, Modifier.weight(1f).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Icon(Icons.Outlined.ChevronRight, null)
                        }
                    }
                    Box(Modifier.weight(2f)) { HomeProgressStrip(progress, onActivity, inline = true) }
                }
            }
        }
        item { RouteRow(agentRoute, connection != null) { onRoute(agentRoute) } }
        item { SectionTitle("Collection") }
        items(collectionRoutes, key = { it.path }) { route ->
            RouteRow(route, connection != null) { onRoute(route) }
        }
        item {
            // The section heading opens the admin index without a duplicate Admin row.
            Row(
                Modifier.testTag("route.Admin").heightIn(min = 48.dp)
                    .clickable(enabled = connection != null) { onRoute(adminRoute) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(adminRoute.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Icon(adminRoute.icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
        items(adminRoutes) { route -> RouteRow(route, connection != null) { onRoute(route) } }
        item { SectionTitle("Help") }
        items(listOf(
            "ArchiveBox Docs" to "https://github.com/ArchiveBox/ArchiveBox/wiki",
            "Browser Extension" to "https://github.com/ArchiveBox/archivebox-browser-extension",
            "GitHub" to "https://github.com/ArchiveBox/android-archivebox",
            "Bug Reports" to "https://github.com/ArchiveBox/android-archivebox/issues",
            "Forum" to "https://zulip.archivebox.io",
        )) { (name, url) ->
            RouteRow(ServerRoute(name, url, Icons.Outlined.OpenInNew), true) { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
        item { Text("Your data. Your devices. Your archive.", modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
@Composable internal fun SectionTitle(title: String) { Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)) }
@Composable private fun RouteRow(route: ServerRoute, enabled: Boolean, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth().testTag("route.${route.name}")) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(route.icon, null, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
            Text(
                route.name, Modifier.weight(1f),
                fontWeight = if (route == libraryRoute) FontWeight.SemiBold else null,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
            )
            Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.outline)
        }
    }
}
@Composable internal fun ConnectPrompt(onConnect: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.Dns, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp)); Text("Connect your server", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(10.dp)); Text("Your archive lives on your own ArchiveBox server. Add its address and API key to get started.")
        Spacer(Modifier.height(20.dp)); Button(onClick = onConnect, modifier = Modifier.testTag("connect.open")) { Text("Settings") }
    }
}
@Composable internal fun ErrorCard(message: String, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth().testTag("error"), color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) { Icon(Icons.Outlined.ErrorOutline, null); Text(message, style = MaterialTheme.typography.bodyMedium) }
    }
}

internal const val SEARCH_EDITOR_PATH = "public/search-field/"

internal fun searchEditorPath(query: String): String = Uri.Builder().path(SEARCH_EDITOR_PATH)
    .appendQueryParameter("target", "admin")
    .apply { if (query.isNotBlank()) appendQueryParameter("q", query) }.build().toString()

internal fun archiveSearchPath(query: String): String = Uri.Builder().path("admin/core/snapshot/")
    .apply { if (query.isNotBlank()) appendQueryParameter("q", query) }.build().toString()

@Composable private fun SearchEntry(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    // Give the server editor the full screen for a keyboard, nested expressions and its suggestion list.
    OutlinedButton(onClick = onOpen, modifier = modifier.testTag("sidebar.searchField")) {
        Icon(Icons.Outlined.Search, contentDescription = null)
        Text("Search Archive", Modifier.padding(start = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable internal fun ServerSwitcher(
    connection: ServerConfiguration?, servers: List<ServerConfiguration>, onSwitch: (ServerConfiguration) -> Unit,
    compact: Boolean = false, share: Boolean = false, enabled: Boolean = true,
) {
    var switching by remember { mutableStateOf(false) }
    Box {
        val label = connection?.displayName ?: "Choose server"
        if (share) {
            val focus = LocalFocusManager.current
            Row(Modifier.testTag("share.serverSwitcher").clickable(enabled) {
                focus.clearFocus()
                switching = true
            }.heightIn(min = 32.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(connection?.shortest ?: label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Outlined.ArrowDropDown, "Switch server", Modifier.size(18.dp))
            }
        } else if (compact) TextButton(onClick = { switching = true }, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.widthIn(max = 136.dp).testTag("sidebar.serverSwitcher")) {
            Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ArrowDropDown, "Switch server", modifier = Modifier.size(18.dp))
        } else OutlinedButton(onClick = { switching = true }, modifier = Modifier.fillMaxWidth().testTag("sidebar.serverSwitcher")) {
            Icon(Icons.Outlined.Dns, null)
            Text(label, Modifier.weight(1f).padding(horizontal = 10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Outlined.ArrowDropDown, "Switch server")
        }
        DropdownMenu(expanded = switching, onDismissRequest = { switching = false }) {
            servers.forEach { server -> DropdownMenuItem(
                text = {
                    if (server.isLocalhost && server.endpoints.size == 1) {
                        Column {
                            Text("Localhost")
                            if (servers.any { it.id != server.id && it.isLocalhost }) Text(server.server, style = MaterialTheme.typography.bodySmall)
                        }
                    } else Text(server.shortest)
                },
                leadingIcon = { Icon(if (server.id == connection?.id) Icons.Outlined.CheckCircle else Icons.Outlined.Dns, null) },
                onClick = { switching = false; if (server.id != connection?.id) onSwitch(server) },
                modifier = Modifier.testTag(if (share) "share.switchServer.${server.id}" else "sidebar.switchServer.${server.id}")
            ) }
        }
    }
}

@Composable private fun HomeActions(
    onSearch: () -> Unit, onAdd: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 3.dp) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .height(IntrinsicSize.Min).testTag("home.actions"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchEntry(onSearch, Modifier.weight(1f).fillMaxHeight())
            Button(onClick = onAdd, modifier = Modifier.fillMaxHeight().testTag("tab.Add")) { Icon(Icons.Outlined.Add, null); Text("Add") }
        }
    }
}
