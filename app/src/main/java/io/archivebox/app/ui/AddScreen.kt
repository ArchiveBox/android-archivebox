package io.archivebox.app.ui

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.archivebox.app.data.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class SubmissionState(
    private val repository: ArchiveRepository,
    private val connection: ServerConfiguration,
    text: String, initialDepth: Int,
) : ViewModel() {
    var urls by mutableStateOf<List<String>>(emptyList())
    var receipt by mutableStateOf<SubmissionReceipt?>(null)
    var tags by mutableStateOf<List<String>>(emptyList())
    val tagDraft = TextFieldState()
    private val separators = Regex("[\\s,]+")
    var recentTags by mutableStateOf(repository.recentTags(connection.id))
    var tagError by mutableStateOf<String?>(null)
    var savingTags by mutableStateOf(false)
    private var savedTags = emptyList<String>()
    private var tagOperation: Job? = null
    val defaultAnonymous: String get() = connection.persona?.takeIf(::isAnonymousPersona)
        ?.takeIf { name -> personas.any { it.name == name } }
        ?: personas.firstOrNull { isAnonymousPersona(it.name) }?.name ?: "Anonymous"
    var persona by mutableStateOf(connection.persona ?: "Default")
    var depth by mutableIntStateOf(initialDepth)
    var prompt by mutableStateOf("")
    var taskUrl by mutableStateOf("")
    var session by mutableStateOf<String?>(null)
    var page by mutableStateOf<ServerRoute?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var removed by mutableStateOf(false)
    var dismissAfterSave by mutableStateOf(false)
    var personas by mutableStateOf<List<ServerPersona>>(emptyList())
    var revision by mutableIntStateOf(0)
    var restarting by mutableStateOf(false)
    private val site get() = urls.singleOrNull()?.toHttpUrlOrNull()?.let { it.topPrivateDomain() ?: it.host }

    var personaError by mutableStateOf<String?>(null)
    private suspend fun loadPersonas() {
        personaError = null
        try { personas = repository.api.personas(connection, site) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { personaError = failure.message ?: "Couldn’t load personas." }
    }

    init {
        // Edit the live buffer, since replacing the value on recomposition can
        // lose keystrokes that arrive immediately after a space.
        viewModelScope.launch {
            snapshotFlow { tagDraft.text.toString() }.collect { input ->
                if (separators.containsMatchIn(input)) commitDraft(keepSuffix = true)
            }
        }
        // A share can contain 200 KB. Parse it once and own the POST here so
        // rotation or recomposition never queues the same intent twice.
        operation {
            urls = withContext(Dispatchers.Default) { extractUrls(text) }
            taskUrl = urls.firstOrNull() ?: error("Share a link from your browser or another app.")
            submit()
        }
    }

    private fun operation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "Couldn’t confirm the update." }
            finally { busy = false }
        }
    }

    private suspend fun submit() {
        loadPersonas()
        // A shared URL carries no browser login state. Never infer a private
        // default from another domain or another server.
        val preferred = personas.find { it.name == connection.persona }
        persona = preferred?.takeIf { isAnonymousPersona(it.name) || (it.siteCookieCount ?: 0) > 0 }?.name
            ?: defaultAnonymous
        receipt = repository.api.submit(connection.copy(persona = persona), urls, depth, available = personas)
        // Tags entered before acceptance belong to a separate PATCH.
        saveTags()
    }

    private suspend fun submitReplacement() {
        val pending = tags
        receipt = repository.api.submit(connection.copy(persona = persona), urls, depth, pending, onlyNew = false, available = personas)
        savedTags = pending
        saveTags()
    }

    fun retry() = operation {
        if (receipt == null && revision > 0) return@operation submitReplacement()
        if (removed) {
            removed = false
            receipt = null
            session = null
            savedTags = emptyList()
            tagError = null
        }
        submit()
    }

    fun commitDraft(keepSuffix: Boolean = false) {
        // Only split typed input. Suggested tag names can contain spaces.
        val text = tagDraft.text.toString()
        val end = if (keepSuffix) text.indexOfLast { it.isWhitespace() || it == ',' } + 1 else text.length
        if (end == 0) return
        tagDraft.edit { replace(0, end, "") }
        updateTags(tags + text.substring(0, end).split(separators))
    }

    fun updateTags(values: List<String>) {
        tags = normalizeTags(values)
        saveTags()
    }

    fun saveTags() {
        val accepted = receipt ?: return
        if (savingTags || removed || (tags == savedTags && tagError == null)) return
        savingTags = true
        tagError = null
        tagOperation = viewModelScope.launch {
            try {
                // Coalesce rapid typing before writing to the crawl and all its snapshots.
                delay(350)
                // A cancelled PATCH can still land on the server. Serialize the
                // writes and pick up the newest list after each acknowledgement.
                do {
                    val pending = tags
                    repository.api.updateTags(connection, accepted, pending)
                    savedTags = pending
                    repository.rememberTags(connection.id, pending)
                    recentTags = repository.recentTags(connection.id)
                } while (tags != savedTags)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { tagError = failure.message ?: "Couldn’t save tags." }
            finally { savingTags = false }
        }
    }

    fun update(newDepth: Int = depth, newPersona: String = persona, reselect: Boolean = false) {
        if (busy || removed) return
        val old = receipt ?: return
        if (!reselect && newDepth == depth && newPersona == persona) return
        // Switching away from a public persona must not depend on saving a tag.
        // Finish any PATCH already in flight so it cannot resume the old capture.
        val anonymous = isAnonymousPersona(newPersona) && (reselect || newPersona != persona)
        if (!anonymous) commitDraft()
        operation {
            tagOperation?.join()
            if (!anonymous && tagError != null) return@operation
            restarting = true
            try {
                val api = repository.api
                if (!old.supportsCrawlEdits) {
                    // 0.9.77 and rc113–rc115 ignore depth/persona PATCH. Remove this branch
                    // after ArchiveBox >=1.0.0 has been released for more than one year.
                    api.removeSubmission(connection, old)
                    receipt = null
                    session = null
                    depth = newDepth
                    persona = newPersona
                    revision++
                    submitReplacement()
                    tagError = null
                    return@operation
                }
                if (api.restartCrawl(connection, old, newDepth, newPersona.takeIf { reselect || it != persona })) {
                    receipt = old.copy(snapshot_id = null)
                    revision++
                    session = null
                }
                depth = newDepth
                persona = newPersona
            } finally { restarting = false }
        }
    }

    fun viewArchive(snapshotId: String) {
        commitDraft()
        operation {
            tagOperation?.join()
            if (tagError == null) page = ServerRoute("Archived page", "snapshot/$snapshotId/index.html")
        }
    }

    fun sendTask() {
        val accepted = receipt ?: return
        if (session != null || prompt.isBlank()) return
        commitDraft()
        operation {
            // The agent reads tags from the snapshot when building its context.
            tagOperation?.join()
            if (tagError == null) {
                session = repository.api.submitAgentTask(connection, accepted, taskUrl, prompt)
                prompt = ""
            }
        }
    }

    fun undo() = operation {
        tagOperation?.join()
        repository.api.removeSubmission(connection, requireNotNull(receipt))
        removed = true
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ShareSheet(
    repository: ArchiveRepository, registry: ServerRegistry, request: IncomingRequest,
    onOpen: (ServerConfiguration, ServerRoute) -> Unit, onConnect: () -> Unit, onDismiss: () -> Unit,
) {
    val servers = registry.servers.filter { it.token.isNotBlank() }
    var selectedId by rememberSaveable { mutableStateOf(registry.default_server_ids.firstOrNull()) }
    var switchingTo by rememberSaveable { mutableStateOf<String?>(null) }
    var initialDepth by rememberSaveable { mutableIntStateOf(0) }
    val connection = servers.firstOrNull { it.id == selectedId }
    // Each server owns its crawl, tags, persona, AI session and Undo history.
    // Returning to a server (including a removed share) must never POST again.
    val model = if (connection == null) null else viewModel(key = "submission:${connection.id}:${request.nonce}") {
        SubmissionState(repository, connection, request.text, initialDepth)
    }
    LaunchedEffect(switchingTo, model?.savingTags) {
        val target = switchingTo ?: return@LaunchedEffect
        if (model?.savingTags == true) return@LaunchedEffect
        if (model?.removed == true || model?.tagError == null) {
            initialDepth = model?.depth ?: 0
            selectedId = target
        }
        switchingTo = null
    }
    LaunchedEffect(connection, model?.receipt != null) {
        if (connection != null && model?.receipt != null && !model.removed && connection.id != registry.default_server_ids.firstOrNull()) {
            try { repository.selectDefaultServer(connection) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { model.error = failure.message ?: "Couldn’t save the default server." }
        }
    }
    var discard by remember { mutableStateOf(false) }
    // Back, scrim taps and swipes must flush the last unseparated word before
    // finish() clears the Activity's ViewModels and cancels their requests.
    fun canDismiss(): Boolean {
        if (model == null || model.removed) return true
        model.commitDraft()
        if (model.savingTags || model.busy) {
            model.dismissAfterSave = true
            return false
        }
        discard = model.tagError != null
        return !discard
    }
    if (model != null && model.dismissAfterSave && !model.busy && !model.savingTags) {
        LaunchedEffect(model) {
            model.dismissAfterSave = false
            if (model.tagError == null && model.error == null) onDismiss()
        }
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || canDismiss() })
    ModalBottomSheet(onDismissRequest = { if (canDismiss()) onDismiss() }, sheetState = sheet) {
        if (connection == null || model == null) {
            if (servers.isEmpty()) ConnectPrompt(onConnect)
            else ServerSwitcher(null, servers, { selectedId = it.id }, share = true)
        } else key(connection.id) {
            ShareContent(repository, connection, model, servers) {
                if (!model.removed) model.commitDraft()
                switchingTo = it.id
            }
        }
    }
    if (connection != null) model?.page?.let { route -> LaunchedEffect(route) { onOpen(connection, route) } }
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text("Discard unsaved tags?") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Discard") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Keep editing") } })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ShareContent(
    repository: ArchiveRepository, connection: ServerConfiguration, model: SubmissionState,
    servers: List<ServerConfiguration>, onSwitch: (ServerConfiguration) -> Unit,
) {
    val focus = LocalFocusManager.current
    val accepted = model.receipt != null
    var confirmRemoval by remember { mutableStateOf(false) }
    var serverTags by remember { mutableStateOf<List<String>>(emptyList()) }
    val firstUrl = model.urls.firstOrNull()
    val domain by produceState<String?>(null, firstUrl) {
        value = withContext(Dispatchers.IO) { firstUrl?.toHttpUrlOrNull()?.let { it.topPrivateDomain() ?: it.host } }
    }
    val query = model.tagDraft.text.toString()
    LaunchedEffect(accepted, query) {
        if (!accepted) return@LaunchedEffect
        serverTags = emptyList()
        if (query.isNotEmpty()) delay(200)
        try { serverTags = repository.api.tagSuggestions(connection, query) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Recent and manual tags remain available. */ }
    }
    val editable = (!accepted || !model.busy) && !model.dismissAfterSave
    Column(Modifier.fillMaxWidth().testTag("share.sheet").imePadding()
        .verticalScroll(rememberScrollState()).pointerInput(focus) {
            // Blank space and labels do not normally take focus in Compose.
            detectTapGestures { focus.clearFocus() }
        }.padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val removed = model.removed
            Icon(when {
                removed -> Icons.Outlined.DeleteOutline
                accepted -> Icons.Outlined.CheckCircle
                else -> Icons.Outlined.BookmarkAdd
            }, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(when {
                    removed -> "Removed from server"
                    accepted -> "Saved to ArchiveBox"
                    model.busy -> "Saving to ArchiveBox…"
                    else -> "Couldn’t confirm submission"
                }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag(if (removed) "share.undone" else if (accepted) "share.accepted" else "share.pending"))
                if (servers.size > 1) ServerSwitcher(connection, servers, onSwitch,
                    share = true, enabled = !model.busy && !model.dismissAfterSave)
                else Text(connection.shortest, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val receipt = model.receipt
            if (receipt != null && !removed) {
                // The crawl receipt is enough to confirm the save. Observe
                // snapshot creation separately, only while the sheet is visible.
                // Changing depth or persona invalidates the previous link.
                val owner = LocalLifecycleOwner.current
                var snapshot by remember(receipt, model.revision) { mutableStateOf(receipt.snapshot_id) }
                LaunchedEffect(owner, receipt, model.revision) {
                    owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        var interval = 500L
                        while (snapshot == null) {
                            try { snapshot = repository.api.firstSnapshotId(connection, receipt) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* A lookup failure cannot invalidate the saved crawl. */ }
                            if (snapshot == null) delay(interval)
                            interval = (interval * 2).coerceAtMost(5_000L)
                        }
                    }
                }
                snapshot?.let { id ->
                    FilledTonalIconButton(onClick = {
                        focus.clearFocus()
                        model.viewArchive(id)
                    }, enabled = !model.busy, modifier = Modifier.testTag("share.view")) {
                        Icon(Icons.AutoMirrored.Outlined.OpenInNew, "View in archive")
                    }
                }
                TextButton(onClick = {
                    focus.clearFocus()
                    confirmRemoval = true
                }, enabled = !model.busy, modifier = Modifier.testTag("share.undo")) {
                    Icon(Icons.AutoMirrored.Outlined.Undo, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Undo")
                }
            }
        }
        if (model.removed) {
            TextButton(onClick = model::retry, enabled = !model.busy) { Text("Save again") }
            return@Column
        }
        model.urls.forEach { url ->
            Text(url, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("share.url"))
        }
        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        model.error?.let {
            ErrorCard(it)
            if (!accepted && model.urls.isNotEmpty()) TextButton(onClick = model::retry) { Text("Try again") }
        }
        if (model.urls.isEmpty()) return@Column
        ShareOptions(model)
        model.personaError?.let { ErrorCard(it) }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Tags", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (model.savingTags) Text("Saving…", style = MaterialTheme.typography.labelMedium)
            else if (model.tagError == null && accepted && model.tags.isNotEmpty() && query.isEmpty()) {
                Text("Tags saved", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag("share.tagsSaved"))
            }
        }
        if (model.tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().testTag("add.selectedTags")) {
            model.tags.forEach { tag ->
                InputChip(selected = true, onClick = {
                    model.updateTags(model.tags - tag)
                    focus.clearFocus()
                }, enabled = editable, label = { Text(tag) },
                    trailingIcon = { Icon(Icons.Outlined.Close, "Remove tag $tag", Modifier.size(16.dp)) },
                    modifier = Modifier.testTag("tag.$tag"))
            }
        }
        OutlinedTextField(state = model.tagDraft, label = { Text("Add tags") }, lineLimits = TextFieldLineLimits.SingleLine, enabled = editable,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
            onKeyboardAction = { model.commitDraft(); focus.clearFocus() },
            modifier = Modifier.fillMaxWidth().onFocusChanged { if (!it.isFocused) model.commitDraft() }.testTag("add.tags"))
        model.tagError?.let {
            ErrorCard(it)
            TextButton(onClick = model::saveTags, enabled = editable) { Text("Retry") }
        }
        val favorite = "⭐️"
        val suggestions = normalizeTags(listOfNotNull(domain) + model.recentTags + serverTags).filter { tag ->
            tag != favorite && tag.contains(query, ignoreCase = true) && model.tags.none { it.equals(tag, ignoreCase = true) }
        }.take(8)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("add.tagSuggestions")) {
            FilterChip(selected = favorite in model.tags, onClick = {
                focus.clearFocus()
                model.updateTags(if (favorite in model.tags) model.tags - favorite else model.tags + favorite)
            }, enabled = editable, label = { Text("Favorite") },
                leadingIcon = { Icon(Icons.Outlined.StarOutline, null, Modifier.size(18.dp)) }, modifier = Modifier.testTag("add.favorite"))
            suggestions.forEach { tag ->
                SuggestionChip(onClick = {
                    // Complete the typed prefix instead of committing it as a second tag.
                    model.tagDraft.clearText()
                    model.updateTags(model.tags + tag)
                    focus.clearFocus()
                }, enabled = editable, label = { Text(tag) },
                    icon = { Icon(Icons.Outlined.Add, "Add suggested tag $tag", Modifier.size(16.dp)) },
                    modifier = Modifier.testTag(if (tag == domain) "add.domainTag" else "suggestedTag.$tag"))
            }
        }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false }, title = { Text("Remove this submission?") },
        text = { Text("Stops this crawl and removes the links submitted by this share. Previous captures are kept.") },
        confirmButton = { TextButton(onClick = { confirmRemoval = false; model.undo() }) { Text("Remove from server") } },
        dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Keep it") } })
}

