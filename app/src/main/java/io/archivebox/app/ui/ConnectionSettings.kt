package io.archivebox.app.ui

import android.Manifest
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.archivebox.app.data.*
import io.archivebox.app.BuildConfig
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException

@Composable internal fun ScanServer(onScan: (IncomingRequest) -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    fun accept(value: String?) {
        val link = value?.let { runCatching { IncomingRequest.from(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }.getOrNull() }
        if (link?.action == "connect" && link.token == null && link.addresses.isNotEmpty()) onScan(link)
        else error = "Scan an ArchiveBox server QR code."
    }
    val scanCode = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let(::accept) }
    val openImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val value = withContext(Dispatchers.IO) {
                runCatching {
                    // A camera roll image can be much larger than a QR code.
                    // Bound the decode before allocating a second pixel buffer.
                    val source = ImageDecoder.createSource(context.contentResolver, uri)
                    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) + 2047) / 2048)
                    }
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val image = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
                    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(image))).text
                }.getOrNull()
            }
            accept(value)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = {
            error = null
            scanCode.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setBeepEnabled(false).setPrompt("Scan an ArchiveBox server QR code"))
        }, modifier = Modifier.weight(1f).testTag("network.scan")) {
            Icon(Icons.Outlined.QrCodeScanner, null)
            Spacer(Modifier.width(8.dp))
            Text("Scan QR code")
        }
        IconButton(onClick = { error = null; openImage.launch("image/*") }, modifier = Modifier.testTag("network.image")) {
            Icon(Icons.Outlined.PhotoLibrary, "Open QR code image")
        }
    }
    error?.let { ErrorCard(it) }
}

