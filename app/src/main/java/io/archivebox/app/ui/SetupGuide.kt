package io.archivebox.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.graphics.vector.ImageVector
import io.archivebox.app.data.LocalServer
import io.archivebox.app.data.ArchiveRepository
import androidx.compose.ui.unit.dp

/**
 * The first-run guide intentionally stays self contained. It explains where the archive lives,
 * then hands connection and discovery to Settings through the existing callback.
 */
@Composable
internal fun SetupGuide(onLocal: () -> Unit, onConnect: () -> Unit, onDismiss: () -> Unit, onDiscover: () -> Unit = onConnect, onScan: (IncomingRequest) -> Unit) {
    var route by rememberSaveable { mutableStateOf<String?>(null) }
    val guideScrollState = remember(route) { androidx.compose.foundation.ScrollState(0) }
    BackHandler(route != null) {
        route = if (route == "choices") null else "choices"
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(
            Modifier.weight(1f).widthIn(max = 620.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
                .verticalScroll(guideScrollState)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            if (route == null) {
                SetupWelcome(onDismiss = onDismiss, onDiscover = onDiscover)
            } else if (route == "choices") {
                SetupChoices(onBack = { route = null }, onConnect = onConnect, onLocal = onLocal) { route = it }
            } else {
                SetupDetail(route!!, onBack = { route = "choices" }, onConnect = onConnect)
            }
        }

        if (route != "choices") Surface(tonalElevation = 3.dp) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (route) {
                    null -> {
                        ScanServer(onScan)
                        OutlinedButton(
                            onClick = onDiscover,
                            modifier = Modifier.fillMaxWidth().testTag("setup.discover"),
                        ) {
                            Icon(Icons.Outlined.Wifi, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Search for nearby servers")
                        }
                        OutlinedButton(
                            onClick = onConnect,
                            modifier = Modifier.fillMaxWidth().testTag("setup.skip"),
                        ) { Text("Connect to existing server") }
                        Button(
                            onClick = { route = "choices" },
                            modifier = Modifier.fillMaxWidth().testTag("setup.choose"),
                        ) { Text("Set up ArchiveBox") }
                    }
                    else -> {
                        Button(
                            onClick = onConnect,
                            modifier = Modifier.fillMaxWidth().testTag("setup.connect"),
                        ) { Text("My server is ready — connect") }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupWelcome(onDismiss: () -> Unit, onDiscover: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        BrandMark(large = true)
        TextButton(onClick = onDismiss, modifier = Modifier.testTag("setup.dismiss")) {
            Text("Maybe later")
        }
    }
    Text(
        "Keep the web that matters to you.",
        style = MaterialTheme.typography.headlineLarge,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.testTag("setup.welcome.heading"),
    )
    Text(
        "ArchiveBox saves copies of web pages so you can revisit them after the originals change or disappear.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        "Your archive needs a home. You can save pages on this device or connect to another computer.",
        style = MaterialTheme.typography.bodyLarge,
    )
    ArchiveDiagram()
    Text(
        "This app connects to your server to save links and browse your archive from your phone. You choose where the files live and who can access them.",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SetupChoices(onBack: () -> Unit, onConnect: () -> Unit, onLocal: () -> Unit, onChoice: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SetupHeader(onBack)
        Text("Where do you want your data to live?", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Your server is the device that downloads web pages and stores your archive.")
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((icon, text) in listOf(
                Icons.Outlined.Power to "On and plugged in most of the time",
                Icons.Outlined.Memory to ">4 GB RAM (ideally >8 GB) · >50 GB free storage",
            )) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, Modifier.size(16.dp))
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SetupChoice("This device", Icons.Outlined.Smartphone, "local", "BETA", "Save pages here while the app is open.", onLocal)
            SetupChoice("Remote server", Icons.Outlined.Dns, "remote", "Recommended", "Connect to your Mac or another server.", onConnect)
        }
        Text("Set up another device", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SetupChoice("iOS", Icons.Outlined.PhoneIphone, "ios") { onChoice("ios") }
            SetupChoice("Android", Icons.Outlined.Android, "android") { onChoice("android") }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SetupChoice("Mac", Icons.Outlined.LaptopMac, "mac") { onChoice("mac") }
            SetupChoice("Windows", Icons.Outlined.Window, "windows") { onChoice("windows") }
        }
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SetupChoice("Linux", Icons.Outlined.Terminal, "python") { onChoice("python") }
            SetupChoice("Docker", Icons.Outlined.Inventory2, "docker") { onChoice("docker") }
        }
    }
}

@Composable
internal fun LocalServerSetup(host: LocalServer, repository: ArchiveRepository, needsPassword: Boolean, onBack: () -> Unit) {
    var password by remember { mutableStateOf("") }
    BackHandler(onBack = onBack)
    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SetupHeader(onBack)
        Text("Run Server Locally", style = MaterialTheme.typography.headlineMedium)
        if (host.status != null) {
            val percent = host.downloadPercent
            if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(host.status.orEmpty(), Modifier.weight(1f))
                if (percent != null) Text("$percent%")
            }
        } else {
            if (!host.installed) Text("Download ArchiveBox (${host.imageSize}) to save pages on this device.")
            if (needsPassword) {
                Text("Administrator: admin")
                OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Administrator password") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().testTag("local.password"))
            }
            host.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(onClick = { host.start(repository, password); password = "" },
                enabled = !needsPassword || (password.isNotBlank() && password.none { it == '\n' || it == '\r' }),
                modifier = Modifier.testTag("local.start")) {
                Text(if (host.installed) "Start Server" else "Download and Start")
            }
        }
    }
}

@Composable
private fun SetupDetail(route: String, onBack: () -> Unit, onConnect: () -> Unit) {
    val context = LocalContext.current
    val docs = when (route) {
        "ios" -> "https://app.archivebox.io/"
        "android" -> "https://android.archivebox.io/"
        "windows" -> "https://windows.archivebox.io/"
        "mac" -> "https://app.archivebox.io/#your-server-your-choice"
        else -> "https://github.com/ArchiveBox/ArchiveBox#quickstart"
    }

    Column(Modifier.fillMaxWidth().testTag("guide.$route"), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SetupHeader(onBack)
        when (route) {
            "mac" -> MacSetup(onConnect)
            "ios" -> SetupHeading("ArchiveBox for iOS", "Open ArchiveBox on your iPhone or iPad. Choose Set up ArchiveBox to save pages there or connect to your server.")
            "android" -> SetupHeading("ArchiveBox for Android", "Open ArchiveBox on your other device. Choose Set up ArchiveBox, then This device or Remote server.")
            "windows" -> SetupHeading("Keep your archive on Windows", "Extract the ZIP and open ArchiveBox.exe. Choose This PC to create an administrator account.")
            "docker" -> DockerSetup()
            "python" -> PythonSetup()
        }
        OutlinedButton(
            onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(docs))) },
            modifier = Modifier.fillMaxWidth().testTag("guide.docs"),
        ) {
            Icon(Icons.Outlined.OpenInNew, null)
            Spacer(Modifier.width(8.dp))
            Text(if (route == "mac") "Mac server setup guide" else "Open setup guide")
        }
    }
}

