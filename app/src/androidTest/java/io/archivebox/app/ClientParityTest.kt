package io.archivebox.app

import android.content.Intent
import android.net.Uri
import android.graphics.Bitmap
import android.webkit.WebView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.espresso.web.assertion.WebViewAssertions.webMatches
import androidx.test.espresso.web.model.Atoms
import androidx.test.espresso.web.sugar.Web.onWebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import io.archivebox.app.data.ArchiveRepository
import io.archivebox.app.data.ServerConfiguration
import org.hamcrest.Matchers.equalTo
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

/** Uses real connection forms, encrypted preferences, discovery and authenticated server pages. */
@RunWith(AndroidJUnit4::class)
class ClientParityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun node(tag: String) = compose.onNodeWithTag(tag)
    private fun await(tag: String) = compose.waitUntil(30_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun click(tag: String, scroll: Boolean = false) { await(tag); if (scroll) node(tag).performScrollTo(); node(tag).performClick() }
    private fun fill(tag: String, value: String) { await(tag); node(tag).performScrollTo().performTextReplacement(value); androidx.test.espresso.Espresso.closeSoftKeyboard() }
    private fun shot(name: String) {
        compose.waitForIdle()
        UiDevice.getInstance(instrumentation).waitForIdle()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        val output = File(context.getExternalFilesDir(null), "parity").apply { mkdirs() }
        File(output, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }
    @Test fun shareHasOneEditorAndPersistsTags() {
        val args = InstrumentationRegistry.getArguments()
        val server = requireNotNull(args.getString("serverUrl"))
        val token = requireNotNull(args.getString("apiToken"))
        // Use the public connection flow: an incoming link only fills the draft;
        // Test & save still validates and encrypts the real server credential.
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("archivebox").authority("connect")
            .appendQueryParameter("server", server).appendQueryParameter("token", token).build())
            .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        click("connection.save", scroll = true)
        UiDevice.getInstance(instrumentation).wait(Until.findObject(By.res("com.android.permissioncontroller", "permission_allow_button")), 5_000)?.click()
        await("connection.status")
        click("tab.Add")
        await("browser.ready")
        onWebView().check(webMatches(Atoms.script("return location.pathname;", Atoms.castOrDie(String::class.java)), equalTo("/add/")))
        val url = "https://cowpig.github.io/about/?android-share=${System.currentTimeMillis()}"
        context.startActivity(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
            .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("share.sheet")
        await("share.accepted")
        // Sharing from the Add tab must leave only the sheet's tag editor.
        compose.onAllNodesWithTag("add.tags").assertCountEquals(1)
        node("share.url").assertTextContains(url, substring = true)
        node("add.save").assertDoesNotExist()
        shot("share")
        fill("add.tags", "android-share ")
        node("tag.android-share").assertExists()
        node("share.saveTags").assertDoesNotExist()
        node("share.done").assertDoesNotExist()
        node("add.tags").performScrollTo().performTextInput("research")
        node("add.tags").performImeAction()
        node("tag.research").assertExists()
        await("share.tagsSaved")
        shot("share-saved")
        // The crawl can be accepted before the worker creates its snapshot.
        // As soon as the icon appears, that exact snapshot must already exist.
        await("share.view")
        node("share.view").assertContentDescriptionEquals("View in archive").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("share.sheet").fetchSemanticsNodes().isEmpty() }
        await("browser.ready")
        node("share.sheet").assertDoesNotExist()
        node("tab.Archive").assertIsDisplayed()
        var detailPath: String? = null
        compose.waitUntil(30_000) {
            val request = URL("${server.trimEnd('/')}/api/v1/core/snapshots?search=${URLEncoder.encode(url, "UTF-8")}").openConnection() as HttpURLConnection
            request.setRequestProperty("Authorization", "Bearer $token")
            request.connectTimeout = 10_000
            request.readTimeout = 10_000
            try {
                assertEquals(200, request.responseCode)
                val items = JSONObject(request.inputStream.bufferedReader().use { it.readText() }).getJSONArray("items")
                val saved = (0 until items.length()).map(items::getJSONObject).singleOrNull { it.getString("url") == url }
                // The server redirects /snapshot/<id> to the canonical archive path.
                detailPath = saved?.let { "/" + it.getString("archive_path") }
                val tags = saved?.getJSONArray("tags")
                tags != null && (0 until tags.length()).map(tags::getString).toSet() == setOf("android-share", "research")
            } finally { request.disconnect() }
        }
        onWebView().check(webMatches(Atoms.script("return location.pathname;", Atoms.castOrDie(String::class.java)),
            equalTo(requireNotNull(detailPath))))
        UiDevice.getInstance(instrumentation).pressBack()
        await("home")
    }
    @Test fun shareSwitchesServersAndUndoesOnlyTheSelectedSubmission() {
        val args = InstrumentationRegistry.getArguments()
        val repository = ArchiveRepository(context)
        fun connect(server: String, token: String): ServerConfiguration {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("archivebox").authority("connect")
                .appendQueryParameter("server", server).appendQueryParameter("token", token).build())
                .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("connection.url") and hasText(server)).fetchSemanticsNodes().isNotEmpty() }
            click("connection.save", scroll = true)
            UiDevice.getInstance(instrumentation).wait(Until.findObject(By.res("com.android.permissioncontroller", "permission_allow_button")), 5_000)?.click()
            compose.waitUntil(10_000) { repository.registry.value.active_server?.server == server }
            return requireNotNull(repository.registry.value.active_server)
        }
        val first = connect(requireNotNull(args.getString("serverUrl")), requireNotNull(args.getString("apiToken")))
        val second = connect(requireNotNull(args.getString("secondServerUrl")), requireNotNull(args.getString("secondApiToken")))
        val url = args.getString("shareUrl") ?: "https://cowpig.github.io/about/?android-share=${System.currentTimeMillis()}"
        fun submissions(server: ServerConfiguration): List<String> {
            val request = URL(server.server.trimEnd('/') + "/api/v1/crawls/crawls").openConnection() as HttpURLConnection
            request.setRequestProperty("Authorization", "Bearer ${server.token}")
            try {
                assertEquals(200, request.responseCode)
                val items = JSONArray(request.inputStream.bufferedReader().use { it.readText() })
                return (0 until items.length()).map(items::getJSONObject).filter { it.getString("urls") == url }.map { it.getString("id") }
            } finally { request.disconnect() }
        }
        fun select(server: ServerConfiguration, expectTagSave: Boolean = false) {
            click("share.serverSwitcher", scroll = true)
            if (expectTagSave) await("share.tagsSaved")
            click("share.switchServer.${server.id}")
            compose.waitUntil(10_000) { repository.registry.value.default_server_ids == listOf(server.id) }
            await("share.accepted")
            assertEquals(second.id, repository.registry.value.active_server_id)
        }
        fun undo() {
            click("share.undo", scroll = true)
            compose.onNodeWithText("Remove from server").performClick()
            await("share.undone")
            node("share.view").assertDoesNotExist()
        }
        context.startActivity(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
            .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("share.accepted")
        val original = submissions(second).single()
        node("add.tags").performScrollTo().performClick().performTextInput("reference")
        select(first, expectTagSave = true)
        node("tag.reference").assertDoesNotExist()
        val other = submissions(first).single()
        // Entering private mode must not choose an account. Leaving it must
        // immediately replace that account without a second tap or confirmation.
        click("add.persona", scroll = true)
        click("share.persona.mode")
        compose.onAllNodesWithContentDescription("Selected").assertCountEquals(0)
        node("add.persona").assertTextContains("Choose persona")
        shot("share-persona-unselected")
        assertEquals(listOf(other), submissions(first))
        compose.onNodeWithText("Default").performClick()
        fun awaitPersona(name: String) = compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("add.persona") and isEnabled() and hasText(name, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        awaitPersona("Default")
        click("add.persona", scroll = true)
        click("share.persona.mode")
        awaitPersona("Anonymous")
        UiDevice.getInstance(instrumentation).pressBack()
        // Modern servers keep the ID. Older ones must have exactly one replacement.
        val receipts = mutableMapOf(first.id to submissions(first).single(), second.id to original)
        select(second)
        node("tag.reference").assertExists()
        assertEquals(listOf(original), submissions(second))
        args.getString("shareSeed")?.toInt()?.let { seed ->
            val random = kotlin.random.Random(seed)
            var current = second
            val depths = mutableMapOf(first.id to 0, second.id to 0)
            repeat(3) { round ->
                for (action in listOf("tags", "depth", "persona", "server").shuffled(random)) {
                    when (action) {
                        "server" -> {
                            current = if (current == first) second else first
                            select(current)
                        }
                        "tags" -> {
                            fill("add.tags", "research-$round ")
                            await("share.tagsSaved")
                            node("tag.research-$round").assertExists()
                        }
                        "depth" -> {
                            val depth = 1 - depths.getValue(current.id)
                            click("share.depth", scroll = true)
                            compose.onNodeWithText("Depth $depth ·", substring = true).performClick()
                            compose.waitUntil(30_000) {
                                compose.onAllNodes(hasTestTag("share.depth") and hasText("Depth $depth")).fetchSemanticsNodes().isNotEmpty()
                            }
                            depths[current.id] = depth
                        }
                        "persona" -> {
                            click("add.persona", scroll = true)
                            if (compose.onAllNodesWithText("Default").fetchSemanticsNodes().isEmpty()) click("share.persona.mode")
                            compose.onNodeWithText("Default").performClick()
                            compose.waitUntil(30_000) {
                                compose.onAllNodes(hasTestTag("add.persona") and isEnabled() and hasText("Default")).fetchSemanticsNodes().isNotEmpty()
                            }
                        }
                    }
                    node("error").assertDoesNotExist()
                    if (action == "depth" || action == "persona") receipts[current.id] = submissions(current).single()
                    assertEquals(listOf(receipts.getValue(second.id)), submissions(second))
                    assertEquals(listOf(receipts.getValue(first.id)), submissions(first))
                }
            }
            if (current != second) select(second)
            shot("share-edited")
        }
        undo()
        assertTrue(submissions(second).isEmpty())
        assertEquals(listOf(receipts.getValue(first.id)), submissions(first))
        select(first)
        undo()
        assertTrue(submissions(first).isEmpty())
    }

    @Test fun setupRememberedSwitchingAndEmbeddedSearch() {
        val args = InstrumentationRegistry.getArguments()
        val first = requireNotNull(args.getString("serverUrl"))
        val second = requireNotNull(args.getString("secondServerUrl"))
        val token = requireNotNull(args.getString("apiToken"))
        context.startActivity(requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("setup.skip").fetchSemanticsNodes().isNotEmpty() || compose.onAllNodesWithTag("tab.Archive").fetchSemanticsNodes().isNotEmpty() }
        if (compose.onAllNodesWithTag("setup.skip").fetchSemanticsNodes().isEmpty()) { click("tab.Archive"); click("setup.reopen") }
        shot("setup")
        click("setup.choose")
        for (route in listOf("ios", "android", "mac", "windows", "docker", "python")) {
            click("setup.$route", scroll = true); await("guide.$route"); shot("setup-$route"); click("guide.back", scroll = true)
        }
        click("setup.remote", scroll = true)
        click("connection.advanced", scroll = true)
        fill("connection.hints", first)
        // An already-granted LAN permission starts discovery on entry. Wait for
        // its sweep to finish so this second sweep actually receives the typed hint.
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("connection.discover") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        click("connection.discover", scroll = true)
        val device = UiDevice.getInstance(instrumentation)
        device.wait(Until.findObject(By.res("com.android.permissioncontroller", "permission_allow_button")), 5_000)?.click()
        await("discovery.server")
        val discovered = hasTestTag("discovery.server") and hasAnyDescendant(hasText(first))
        compose.waitUntil(30_000) { compose.onAllNodes(discovered).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(discovered).performScrollTo().assertIsDisplayed()
        shot("discovery")
        val secondToken = requireNotNull(args.getString("secondApiToken"))
        for ((server, key) in listOf(first to token, second to secondToken)) {
            fill("connection.url", server); fill("connection.token", key); click("connection.save", scroll = true)
            compose.waitUntil(30_000) { ArchiveRepository(context).registry.value.active_server?.server == server }
        }
        val registry = ArchiveRepository(context).registry.value
        val firstSaved = registry.servers.single { it.server == first }
        val secondSaved = registry.servers.single { it.server == second }
        node("history.server.${firstSaved.id}").performScrollTo().assertExists()
        shot("remembered")
        click("tab.Archive")
        node("sidebar.serverSwitcher").assertIsDisplayed()
        click("sidebar.serverSwitcher")
        for (saved in listOf(firstSaved, secondSaved)) {
            val label = if (saved.isLocalhost) "Localhost" else saved.server
            node("sidebar.switchServer.${saved.id}").assertTextContains(label)
        }
        click("sidebar.switchServer.${firstSaved.id}")
        compose.waitUntil(10_000) { ArchiveRepository(context).registry.value.active_server_id == firstSaved.id }
        assertEquals(registry.default_server_ids, ArchiveRepository(context).registry.value.default_server_ids)
        click("sidebar.searchField"); await("browser.ready")
        val query = "title:\"a & b/日本語\""
        enterServerSearch(query)
        shot("menu-search")
        submitServerSearch(); await("browser.ready")
        val expression = Atoms.script("return new URL(location.href).searchParams.get('q');", Atoms.castOrDie(String::class.java))
        onWebView().check(webMatches(expression, equalTo(query)))
        shot("embedded-search")
        click("tab.Archive")
        node("sidebar.serverSwitcher").assertIsDisplayed()
        click("sidebar.serverSwitcher"); click("sidebar.switchServer.${secondSaved.id}")
        click("sidebar.searchField"); await("browser.ready")
        onWebView().check(webMatches(Atoms.script("return document.querySelector('form[role=search] input[name=q]').value;", Atoms.castOrDie(String::class.java)), equalTo("")))
        onWebView().check(webMatches(Atoms.script("return location.origin;", Atoms.castOrDie(String::class.java)), equalTo(second.trimEnd('/'))))
        click("tab.Settings")
        click("history.server.${firstSaved.id}", scroll = true)
        compose.waitUntil(10_000) { ArchiveRepository(context).registry.value.active_server_id == firstSaved.id }
        compose.waitUntil(30_000) { compose.onAllNodesWithText("Connected to ${firstSaved.displayName}.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Remembered selection must restore its own API key", token == ArchiveRepository(context).registry.value.active_server?.token)
        shot("remembered-selected")
        // Forget through the UI, preserving any profiles that predated this acceptance run.
        for (saved in listOf(firstSaved, secondSaved)) {
            click("history.forget.${saved.id}", scroll = true); compose.onNodeWithText("Forget server", useUnmergedTree = true).performClick()
            compose.waitUntil(10_000) { ArchiveRepository(context).registry.value.servers.none { it.id == saved.id } }
        }
    }

    @Test fun serverAssetsStayCachedAcrossNativeTabs() {
        val args = InstrumentationRegistry.getArguments()
        val server = requireNotNull(args.getString("serverUrl"))
        val token = requireNotNull(args.getString("apiToken"))
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.Builder().scheme("archivebox").authority("connect")
            .appendQueryParameter("server", server).appendQueryParameter("token", token).build())
            .setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        click("connection.save", scroll = true)
        UiDevice.getInstance(instrumentation).wait(Until.findObject(By.res("com.android.permissioncontroller", "permission_allow_button")), 5_000)?.click()
        await("connection.status")
        click("tab.Archive")
        await("home")
        lateinit var retained: WebView
        onView(isAssignableFrom(WebView::class.java)).check { view, _ -> retained = view as WebView }
        compose.waitUntil(30_000) {
            var prepared = false
            instrumentation.runOnMainSync {
                prepared = retained.url?.contains("/public/search-field/") == true && retained.progress == 100
            }
            prepared
        }
        shot("home-search-prepared")
        instrumentation.runOnMainSync {
            assertFalse("Preparing Search must leave Home interactive", retained.isShown)
            assertFalse("Hidden search preparation must not steal native focus", retained.hasFocus())
        }
        click("sidebar.searchField"); await("browser.ready")
        // Preserve the live document and unfinished input across native tabs.
        val query = "title:ArchiveBox"
        enterServerSearch(query)
        UiDevice.getInstance(instrumentation).pressBack()
        click("tab.Add"); await("browser.ready")
        instrumentation.runOnMainSync {
            assertTrue("Native tabs must keep the browser attached to avoid rebuilding its rendering surface", retained.isAttachedToWindow)
            assertFalse("The retained browser must not cover the native screen", retained.isShown)
        }
        click("tab.Archive")
        click("sidebar.searchField"); await("browser.ready")
        onWebView().check(webMatches(Atoms.script("return document.querySelector('form[role=search] input[name=q]').value;", Atoms.castOrDie(String::class.java)), equalTo(query)))
        // A different server page still obeys HTTP caching rather than forcing
        // static assets back over the network on every native route change.
        click("tab.Archive")
        node("home").performScrollToNode(hasTestTag("route.Tags"))
        click("route.Tags"); await("browser.ready")
        // Search has its own minimal assets. Visit another admin page to
        // exercise reuse of the shared admin styles and scripts from Tags.
        click("tab.Archive")
        node("home").performScrollToNode(hasTestTag("route.Crawl Jobs"))
        click("route.Crawl Jobs"); await("browser.ready")
        // A retained WebView can still display the previous document while
        // Compose applies the route change; inspect the destination's cache.
        compose.waitUntil(30_000) {
            var loaded = false
            instrumentation.runOnMainSync {
                loaded = retained.url == "${server.trimEnd('/')}/admin/crawls/crawl/" && retained.progress == 100
            }
            loaded
        }
        onWebView().check(webMatches(Atoms.script("return location.pathname;", Atoms.castOrDie(String::class.java)), equalTo("/admin/crawls/crawl/")))
        onWebView().check(webMatches(Atoms.script("""
            const resources = performance.getEntriesByType('resource');
            return resources.some(resource =>
                new URL(resource.name).origin === location.origin &&
                new URL(resource.name).pathname.includes('/static/') &&
                resource.decodedBodySize > 0 && resource.transferSize === 0)
                ? 'cached' : JSON.stringify({url: location.href, resources});
        """.trimIndent(), Atoms.castOrDie(String::class.java)), equalTo("cached")))
        shot("browser-cache")
        UiDevice.getInstance(instrumentation).pressBack()
        await("home")
    }
}