@Composable private fun PersonaBadge(text: String) {
    Surface(shape = MaterialTheme.shapes.extraSmall, color = MaterialTheme.colorScheme.surfaceVariant) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable private fun ShareOptions(model: SubmissionState) {
    val focus = LocalFocusManager.current
    val enabled = model.receipt != null && !model.busy && !model.dismissAfterSave
    var pendingMode by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val privateMode = pendingMode ?: !isAnonymousPersona(model.persona)
    val selection = model.persona.takeIf { pendingMode == null }
    val profile = model.personas.find { it.name == selection }
    val age = syncAge(profile?.syncedAt)
    val colors = MaterialTheme.colorScheme
    val tint = when {
        model.restarting || !privateMode || selection == null -> colors.outline
        profile?.siteCookieCount == 0 -> colors.error
        (profile?.siteCookieCount ?: 0) > 0 && age != null -> androidx.compose.ui.graphics.Color(0xff208645)
        else -> colors.outline
    }
    var depthMenu by remember { mutableStateOf(false) }
    var personaMenu by remember { mutableStateOf(false) }
    var urlMenu by remember { mutableStateOf(false) }
    var showPrompt by remember(model.session) { mutableStateOf(model.prompt.isNotEmpty()) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            OutlinedButton(onClick = { focus.clearFocus(); depthMenu = true }, enabled = enabled,
                contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.testTag("share.depth")) {
                Text("Depth ${model.depth}")
                Icon(Icons.Outlined.ExpandMore, "Crawl depth", Modifier.size(18.dp))
            }
            DropdownMenu(expanded = depthMenu, onDismissRequest = { depthMenu = false }) {
                listOf("Just this page", "Linked pages", "Two hops", "Three hops", "Four hops").forEachIndexed { depth, label ->
                    DropdownMenuItem(text = { Text("Depth $depth · $label") },
                        onClick = { depthMenu = false; model.update(newDepth = depth) })
                }
            }
        }
        Box(Modifier.weight(1f)) {
            OutlinedButton(onClick = { focus.clearFocus(); personaMenu = true }, enabled = enabled,
                contentPadding = PaddingValues(horizontal = 10.dp), modifier = Modifier.fillMaxWidth().testTag("add.persona"),
                border = androidx.compose.foundation.BorderStroke(1.dp, tint)) {
                if (model.restarting) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                else Icon(Icons.Outlined.AccountCircle, "Persona", Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(selection ?: "Choose persona", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
            }
            DropdownMenu(expanded = personaMenu, onDismissRequest = { personaMenu = false }) {
                DropdownMenuItem(
                    text = { Text("Sync site cookies") },
                    leadingIcon = { Checkbox(checked = privateMode, onCheckedChange = null) },
                    trailingIcon = { if (age != null) PersonaBadge(age) },
                    // Unchecking can be an urgent correction of a public capture.
                    // Checking only shows accounts: picking one implicitly could expose the URL.
                    onClick = {
                        if (privateMode) {
                            pendingMode = null
                            model.update(newPersona = model.defaultAnonymous, reselect = true)
                        } else pendingMode = true
                    },
                    enabled = enabled,
                    modifier = Modifier.testTag("share.persona.mode"))
                HorizontalDivider()
                val names = (listOf("Default") + model.personas.map { it.name } + model.persona).distinct()
                    .let { if (it.any(::isAnonymousPersona)) it else it + "Anonymous" }
                names.filter { isAnonymousPersona(it) != privateMode }.forEach { name ->
                    val count = model.personas.find { it.name == name }?.siteCookieCount ?: 0
                    DropdownMenuItem(enabled = enabled, text = {
                        Text(if (name == model.defaultAnonymous) "$name (Default)" else name)
                    }, trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (count > 0) PersonaBadge(if (count == 1) "1 cookie" else "$count cookies")
                            if (name == selection) Icon(Icons.Outlined.Check, "Selected", Modifier.size(18.dp))
                            else Spacer(Modifier.size(18.dp))
                        }
                    }, onClick = {
                        personaMenu = false
                        model.update(newPersona = name, reselect = pendingMode != null)
                        pendingMode = null
                    })
                }
            }
        }
        FilledTonalIconButton(onClick = {
            focus.clearFocus()
            val session = model.session
            if (session != null) model.page = ServerRoute("AI Agent", session) else showPrompt = !showPrompt
        }, enabled = enabled, modifier = Modifier.testTag("share.agent")) {
            if (model.session != null) Icon(Icons.Outlined.Check, "Open AI task", Modifier.testTag("share.session"))
            else Icon(Icons.Outlined.AutoAwesome, "Ask AI about this capture")
        }
    }
    if (showPrompt && model.session == null) {
        val requester = remember { FocusRequester() }
        LaunchedEffect(Unit) { requester.requestFocus() }
        if (model.urls.size > 1) Box {
            OutlinedButton(onClick = { urlMenu = true }, enabled = enabled) {
                Text(model.taskUrl, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Icon(Icons.Outlined.ExpandMore, "Choose URL")
            }
            DropdownMenu(expanded = urlMenu, onDismissRequest = { urlMenu = false }) {
                model.urls.forEach { url ->
                    DropdownMenuItem(text = { Text(url) }, onClick = { model.taskUrl = url; urlMenu = false })
                }
            }
        }
        fun send() {
            focus.clearFocus()
            model.sendTask()
        }
        OutlinedTextField(model.prompt, { model.prompt = it }, label = { Text("AI task") }, singleLine = true,
            enabled = enabled, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            trailingIcon = { IconButton(onClick = ::send, enabled = enabled && model.prompt.isNotBlank()) {
                Icon(Icons.AutoMirrored.Outlined.Send, "Send AI task")
            } }, modifier = Modifier.fillMaxWidth().focusRequester(requester).testTag("share.prompt"))
    }
}