@Composable
private fun MacSetup(onConnect: () -> Unit) {
    SetupHeading(
        "Keep your archive on a Mac",
        "ArchiveBox Server.app does the saving and stores the files. ArchiveBox for Android is how you use the archive.",
    )
    Text(
        "Requires an Apple Silicon Mac with macOS 26 or later. No Docker or terminal setup needed.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    GuideStep("1", "Install the server app", "On the Mac that will store your archive, download ArchiveBox Server.app, move it to Applications, and open it.")
    GuideStep("2", "Create your account", "Open the server’s Settings from its menu-bar icon and create an administrator account.")
    GuideStep("3", "Connect this app", "Return to Settings. Connect to the server, choose Get Key, and paste the API key here. The key lets this app access your archive.")
    GuideNote("Using an Android phone or another computer?", "In ArchiveBox Server’s Settings, choose Connect my devices. Keep the Mac awake and reachable over Wi-Fi or your VPN. Choose Find a server in Settings, or enter the address shown on the Mac.")
    NetworkAdvice(onConnect)
}

@Composable
private fun DockerSetup() {
    SetupHeading(
        "Install with Docker Compose",
        "Run these commands in Terminal on the computer that will store your archive. Docker Compose is the README’s recommended container installation and includes the archiving tools.",
    )
    ExternalLink("1. Install Docker first ↗", "https://docs.docker.com/get-docker/")
    Text("2. Create a collection and start the server", style = MaterialTheme.typography.titleMedium)
    CommandCard(
        "Docker Compose commands",
        "mkdir -p ~/archivebox/data && cd ~/archivebox\n" +
            "curl -fsSL 'https://docker-compose.archivebox.io' > docker-compose.yml\n" +
            "docker compose pull\n" +
            "docker compose up -d --wait",
    )
    Text("First startup creates the collection automatically. Keep the data folder: it holds your archive.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    FinishInstallation()
}

@Composable
private fun PythonSetup() {
    SetupHeading(
        "Install the Python package",
        "Use Terminal on a Mac or Linux computer you manage. The README recommends uv to install the package in its own environment; runtime tools are installed separately.",
    )
    ExternalLink("1. Install uv first ↗", "https://docs.astral.sh/uv/getting-started/installation/")
    Text("2. Install ArchiveBox and start the server", style = MaterialTheme.typography.titleMedium)
    CommandCard(
        "ArchiveBox install commands",
        "uv tool install --python 3.13 --prerelease explicit --upgrade 'archivebox>=0.9.0rc0,<0.10'\n" +
            "mkdir -p ~/archivebox/data && cd ~/archivebox/data\n" +
            "archivebox init\n" +
            "archivebox install\n" +
            "archivebox server 0.0.0.0:5797",
    )
    Text("Already use pip? ArchiveBox is also a Python package on PyPI. Follow the installation guide for supported Python versions and dependencies. Homebrew and Debian options are in the README too.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    FinishInstallation()
}

@Composable
private fun FinishInstallation() {
    GuideStep("3", "Create your account in the browser", "On that computer, open http://admin.archivebox.localhost:5797/admin/ and follow the web setup to create your first administrator.")
    GuideStep("4", "Connect this app", "Use the server address that opens from this device. In Settings, choose Get Key, sign in, create an API key, and paste it into the app.")
    NetworkAdvice()
}

@Composable
private fun NetworkAdvice(onConnect: (() -> Unit)? = null) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Wifi, null)
                Text("Connecting from another device", style = MaterialTheme.typography.titleMedium)
            }
            Text("Keep the server computer awake and reachable. A localhost address only works on the computer running the server. On your Android phone, use its network or VPN address instead; network setup may be needed first.", style = MaterialTheme.typography.bodyMedium)
            if (onConnect != null) {
                OutlinedButton(onClick = onConnect, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Outlined.Search, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Find a server in Settings")
                }
            }
        }
    }
}

