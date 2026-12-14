@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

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
import dev.lework.platform.SavedSessionPrefs
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MinimizableAppUpdateTest {
    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    private fun sampleReleaseJson(tag: String = "v0.9.18"): String =
        """
        {
          "tag_name": "$tag",
          "name": "Lework $tag",
          "draft": false,
          "prerelease": false,
          "html_url": "https://github.com/letrahoo/lework/releases/tag/$tag",
          "published_at": "2026-12-08T06:00:00Z",
          "body": "## What's Changed\n* feat(app): allow minimizing update dialog during download",
          "assets": [
            {
              "name": "Lework-$tag-macos-arm64.dmg",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/Lework-$tag-macos-arm64.dmg",
              "size": 115715693
            },
            {
              "name": "lework-$tag-android-release.apk",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/lework-$tag-android-release.apk",
              "size": 41943040
            }
          ]
        }
        """.trimIndent()

    @Test
    fun storeMinimizedUpdateTracksProgressPreservesErrorOnExpandAndDismissesCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            JvmPlatformTestHooks.appVersionOverride = "Lework Desktop v0.9.17"
            JvmPlatformTestHooks.canInstallDesktopUpdate = true
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(GitHubReleaseFetchPayload(jsonBody = sampleReleaseJson("v0.9.18")))
            }

            val firstGate = CompletableDeferred<Result<String>>()
            val secondGate = CompletableDeferred<Result<String>>()
            var attempt = 0
            JvmPlatformTestHooks.onInstallDesktopUpdate = { _, fileName, _, _, onProgress ->
                attempt++
                if (attempt == 1) {
                    onProgress(0.4f, "正在下载 $fileName (40%)…")
                    firstGate.await()
                } else {
                    onProgress(0.6f, "正在下载 $fileName (60%)…")
                    secondGate.await()
                }
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true, openDialog = true)
            advanceUntilIdle()
            assertTrue(store.state.value.appUpdate.showUpdateDialog)

            // Start download and minimize
            store.startAppUpdateAction()
            testScheduler.runCurrent()
            assertTrue(store.state.value.appUpdate.installing)
            assertFalse(store.state.value.appUpdate.showMinimizedProgress)

            store.minimizeAppUpdateDialog()
            assertFalse(store.state.value.appUpdate.showUpdateDialog)
            assertTrue(store.state.value.appUpdate.installMinimized)
            assertTrue(store.state.value.appUpdate.showMinimizedProgress)

            // Cannot dismiss minimized bar while download is active
            store.dismissMinimizedAppUpdateBar()
            assertTrue(store.state.value.appUpdate.showMinimizedProgress)

            // Triggering checkForAppUpdates(openDialog = true) restores active download dialog without cancelling it
            store.checkForAppUpdates(manual = true, openDialog = true)
            assertTrue(store.state.value.appUpdate.showUpdateDialog)
            assertTrue(store.state.value.appUpdate.installing)
            assertFalse(store.state.value.appUpdate.showMinimizedProgress)

            // Minimize again and let background download fail
            store.minimizeAppUpdateDialog()
            firstGate.complete(Result.failure(IllegalStateException("连接重置")))
            advanceUntilIdle()

            assertFalse(store.state.value.appUpdate.installing)
            assertTrue(store.state.value.appUpdate.installMinimized)
            assertTrue(store.state.value.appUpdate.showMinimizedProgress)
            assertEquals("连接重置", store.state.value.appUpdate.installError)

            // Re-opening from minimized failure preserves the error message for user inspection
            store.openAppUpdateDialog()
            assertTrue(store.state.value.appUpdate.showUpdateDialog)
            assertFalse(store.state.value.appUpdate.installMinimized)
            assertEquals("连接重置", store.state.value.appUpdate.installError)

            // Retry, minimize, succeed -> stays visible as completed card until dismissed
            store.startAppUpdateAction()
            testScheduler.runCurrent()
            assertNull(store.state.value.appUpdate.installError)
            store.minimizeAppUpdateDialog()
            secondGate.complete(Result.success("已完成校验并下载到「下载/Lework-v0.9.18-macos-arm64.dmg」"))
            advanceUntilIdle()

            assertFalse(store.state.value.appUpdate.installing)
            assertTrue(store.state.value.appUpdate.showMinimizedProgress)
            assertNotNull(store.state.value.appUpdate.installStatusText)

            store.dismissMinimizedAppUpdateBar()
            assertFalse(store.state.value.appUpdate.showMinimizedProgress)
            assertFalse(store.state.value.appUpdate.installMinimized)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun desktopUpdateDialogCanMinimizeDuringDownloadAllowWorkspaceInteractionAndReExpand() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.appVersionOverride = "Lework Desktop v0.9.17"
        JvmPlatformTestHooks.canInstallDesktopUpdate = true
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(mode = "auto", dismissedUpdateTag = null)
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            Result.success(GitHubReleaseFetchPayload(jsonBody = sampleReleaseJson("v0.9.18")))
        }

        val midProgressGate = CompletableDeferred<Unit>()
        val finishGate = CompletableDeferred<Result<String>>()
        JvmPlatformTestHooks.onInstallDesktopUpdate = { _, fileName, _, _, onProgress ->
            onProgress(0.35f, "正在下载 $fileName (35%)…")
            midProgressGate.await()
            onProgress(0.78f, "正在下载 $fileName (78%)…")
            finishGate.await()
        }

        val fake = FakeHubTransport()
        lateinit var store: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, fake) }
            store = created
            Box(modifier = Modifier.size(width = 1280.dp, height = 820.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) {
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.hasVisibleBanner
        }

        // Open dialog and start download
        onNodeWithTag("sidebar_update_banner").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_primary_action_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_minimize_btn").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_minimize_icon_btn").assertIsDisplayed()

        // Minimize via action button -> dialog closes, floating card appears, sidebar banner hides to prevent duplication
        onNodeWithTag("app_update_minimize_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty() &&
                onAllNodesWithTag("minimized_app_update_bar").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("minimized_app_update_bar").assertIsDisplayed()
        onNodeWithText("正在更新 v0.9.18", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("35%", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(onAllNodesWithTag("sidebar_update_banner").fetchSemanticsNodes().isEmpty())

        // Workspace remains fully interactive while downloading (open Settings and verify live status)
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithTag("settings_update_dot", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("settings_tab_updates").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("settings_app_update_section").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("查看下载进度", substring = true, useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("settings_btn_open_update_dialog").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_dialog").assertIsDisplayed()

        // Minimize again via header icon button and advance progress while minimized
        onNodeWithTag("app_update_minimize_icon_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty() &&
                onAllNodesWithTag("minimized_app_update_bar").fetchSemanticsNodes().isNotEmpty()
        }
        midProgressGate.complete(Unit)
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithText("78%", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("78%", useUnmergedTree = true).assertIsDisplayed()

        // Click minimized floating card -> expands dialog again
        onNodeWithTag("minimized_app_update_bar").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_progress_box").assertIsDisplayed()

        // Minimize one more time and complete download -> floating card turns into ready state with dismiss button
        onNodeWithTag("app_update_minimize_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("minimized_app_update_bar").fetchSemanticsNodes().isNotEmpty()
        }
        finishGate.complete(Result.success("已完成校验并下载到「下载/Lework-v0.9.18-macos-arm64.dmg」"))
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("minimized_update_dismiss_btn", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("更新 v0.9.18 已就绪", substring = true, useUnmergedTree = true).assertIsDisplayed()

        onNodeWithTag("minimized_update_dismiss_btn", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("minimized_app_update_bar").fetchSemanticsNodes().isEmpty()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun mobileUpdateDialogMinimizesClosesDrawerAllowsInteractionAndSurfacesBackgroundFailure() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.platformNameOverride = "Android 15"
        JvmPlatformTestHooks.appVersionOverride = "v0.9.17 (91700)"
        JvmPlatformTestHooks.canInstallAndroidUpdate = true
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(mode = "auto", dismissedUpdateTag = null)
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            Result.success(GitHubReleaseFetchPayload(jsonBody = sampleReleaseJson("v0.9.18")))
        }

        val downloadGate = CompletableDeferred<Result<String>>()
        JvmPlatformTestHooks.onInstallAndroidUpdate = { _, fileName, _, _, onProgress ->
            onProgress(0.42f, "正在下载 $fileName (42% · 17.6 / 41.0 MB)…")
            downloadGate.await()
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
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.hasVisibleBanner
        }

        // Open mobile Settings -> open update dialog -> start download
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

        onNodeWithTag("app_update_primary_action_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_minimize_btn").fetchSemanticsNodes().isNotEmpty()
        }

        // Tap "后台下载" -> closes update dialog and drawer, shows inline minimized progress strip on workspace
        onNodeWithTag("app_update_minimize_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty() &&
                onAllNodesWithTag("minimized_app_update_bar").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("minimized_app_update_bar").assertIsDisplayed()
        onNodeWithText("42%", useUnmergedTree = true).assertIsDisplayed()

        // User can freely open the drawer while download continues and see live progress in Settings
        onNodeWithTag("topbar_btn_menu").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("drawer_btn_settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_btn_settings").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithText("下载中 42%", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("下载中 42%", substring = true, useUnmergedTree = true).assertIsDisplayed()

        // Close drawer by tapping update pill -> dialog opens -> minimize again -> fail download in background
        onNodeWithTag("drawer_update_pill", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_minimize_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isEmpty()
        }

        downloadGate.complete(Result.failure(IllegalStateException("网络中断，请稍后重试")))
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithText("更新下载失败", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("minimized_update_dismiss_btn", useUnmergedTree = true).assertIsDisplayed()

        // Tap minimized error bar -> dialog reopens with exact error intact
        onNodeWithTag("minimized_app_update_bar").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_error_box").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("网络中断，请稍后重试", substring = true).assertIsDisplayed()
    }
}
