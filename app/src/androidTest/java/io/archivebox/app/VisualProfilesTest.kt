package io.archivebox.app

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.espresso.web.assertion.WebViewAssertions.webMatches
import androidx.test.espresso.web.model.Atoms
import androidx.test.espresso.web.sugar.Web.onWebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.waitForStable
import org.hamcrest.Matchers.equalTo
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real system configuration changes, restored even when an assertion fails. */
@RunWith(AndroidJUnit4::class)
class VisualProfilesTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val device get() = UiDevice.getInstance(instrumentation)
    private val context get() = instrumentation.targetContext
    private fun shell(command: String) = device.executeShellCommand(command)
    private fun awaitConfiguration(matches: (Configuration) -> Boolean) {
        // Application resources update before the Activity finishes relaunching.
        compose.waitUntil(10_000) {
            var ready = false
            instrumentation.runOnMainSync {
                ready = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>()
                    .any { it.hasWindowFocus() && matches(it.resources.configuration) }
            }
            ready
        }
    }
    private fun awaitHome() {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("tab.Archive").fetchSemanticsNodes().isNotEmpty() }
        if (compose.onAllNodesWithTag("share.sheet").fetchSemanticsNodes().isNotEmpty()) device.pressBack()
        compose.onNodeWithTag("tab.Archive").performClick()
        compose.onNodeWithTag("home").assertIsDisplayed()
    }
    private fun capture(id: String, dark: Boolean = false) {
        compose.waitForIdle()
        device.waitForIdle()
        val window = requireNotNull(instrumentation.uiAutomation.windows.firstOrNull { it.isActive })
        assertTrue("ArchiveBox must own the captured window", window.root?.packageName == context.packageName)
        assertTrue("The rendered app must settle before capture", !window.waitForStable().isTimeout)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val output = File(context.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
            File(output, "$id.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            if (dark) assertTrue("The rendered app background must actually be dark", Color.luminance(bitmap.getPixel(bitmap.width - 8, bitmap.height / 2)) < 0.2f)
        } finally { bitmap.recycle() }
    }

    @Test fun darkThemeAndTabletNavigation() {
        val size = Regex("Override size: ([0-9]+x[0-9]+)").find(shell("wm size"))?.groupValues?.get(1)
        val density = Regex("Override density: ([0-9]+)").find(shell("wm density"))?.groupValues?.get(1)
        val night = requireNotNull(Regex("Night mode: (auto|yes|no)\\b").find(shell("cmd uimode night"))) { "The dedicated test device must use auto, yes, or no night mode" }.groupValues[1]
        context.startActivity(requireNotNull(context.packageManager.getLaunchIntentForPackage("io.archivebox.app")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            awaitHome()
            shell("cmd uimode night yes")
            awaitConfiguration { it.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES }
            awaitHome()
            capture("dark-mode", dark = true)

            shell("cmd uimode night no")
            shell("wm size 1280x800")
            shell("wm density 160")
            awaitConfiguration { it.screenWidthDp >= 700 }
            awaitHome()
            compose.onNodeWithTag("navigation.rail").assertIsDisplayed()
            compose.onNodeWithTag("tab.Search").assertIsDisplayed()
            compose.onAllNodesWithTag("tab.Activity").assertCountEquals(0)
            compose.onNodeWithTag("home.progress").assertIsDisplayed()
            // Search and the toolbar actions must share a row above the live card.
            val search = compose.onNodeWithTag("sidebar.searchField").assertIsDisplayed().getUnclippedBoundsInRoot()
            for (tag in listOf("home.add", "home.import", "home.export")) {
                val action = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$tag must be beside search", action.left >= search.right && action.top < search.bottom && action.bottom > search.top)
            }
            capture("tablet")
            compose.onNodeWithTag("home.progress").performClick()
            compose.waitUntil(30_000) { compose.onAllNodesWithTag("browser.ready").fetchSemanticsNodes().isNotEmpty() }
            onWebView().check(webMatches(progressVisible, equalTo("visible")))
            fun backFromTabletPage() {
                val back = compose.onNodeWithTag("navigation.back").assertIsDisplayed()
                val button = back.getUnclippedBoundsInRoot()
                val page = compose.onNodeWithTag("browser.ready").assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("Back belongs beside the top of the page", button.right <= page.left && page.top <= button.top)
                back.performClick()
                compose.onNodeWithTag("home").assertIsDisplayed()
            }
            backFromTabletPage()
            // Import and Export share the Library WebView. Switching between
            // them must keep the renderer attached and allow a return Home.
            for (route in listOf("home.import", "home.export", "route.Library", "route.Domains", "route.Importers", "route.Rules Engine")) {
                if (route.startsWith("route.")) compose.onNodeWithTag("home").performScrollToNode(hasTestTag(route))
                compose.onNodeWithTag(route).assertIsEnabled().performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithTag("browser.ready").fetchSemanticsNodes().isNotEmpty()
                }
                compose.onAllNodesWithTag("error").assertCountEquals(0)
                if (route == "route.Library") {
                    // Returning through the normal Library entry must dismiss Export.
                    val menuOpen = Atoms.script(
                        """function() { return String(!!document.querySelector('[role="menu"]:popover-open')); }""",
                        Atoms.castOrDie(String::class.java),
                    )
                    onWebView().check(webMatches(menuOpen, equalTo("false")))
                }
                val open = compose.onNodeWithContentDescription("Open in browser").assertIsDisplayed().getUnclippedBoundsInRoot()
                val page = compose.onNodeWithTag("browser.ready").getUnclippedBoundsInRoot()
                assertTrue("Browser actions belong beside the page", open.right <= page.left && open.bottom <= page.bottom)
                backFromTabletPage()
            }
        } finally {
            shell("wm density ${density ?: "reset"}")
            shell("wm size ${size ?: "reset"}")
            shell("cmd uimode night $night")
        }
    }
}
