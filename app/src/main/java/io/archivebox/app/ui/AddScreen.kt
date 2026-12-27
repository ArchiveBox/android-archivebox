package io.archivebox.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.archivebox.app.data.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class SubmissionState(initialText: String, initialPersona: String) : ViewModel() {
    val text = mutableStateOf(initialText)
    val tags = mutableStateOf<List<String>>(emptyList())
    val tagDraft = mutableStateOf("")
    val persona = mutableStateOf(initialPersona)
    val busy = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val tagError = mutableStateOf<String?>(null)
    val receipt = mutableStateOf<SubmissionReceipt?>(null)
    val tagsSaved = mutableStateOf(false)
    val removing = mutableStateOf(false)
    val removed = mutableStateOf(false)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun AddScreen(repository: ArchiveRepository, connection: ServerConfiguration?, initialText: String, onConnect: () -> Unit, onDone: (() -> Unit)? = null, requestId: String = "main", onPreventDismiss: (Boolean) -> Unit = {}) {
    if (connection == null) { ConnectPrompt(onConnect); return }
    val model: SubmissionState = viewModel(key = "submission:${connection.id}:$requestId") { SubmissionState(initialText, connection.persona ?: "Default") }
    val scope = model.viewModelScope
    // Shared content and submission receipts remain in memory; there is no offline submission queue.
    var text by model.text
    // Shared text can contain 200 KB. Parse it once per edit off the UI thread,
    // rather than once each for the count, domain chip, button and submission.
    val parsedUrls by produceState<Pair<String, List<String>>?>(null, text) {
        value = text to withContext(Dispatchers.Default) { extractUrls(text) }
    }
    // Never let a fast Save tap submit the previous edit while parsing catches up.
    val urls = parsedUrls?.takeIf { it.first == text }?.second.orEmpty()
    val firstUrl = urls.firstOrNull()
    val domain by produceState<String?>(null, firstUrl) {
        // OkHttp's first suffix lookup reads its bundled public-suffix database.
        // Keep that I/O out of composition so opening a share never blocks a frame.
        value = withContext(Dispatchers.IO) { firstUrl?.toHttpUrlOrNull()?.let { it.topPrivateDomain() ?: it.host } }
    }
    var tags by model.tags
    var tagDraft by model.tagDraft
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var serverTags by remember(connection.id) { mutableStateOf<List<String>>(emptyList()) }
    var personas by remember { mutableStateOf<List<ServerPersona>>(emptyList()) }
    var persona by model.persona
    var personaMenu by remember { mutableStateOf(false) }
    var busy by model.busy
    var error by model.error
    var tagError by model.tagError
    var receipt by model.receipt
    var tagsSaved by model.tagsSaved
    var removing by model.removing
    var removed by model.removed
    var confirmRemoval by remember { mutableStateOf(false) }
    SideEffect { onPreventDismiss(busy || removing || !removed && receipt != null && (!tagsSaved || tagDraft.isNotBlank())) }
    LaunchedEffect(connection.id) {
        suggestions = repository.recentTags(connection.id)
        try { personas = repository.api.personas(connection) } catch (_: Exception) { /* Server default remains usable when persona listing is restricted. */ }
    }
    val tagQuery = tagDraft.substringAfterLast(',').trim()
    LaunchedEffect(connection, tagQuery) {
        serverTags = emptyList()
        if (tagQuery.isNotEmpty()) kotlinx.coroutines.delay(200)
        try { serverTags = repository.api.tagSuggestions(connection, tagQuery) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { /* Manual tags and device history remain available offline. */ }
    }
    suspend fun saveTags() {
        val accepted = receipt ?: return
        busy = true; tagError = null; tagsSaved = false
        try {
            repository.api.updateTags(connection, accepted, tags)
            repository.rememberTags(connection.id, tags)
            suggestions = repository.recentTags(connection.id)
            tagsSaved = true
        } catch (e: Exception) { tagError = e.message ?: "Couldn't save tags." }
        finally { busy = false }
    }
    fun addDraft() {
        tags = normalizeTags(tags + normalizeTags(tagDraft)); tagDraft = ""; tagsSaved = false
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Surface(color = if (receipt != null || removed) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(24.dp)) {
            Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(if (removed) Icons.Outlined.DeleteOutline else if (receipt != null) Icons.Outlined.CheckCircle else Icons.Outlined.BookmarkAdd, null, Modifier.size(38.dp))
                Text(if (removed) "Removed from server" else if (receipt != null) "Saved to your server" else "Worth keeping.", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag(if (removed) "share.undone" else if (receipt != null) "share.accepted" else "add.heading"))
                Text(if (removed) "This submission was removed. Previous captures are kept." else if (receipt != null) "ArchiveBox has accepted your links. Your server will capture them in the background." else "Save links now and revisit them long after the web moves on.")
                Text(connection.shortest, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (!removed) {
            if (receipt == null) {
                OutlinedTextField(text, { text = it }, label = { Text("URLs to archive") }, placeholder = { Text("https://example.com/article\nOne link per line, or paste shared text") }, minLines = 3, maxLines = 7, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("add.urls"))
                val count = urls.size
                Text(if (count == 1) "1 link ready to save" else "$count links ready to save", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                receipt!!.queued_urls.forEach { url -> Text(url, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("share.url")) }
            }
            SectionTitle("Organize with tags")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = "⭐️" in tags, onClick = { tags = if ("⭐️" in tags) tags - "⭐️" else tags + "⭐️"; tagsSaved = false }, enabled = !busy, label = { Text("Favorite") }, leadingIcon = { Icon(Icons.Outlined.StarOutline, null, Modifier.size(18.dp)) }, modifier = Modifier.testTag("add.favorite"))
                domain?.takeIf { it !in tags }?.let { suggested -> SuggestionChip(onClick = { tags = normalizeTags(tags + suggested); tagsSaved = false }, enabled = !busy, label = { Text(suggested) }, modifier = Modifier.testTag("add.domainTag")) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().testTag("add.selectedTags")) {
                tags.forEach { tag -> InputChip(selected = true, onClick = { if (!busy) { tags = tags - tag; tagsSaved = false } }, enabled = !busy, label = { Text(tag) }, trailingIcon = { Icon(Icons.Outlined.Close, "Remove tag $tag", Modifier.size(16.dp)) }, modifier = Modifier.testTag("tag.$tag")) }
            }
            OutlinedTextField(tagDraft, { tagDraft = it }, label = { Text("Add tags, separated by commas") }, singleLine = true, enabled = !busy, keyboardActions = KeyboardActions(onDone = { addDraft() }), modifier = Modifier.fillMaxWidth().testTag("add.tags"), trailingIcon = { IconButton(onClick = { addDraft() }, enabled = tagDraft.isNotBlank() && !busy, modifier = Modifier.testTag("add.tagsConfirm")) { Icon(Icons.Outlined.Add, "Add tags") } })
            val matchingSuggestions = normalizeTags(suggestions.filter { it.contains(tagQuery, ignoreCase = true) } + serverTags)
                .filter { suggested -> tags.none { it.equals(suggested, ignoreCase = true) } }.take(8)
            if (matchingSuggestions.isNotEmpty()) {
                Text("Suggested tags", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("add.tagSuggestions")) {
                    matchingSuggestions.forEach { tag -> SuggestionChip(onClick = {
                        tags = normalizeTags(tags + normalizeTags(tagDraft.substringBeforeLast(',', "")) + tag)
                        tagDraft = ""; tagsSaved = false
                    }, enabled = !busy, label = { Text(tag) }, icon = { Icon(Icons.Outlined.Add, "Add suggested tag $tag", Modifier.size(16.dp)) }, modifier = Modifier.testTag("suggestedTag.$tag")) }
                }
            }
            if (receipt == null) {
                SectionTitle("Persona")
                Box {
                    OutlinedButton(onClick = { personaMenu = true }, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("add.persona")) { Icon(Icons.Outlined.AccountCircle, null); Spacer(Modifier.width(8.dp)); Text(persona); Spacer(Modifier.weight(1f)); Icon(Icons.Outlined.ExpandMore, null) }
                    DropdownMenu(expanded = personaMenu, onDismissRequest = { personaMenu = false }) {
                        (listOf("Default") + personas.map { it.name }).distinct().forEach { name -> DropdownMenuItem(text = { Text(name) }, onClick = { persona = name; personaMenu = false; scope.launch { runCatching { repository.saveConnection(connection.copy(persona = name), select = false) }.onFailure { error = it.message } } }) }
                    }
                }
                Text("Choose a server persona to capture pages that need a login.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            error?.let { ErrorCard(it) }
            tagError?.let { ErrorCard("Links saved; tags weren't saved. $it") }
            if (tagsSaved && receipt != null) Text("Tags saved", color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.testTag("share.tagsSaved"))
            if (busy || removing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (receipt == null) {
                Button(onClick = {
                    addDraft()
                    scope.launch {
                        busy = true; error = null
                        try {
                            require(urls.isNotEmpty()) { "Add at least one HTTP or HTTPS URL." }
                            receipt = repository.api.submit(connection.copy(persona = persona), urls)
                            if (tags.isNotEmpty()) saveTags()
                        } catch (e: Exception) { error = "Submission could not be confirmed. Check your server before trying again. ${e.message.orEmpty()}" }
                        finally { busy = false }
                    }
                }, enabled = urls.isNotEmpty() && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp).testTag("add.save")) { Icon(Icons.Outlined.BookmarkAdd, null); Spacer(Modifier.width(8.dp)); Text(if (busy) "Saving…" else "Save to ArchiveBox") }
            } else {
                if (!tagsSaved || tagDraft.isNotBlank() || tagError != null) Button(onClick = { addDraft(); scope.launch { saveTags() } }, enabled = !busy && !removing, modifier = Modifier.fillMaxWidth().testTag("share.saveTags")) { Text(if (tagError != null) "Retry saving tags" else "Save tags") }
                Button(onClick = {
                    scope.launch {
                        if (tagDraft.isNotBlank()) addDraft()
                        if (!tagsSaved) saveTags()
                        if (tagError == null) {
                            if (onDone != null) onDone() else { receipt = null; text = ""; tags = emptyList(); tagsSaved = false }
                        }
                    }
                }, enabled = !busy && !removing, modifier = Modifier.fillMaxWidth().testTag("share.done")) { Text(if (onDone != null) "Done" else "Save another link") }
                TextButton(onClick = { confirmRemoval = true }, enabled = !busy && !removing, modifier = Modifier.testTag("share.undo")) { Icon(Icons.Outlined.Undo, null); Spacer(Modifier.width(8.dp)); Text("Undo this submission") }
            }
        } else Button(onClick = { if (onDone != null) onDone() else { removed = false; receipt = null; text = ""; tags = emptyList() } }, modifier = Modifier.testTag("share.done")) { Text("Done") }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false }, title = { Text("Remove this submission?") }, text = { Text("Stops this crawl and removes the links submitted by this share. Previous captures of the same URLs are kept.") }, confirmButton = {
        TextButton(onClick = { confirmRemoval = false; scope.launch { removing = true; error = null; try { repository.api.removeSubmission(connection, receipt!!); removed = true } catch (e: Exception) { error = "Removal wasn't confirmed. ${e.message.orEmpty()}" } finally { removing = false } } }) { Text("Remove from server") }
    }, dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Keep it") } })
}