@Composable
private fun SetupHeader(onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack, modifier = Modifier.testTag("guide.back")) {
            Icon(Icons.AutoMirrored.Outlined.ArrowBack, null)
            Spacer(Modifier.width(6.dp))
            Text("Back")
        }
        BrandMark()
    }
}

@Composable
private fun SetupHeading(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(description, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RowScope.SetupChoice(title: String, icon: ImageVector, route: String, badge: String? = null,
                                  subtitle: String? = null, action: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    Card(onClick = action, modifier = Modifier.weight(1f).fillMaxHeight().testTag("setup.$route"),
        colors = CardDefaults.cardColors(containerColor = primary.copy(alpha = if (badge == null) 0.05f else 0.1f)),
        border = androidx.compose.foundation.BorderStroke(1.dp, primary.copy(alpha = 0.2f))) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, null, Modifier.size(if (badge == null) 26.dp else 38.dp), tint = primary)
            Text(title, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            if (badge != null) Surface(color = primary.copy(alpha = 0.1f), shape = RoundedCornerShape(16.dp)) {
                Text(badge, color = primary, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp))
            }
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ExternalLink(label: String, url: String) {
    val context = LocalContext.current
    TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }) {
        Icon(Icons.Outlined.OpenInNew, null)
        Spacer(Modifier.width(6.dp))
        Text(label)
    }
}

@Composable
private fun GuideStep(number: String, title: String, detail: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) {
            Text(number, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GuideNote(title: String, detail: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
        Icon(Icons.Outlined.NetworkWifi, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun CommandCard(label: String, command: String) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SelectionContainer {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Text(command, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("guide.command"))
                }
            }
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(label, command))
                copied = true
            }, modifier = Modifier.testTag("guide.copy.$label")) {
                Icon(if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (copied) "Copied" else "Copy commands")
            }
        }
    }
}

@Composable
private fun ArchiveDiagram() {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val horizontal = maxWidth >= 430.dp
        Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.06f), shape = RoundedCornerShape(20.dp)) {
            if (horizontal) {
                Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    DiagramNode("Link", "Share", Icons.Outlined.Link)
                    Icon(Icons.Outlined.ArrowForward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    DiagramNode("Server", "Save a copy", Icons.Outlined.Storage)
                    Icon(Icons.Outlined.ArrowForward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    DiagramNode("Archive", "Read", Icons.Outlined.CollectionsBookmark)
                }
            } else {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DiagramNode("Link", "Share", Icons.Outlined.Link)
                    Icon(Icons.Outlined.ArrowDownward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    DiagramNode("Server", "Save a copy", Icons.Outlined.Storage)
                    Icon(Icons.Outlined.ArrowDownward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    DiagramNode("Archive", "Read", Icons.Outlined.CollectionsBookmark)
                }
            }
        }
    }
}

@Composable
private fun DiagramNode(title: String, caption: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(34.dp))
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Text(caption, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
