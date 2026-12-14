package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.GitHubReleaseFetchPayload
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CompletableDeferred
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileDrawerUpdateCheckTest {
    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    private fun releaseJson(tag: String): String =
        """
        {
          "tag_name": "$tag",
          "name": "Lework $tag",
          "draft": false,
          "prerelease": false,
          "html_url": "https://github.com/letrahoo/lework/releases/tag/$tag",
          "published_at": "2026-11-30T02:00:00Z",
          "body": "## What's Changed\n* fix(app): keep mobile drawer open for inline update checks",
          "assets": [
            {
              "name": "lework-$tag-android-release.apk",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/lework-$tag-android-release.apk",
              "size": 41943040
            }
          ]
        }
        """.trimIndent()

    @Test
    fun mobileDrawerInlineCheckShowsLoadingAndUpToDateWithoutClosingDrawerOrOpeningDialog() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.appVersionOverride = "v0.9.7 (90700)"

        var fetchCount = 0
        val secondCheckGate = CompletableDeferred<Result<GitHubReleaseFetchPayload>>()
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            fetchCount++
            if (fetchCount == 2) {
                secondCheckGate.await()
            } else {
                Result.success(GitHubReleaseFetchPayload(jsonBody = releaseJson("v0.9.7")))
            }
        }

        val fake = FakeHubTransport()
        lateinit var store: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, fake) }
            store = created
            Box(modifier = Modifier.size(width = 402.dp, height = 874.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) {
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.lastCheckedAtMs > 0L
        }

        onNodeWithTag("topbar_btn_menu").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_btn_settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_btn_settings").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_check_update_btn", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_check_update_btn", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("检查更新", useUnmergedTree = true).assertIsDisplayed()

        // Tap "检查更新": stays in Settings, shows inline spinner/text, does NOT open dialog
        onNodeWithTag("drawer_check_update_btn", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            store.state.value.appUpdate.checking &&
                onAllNodesWithText("检查中…", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("检查中…", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty())
        assertFalse(store.state.value.appUpdate.showUpdateDialog)

        // Resolve as up-to-date: shows inline "已是最新", keeps drawer open, still no dialog
        secondCheckGate.complete(Result.success(GitHubReleaseFetchPayload(jsonBody = releaseJson("v0.9.7"))))
        waitUntil(timeoutMillis = 3_000L) {
            !store.state.value.appUpdate.checking &&
                onAllNodesWithText("已是最新", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("已是最新", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty())
        assertFalse(store.state.value.appUpdate.showUpdateDialog)

        // Tapping "已是最新" allows re-checking right away
        onNodeWithTag("drawer_check_update_btn", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            fetchCount == 3 && !store.state.value.appUpdate.checking
        }
        assertEquals(3, fetchCount)
        onNodeWithText("已是最新", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun mobileDrawerInlineCheckShowsErrorAndRetryOpensDialogOverOpenDrawer() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.appVersionOverride = "v0.9.7 (90700)"

        var fetchCount = 0
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            fetchCount++
            when (fetchCount) {
                1 -> Result.success(GitHubReleaseFetchPayload(jsonBody = releaseJson("v0.9.7")))
                2 -> Result.failure(IllegalStateException("Network offline"))
                else -> Result.success(GitHubReleaseFetchPayload(jsonBody = releaseJson("v0.9.8")))
            }
        }

        val fake = FakeHubTransport()
        lateinit var store: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, fake) }
            store = created
            Box(modifier = Modifier.size(width = 402.dp, height = 874.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) {
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.lastCheckedAtMs > 0L
        }

        onNodeWithTag("topbar_btn_menu").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_btn_settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_btn_settings").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_check_update_btn", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

        // Manual check fails -> inline error + retry button, drawer stays open, no modal dialog
        onNodeWithTag("drawer_check_update_btn", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            !store.state.value.appUpdate.checking &&
                onAllNodesWithTag("drawer_update_error", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_update_error", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Network offline", substring = true, useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("重试", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty())

        // Tap "重试" -> discovers v0.9.8 -> surfaces green pill & opens update dialog over Settings
        onNodeWithTag("drawer_check_update_btn", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_dialog").assertIsDisplayed()

        // Closing update dialog returns directly to Settings with the new version pill
        onNodeWithTag("app_update_close_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty()
        }
        onNodeWithTag("drawer_update_pill", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun mobileDrawerUpdatePillKeepsDrawerOpenWhenDialogCloses() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.appVersionOverride = "v0.9.7 (90700)"
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            Result.success(GitHubReleaseFetchPayload(jsonBody = releaseJson("v0.9.8")))
        }

        val fake = FakeHubTransport()
        lateinit var store: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, fake) }
            store = created
            Box(modifier = Modifier.size(width = 402.dp, height = 874.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) {
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.hasUpdate
        }

        onNodeWithTag("topbar_btn_menu").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_btn_settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_btn_settings").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_update_pill", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_update_pill", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_dialog").assertIsDisplayed()

        onNodeWithTag("app_update_close_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty()
        }
        onNodeWithTag("drawer_update_pill", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_btn_usage", useUnmergedTree = true).assertIsDisplayed()
    }
}
