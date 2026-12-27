package io.archivebox.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import io.archivebox.app.data.LocalServer

// Wait until the local administrator has signed in. A declined Android
// permission leaves loopback working and can be granted from Settings later.
@Composable internal fun RequestSharingAccess(local: LocalServer) {
    val context = LocalContext.current
    val permission = "android.permission.ACCESS_LOCAL_NETWORK"
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), local::allowSharing)
    LaunchedEffect(local.running) {
        if (!local.running) return@LaunchedEffect
        if (Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            local.allowSharing(true)
        } else if (local.any || local.tailnet || local.lan || local.custom.isNotEmpty()) {
            launcher.launch(permission)
        }
    }
}

@Composable private fun NetworkChoice(label: String, selected: Boolean, enabled: Boolean = true, change: (Boolean) -> Unit) {
    Row(Modifier.testTag("network.${label.lowercase()}").toggleable(selected, enabled, Role.Checkbox, onValueChange = change)
        .heightIn(min = 48.dp).padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(selected, null, enabled = enabled)
        Spacer(Modifier.width(2.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (enabled) LocalContentColor.current else MaterialTheme.colorScheme.outline)
    }
}

@Composable internal fun LocalNetworkAccess(withPermission: (() -> Unit) -> Unit) {
    val local: LocalServer = viewModel()
    if (!local.running) return
    val context = LocalContext.current
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    val tailnet = local.networks.any { it.tailnet }
    val lan = local.networks.any { it.lan }
    var custom by rememberSaveable { mutableStateOf(local.custom) }
    var showCustom by rememberSaveable { mutableStateOf(local.custom.isNotEmpty()) }
    // Any is an alternative to the address list. Unchecking it restores the
    // previous selection, but choosing an interface starts a new list.
    fun select(tailnet: Boolean = !local.any && local.tailnet, lan: Boolean = !local.any && local.lan,
               addresses: String = if (local.any) "" else local.custom) {
        if (local.any) showCustom = false
        local.configure(any = false, tailnet = tailnet, lan = lan, custom = addresses)
    }
    fun save() = withPermission {
        select(addresses = custom)
        if (local.shareError == null) custom = local.custom
    }
    SectionTitle("This device")
    OutlinedCard(Modifier.fillMaxWidth()) {
        Text("Choose which networks can connect to this device’s archive.",
            Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp),
            style = MaterialTheme.typography.bodyMedium)
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            NetworkChoice("Any", local.any) { checked ->
                if (checked) withPermission { local.configure(any = true) }
                else local.configure(any = false)
            }
            NetworkChoice("Tailnet", !local.any && tailnet && local.tailnet, tailnet) { checked ->
                if (checked) withPermission { select(tailnet = true) }
                else select(tailnet = false)
            }
            if (!tailnet) IconButton(modifier = Modifier.width(36.dp), onClick = {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://tailscale.com/docs/install/android")))
            }) { Icon(Icons.AutoMirrored.Outlined.HelpOutline, "Tailscale setup guide") }
            if (lan) NetworkChoice("LAN", !local.any && local.lan) { checked ->
                if (checked) withPermission { select(lan = true) }
                else select(lan = false)
            }
            // Android does not expose evidence of inbound reachability through
            // carrier NAT or a firewall. A globally scoped address alone is insufficient.
            NetworkChoice("Custom", showCustom && !local.any) { checked ->
                if (local.any) select()
                showCustom = checked
                if (!checked) local.configure(custom = "")
                else if (custom.isNotBlank()) save()
            }
            if (showCustom && !local.any) OutlinedTextField(custom, { custom = it }, label = { Text("Custom IPv4 / IPv6") },
                placeholder = { Text("Comma-separated addresses") }, singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { save() }),
                trailingIcon = if (custom != local.custom) { { TextButton(onClick = { save() }) { Text("Apply") } } } else null,
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("network.addresses"))
        }
        // Keep the original server parameter first for older clients. Only
        // advertise verified endpoints, never the local administrator session.
        val addresses = local.networks.sortedWith(compareBy({ !it.tailnet && !it.lan }, { it.ip is java.net.Inet6Address }))
            .mapNotNull { local.shared[it]?.takeIf(String::isNotBlank) }
        if (addresses.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            var pairing by remember { mutableStateOf(false) }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("network.expand")) {
                    Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                    Text(if (expanded) "Hide addresses" else "Show addresses")
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { pairing = true }, modifier = Modifier.testTag("network.qr")) {
                    Icon(Icons.Outlined.QrCode, null)
                    Spacer(Modifier.width(4.dp))
                    Text("QR code")
                }
            }
            if (expanded) for (address in addresses) {
                Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(address, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("ArchiveBox", address)) }) {
                        Icon(Icons.Outlined.ContentCopy, "Copy address")
                    }
                }
            }
            if (pairing) AlertDialog(onDismissRequest = { pairing = false }, title = { Text("Guest QR code") },
                text = { GuestCode(addresses) },
                confirmButton = { TextButton(onClick = { pairing = false }) { Text("Done") } })
        }
    }
    local.shareError?.let { ErrorCard(it) }
}