@Composable internal fun ConnectionSettings(repository: ArchiveRepository, incoming: IncomingRequest?, onRequestConsumed: () -> Unit, onGuide: () -> Unit, discoverOnOpen: Boolean = false, onDiscoveryStarted: () -> Unit = {}) {
    val registry by repository.registry.collectAsStateWithLifecycle()
    val connection = registry.active_server
    var server by rememberSaveable { mutableStateOf(connection?.server.orEmpty()) }
    // Credentials intentionally remain in memory, never in Android's saved-instance bundle.
    var token by remember { mutableStateOf(connection?.takeIf { sameOrigin(it.server, server) }?.token.orEmpty()) }
    var showToken by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanJob by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var found by remember { mutableStateOf<List<DiscoveredServer>>(emptyList()) }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var hints by rememberSaveable { mutableStateOf("") }
    var pairing by remember { mutableStateOf<List<String>?>(null) }
    var disconnect by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf<ServerConfiguration?>(null) }
    var completed by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current
    val connectActions = remember { BringIntoViewRequester() }
    // A scan can add a row above the form. Wait for layout so long server
    // lists don't leave the sign-in fields and scan result off screen.
    suspend fun showConnection() {
        withFrameNanos { }
        connectActions.bringIntoView()
    }
    DisposableEffect(view) {
        val previous = view.importantForAutofill
        view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose { view.importantForAutofill = previous }
    }
    fun editServer(value: String) {
        val preservesOrigin = runCatching { sameOrigin(normalizeServer(server), normalizeServer(value)) }.getOrDefault(false)
        if (!preservesOrigin) { token = ""; showToken = false }
        server = value
        status = null
    }
    var afterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) afterPermission?.invoke() else error = "Allow local network access to reach ArchiveBox servers on your LAN or tailnet."
        afterPermission = null
    }
    fun withNetworkPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            afterPermission = action; permissionLauncher.launch("android.permission.ACCESS_LOCAL_NETWORK")
        } else action()
    }
    fun importServer(addresses: List<String>) {
        scope.launch {
            try {
                error = null
                val saved = repository.rememberServer(addresses)
                server = saved.server
                token = ""
                showToken = false
                status = "Saved ${saved.displayName}."
                withNetworkPermission {
                    scope.launch {
                        try {
                            val reachable = repository.api.route(saved)
                            if (server == saved.server && token.isEmpty()) server = reachable.server
                        } catch (_: java.io.IOException) {
                            // Keep offline destinations available for the next connection.
                        }
                    }
                }
            } catch (e: IllegalArgumentException) { error = e.message }
            showConnection()
        }
    }
    LaunchedEffect(incoming?.nonce) {
        if (incoming != null) {
            if (incoming.token == null && incoming.addresses.isNotEmpty()) {
                importServer(incoming.addresses)
                onRequestConsumed()
                return@LaunchedEffect
            }
            server = incoming.server.orEmpty(); token = incoming.token.orEmpty()
            status = "Review this connection request, then test and save it. Your saved connection hasn't changed."
            onRequestConsumed()
        }
    }
    fun check(save: Boolean) {
        // Bind the user-approved address and key before a permission prompt or network suspension.
        val requestedServer = server
        val requestedToken = token.trim()
        withNetworkPermission {
            scope.launch {
                busy = true; error = null; status = null
                try {
                    val urls = requestedServer.split(',').map(::normalizeServer).distinct()
                    val canonical = urls.first()
                    val previous = registry.servers.firstOrNull { canonical in it.endpoints }
                    val item = previous ?: ServerConfiguration(name = canonical, server = canonical, token = "")
                    val addresses = if (urls.size > 1) urls else item.endpoints
                    require(registry.servers.none { other -> other.id != item.id && other.endpoints.any { it in addresses } }) {
                        "These addresses match different saved servers."
                    }
                    // Bind a newly entered key to the selected address first. A
                    // faster answer from an unverified alias cannot claim it.
                    val identity = item.collectionId?.takeIf { it.length == 32 } ?: repository.api.collectionId(canonical)
                    val candidate = item.copy(server = canonical, addresses = addresses - canonical, token = requestedToken, collectionId = identity)
                    if (candidate.endpoints.size == 1) repository.api.discover(candidate.server)
                    repository.api.testToken(candidate)
                    server = candidate.server
                    if (save) { repository.saveConnection(candidate); repository.dismissSetup() }
                    status = if (save) "Connected. Your server and API key are saved on this device." else "Connection verified. Your server accepted this API key."
                } catch (e: Exception) { error = e.message ?: "Couldn't connect to the server." }
                finally { busy = false }
            }
        }
    }
    fun scan() {
        if (scanning) return
        withNetworkPermission {
            val previousScan = scanJob
            scanJob = scope.launch {
                previousScan?.cancelAndJoin()
                scanning = true; found = emptyList(); error = null; status = null; completed = 0; total = 0
                try {
                    Discovery(context, repository.api).scan(listOf(hints) + registry.servers.flatMap { it.endpoints }, onProgress = { done, count -> completed = done; total = count }, onSweepFinished = {
                        scanning = false
                        if (found.isEmpty()) status = "No ArchiveBox servers found. Enter an address above, or add a tailnet hostname and scan again."
                    }) { candidate ->
                        found = (found.filterNot { it.url == candidate.url } + candidate).sortedBy { it.url }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { error = e.message ?: "Discovery failed." }
                finally { scanning = false }
            }
        }
    }
    LaunchedEffect(Unit) {
        if (discoverOnOpen) {
            scan()
            onDiscoveryStarted()
        } else if (Build.VERSION.SDK_INT < 37 || context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") == PackageManager.PERMISSION_GRANTED) {
            // Ordinary settings entry only starts discovery when permission is already available.
            scan()
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(24.dp)) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Outlined.Dns, null, Modifier.size(34.dp)); Text("Network access", style = MaterialTheme.typography.headlineSmall)
                Text("Choose where to save web pages or open this phone’s archive on another device.")
            }
        }
        ScanServer { importServer(it.addresses) }
        LocalNetworkAccess(::withNetworkPermission)
        if (registry.servers.isNotEmpty()) {
            SectionTitle("Remembered connections")
            registry.servers.forEach { saved ->
                OutlinedCard(onClick = {
                    scope.launch {
                        busy = true; error = null
                        try {
                            val reachable = repository.api.route(saved)
                            server = reachable.server; token = saved.token; showToken = false
                            if (saved.token.isBlank()) {
                                status = "Enter your API key for ${saved.displayName}."
                                showConnection()
                                return@launch
                            }
                            repository.selectConnection(saved.id)
                            status = "Checking ${saved.displayName}…"
                            if (saved.endpoints.size == 1) repository.api.discover(saved.server)
                            repository.verifySavedConnection(saved)
                            status = "Connected to ${saved.displayName}. Your saved API key is ready."
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (e: Exception) { status = null; error = e.message ?: "Couldn't switch servers." }
                        finally { busy = false }
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("history.server.${saved.id}")) {
                    ListItem(headlineContent = { Text(saved.displayName) }, supportingContent = {
                        if (saved.endpoints.size > 1) Text("${saved.endpoints.size} addresses") else Text(saved.server)
                    },
                        trailingContent = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (!saved.isLocalhost) {
                                    IconButton(onClick = { pairing = saved.endpoints }) { Icon(Icons.Outlined.QrCode, "Show QR code") }
                                }
                                if (saved.token.isNotBlank()) Icon(Icons.Outlined.CheckCircle, "Saved API key; ready to switch")
                                IconButton(onClick = { forget = saved }, enabled = !busy, modifier = Modifier.testTag("history.forget.${saved.id}")) {
                                    Icon(Icons.Outlined.RemoveCircleOutline, "Forget server")
                                }
                            }
                        })
                }
            }
        }
        OutlinedTextField(server, { editServer(it) }, enabled = !busy, label = { Text("Server URL") }, placeholder = { Text("Comma-separated addresses") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true, modifier = Modifier.fillMaxWidth().testTag("connection.url"), leadingIcon = { Icon(Icons.Outlined.Link, null) })
        OutlinedTextField(token, { token = it; status = null }, enabled = !busy, label = { Text("API key") }, singleLine = true, visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth().testTag("connection.token"), leadingIcon = { Icon(Icons.Outlined.Key, null) }, trailingIcon = { IconButton(onClick = { showToken = !showToken }) { Icon(if (showToken) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility, if (showToken) "Hide API key" else "Show API key") } })
        TextButton(onClick = {
            scope.launch {
                runCatching {
                    val address = normalizeServer(server)
                    val saved = registry.servers.firstOrNull { address in it.endpoints }
                    if (saved == null) address else repository.api.route(saved).server
                }.onSuccess { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(io.archivebox.app.data.keyRecoveryUrl(it)))) }
                    .onFailure { error = it.message }
            }
        }, enabled = server.isNotBlank()) { Icon(Icons.Outlined.OpenInNew, null); Spacer(Modifier.width(8.dp)); Text("Get an API key from your server") }
        error?.let { ErrorCard(it) }
        status?.let { Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.testTag("connection.status")) { Text(it, Modifier.fillMaxWidth().padding(16.dp)) } }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(Modifier.bringIntoViewRequester(connectActions), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { check(false) }, enabled = !busy && server.isNotBlank() && token.isNotBlank(), modifier = Modifier.weight(1f).testTag("connection.test")) { Text("Test connection") }
            Button(onClick = { check(true) }, enabled = !busy && server.isNotBlank() && token.isNotBlank(), modifier = Modifier.weight(1f).testTag("connection.save")) { Text("Test & save") }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SectionTitle("Available servers")
        Text("Choose the computer or phone that stores your archive. You can also scan its guest QR code with your camera to fill in the address.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = { advanced = !advanced }, modifier = Modifier.testTag("connection.advanced")) {
            Text(if (advanced) "Hide advanced settings" else "Advanced")
            Icon(if (advanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
        }
        if (advanced) OutlinedTextField(hints, { hints = it }, label = { Text("Server hostnames or IP addresses") }, placeholder = { Text("archivebox.tailnet-name.ts.net") }, supportingText = { Text("Optional · paste hostnames, IP addresses, or tailscale status --json") }, maxLines = 4, modifier = Modifier.fillMaxWidth().testTag("connection.hints"))
        OutlinedButton(onClick = { scan() }, enabled = !scanning, modifier = Modifier.fillMaxWidth().testTag("connection.discover")) {
            Icon(Icons.Outlined.Radar, null); Spacer(Modifier.width(8.dp)); Text(if (scanning) "Looking for servers…" else "Find ArchiveBox servers")
        }
        Text("To reach your archive away from home, install Tailscale on both devices and sign in with the same account.", style = MaterialTheme.typography.bodyMedium)
        TailscaleLinks()
        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (scanning) Text("Checked $completed of $total addresses", style = MaterialTheme.typography.bodySmall)
        found.filterNot { candidate -> registry.servers.any { candidate.url in it.endpoints } }.forEach { candidate ->
            OutlinedCard(onClick = { editServer(candidate.url); status = "Selected ${candidate.label}. Enter its API key, then test and save." }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("discovery.server")) {
                ListItem(headlineContent = { Text(candidate.label) }, supportingContent = { Text(candidate.url) }, leadingContent = { Icon(Icons.Outlined.Dns, null) }, trailingContent = { Icon(Icons.Outlined.AddLink, null) })
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        TextButton(onClick = onGuide, modifier = Modifier.testTag("setup.reopen")) { Icon(Icons.Outlined.HelpOutline, null); Spacer(Modifier.width(8.dp)); Text("Open setup guide") }
        if (connection != null) TextButton(onClick = { disconnect = true }, modifier = Modifier.testTag("connection.disconnect")) { Text("Disconnect from server", color = MaterialTheme.colorScheme.error) }
        Text("Your API key is encrypted on this device. Shared URLs go only to the server you choose. No tracking or analytics.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("ArchiveBox ${BuildConfig.VERSION_NAME} · MIT", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("settings.version"))
    }
    forget?.let { saved ->
        AlertDialog(onDismissRequest = { forget = null }, title = { Text("Forget this server?") },
            text = { Text("Remove ${saved.server} and its saved API key from this device. Your archive and account stay on the server.") },
            confirmButton = { TextButton(onClick = { scope.launch {
                try {
                    repository.removeConnection(saved.id)
                    if (server in saved.endpoints) { server = ""; token = ""; showToken = false; status = null }
                    forget = null
                } catch (e: Exception) { error = e.message ?: "Couldn't forget this server."; forget = null }
            } }) { Text("Forget server") } },
            dismissButton = { TextButton(onClick = { forget = null }) { Text("Cancel") } })
    }
    pairing?.let { address ->
        AlertDialog(onDismissRequest = { pairing = null }, title = { Text("Guest QR code") },
            text = { GuestCode(address) },
            confirmButton = { TextButton(onClick = { pairing = null }) { Text("Done") } })
    }
    if (disconnect) AlertDialog(onDismissRequest = { disconnect = false }, title = { Text("Disconnect this device?") }, text = { Text("Your archive stays on the server. The saved API key and browser session will be removed from this device.") }, confirmButton = { TextButton(onClick = { scope.launch { repository.clearConnection(); token = ""; status = null; disconnect = false } }) { Text("Disconnect") } }, dismissButton = { TextButton(onClick = { disconnect = false }) { Text("Cancel") } })
}

@Composable internal fun TailscaleLinks() {
    val context = LocalContext.current
    var launch by remember { mutableStateOf<Intent?>(null) }
    // Recheck when the user returns from installing Tailscale.
    LifecycleResumeEffect(context) {
        launch = context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
        onPauseOrDispose {}
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = {
            context.startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://tailscale.com/download/android")))
        }) { Text(if (launch == null) "Install Tailscale" else "Open Tailscale") }
        TextButton(onClick = {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://tailscale.com/docs/install/android")))
        }) { Text("Setup guide") }
    }
}

@Composable internal fun GuestCode(addresses: List<String>) {
    // Share just the endpoint. Each device signs in with its own key.
    val bitmap = remember(addresses) {
        val link = Uri.Builder().scheme("archivebox").authority("connect").apply {
            addresses.forEach { appendQueryParameter("server", normalizeServer(it)) }
        }.build()
        val code = QRCodeWriter().encode(link.toString(), BarcodeFormat.QR_CODE, 600, 600)
        val pixels = IntArray(code.width * code.height) { if (code[it % code.width, it / code.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        Bitmap.createBitmap(pixels, code.width, code.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    Column {
        Image(bitmap, "Guest QR code", Modifier.fillMaxWidth().aspectRatio(1f))
    }
}
