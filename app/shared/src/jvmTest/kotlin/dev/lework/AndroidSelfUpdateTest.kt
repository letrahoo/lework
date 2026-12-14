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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.GitHubReleaseFetchPayload
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.SavedSessionPrefs
import dev.lework.store.AppReleaseInfo
import dev.lework.store.AppUpdateState
import dev.lework.store.ConsoleStore
import dev.lework.store.ReleaseAssetInfo
import dev.lework.store.SemVer
import dev.lework.ui.AppUpdateDialog
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CancellationException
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

class AndroidSelfUpdateTest {
    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    private fun sampleAndroidReleaseJson(
        tag: String = "v0.9.3",
        apkName: String = "lework-$tag-android-release.apk",
        apkSha: String = "sha256:45fb1eae74494488241af714fb2dfa4e4dede3f081f71aea4a23a8afcba601ff",
        apkSizeBytes: Long = 41L * 1024L * 1024L,
    ): String =
        """
        {
          "tag_name": "$tag",
          "name": "Lework $tag",
          "draft": false,
          "prerelease": false,
          "html_url": "https://github.com/letrahoo/lework/releases/tag/$tag",
          "published_at": "2026-11-28T04:10:00Z",
          "body": "## What's Changed\n* feat(android): in-app APK self-update with SHA-256 verification",
          "assets": [
            {
              "name": "Lework-$tag-macos-arm64.dmg",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/Lework-$tag-macos-arm64.dmg",
              "size": 115715693
            },
            {
              "name": "$apkName",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/$apkName",
              "size": $apkSizeBytes,
              "digest": "$apkSha"
            },
            {
              "name": "SHA256SUMS.txt",
              "browser_download_url": "https://github.com/letrahoo/lework/releases/download/$tag/SHA256SUMS.txt",
              "size": 196
            }
          ]
        }
        """.trimIndent()

    @Test
    fun storeAndroidInAppUpdateDownloadsVerifiesReportsProgressAndFallsBackWhenUnsupported() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            JvmPlatformTestHooks.platformNameOverride = "Android 15"
            JvmPlatformTestHooks.appVersionOverride = "v0.9.2 (90200)"
            JvmPlatformTestHooks.canInstallAndroidUpdate = true
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(GitHubReleaseFetchPayload(jsonBody = sampleAndroidReleaseJson("v0.9.3")))
            }

            var receivedUrl: String? = null
            var receivedFile: String? = null
            var receivedSha: String? = null
            var receivedChecksumsUrl: String? = null
            JvmPlatformTestHooks.onInstallAndroidUpdate = { url, fileName, sha, checksumsUrl, onProgress ->
                receivedUrl = url
                receivedFile = fileName
                receivedSha = sha
                receivedChecksumsUrl = checksumsUrl
                onProgress(0.42f, "正在下载 $fileName (42% · 17.2 / 41.0 MB)…")
                Result.success("已校验安装包并打开系统安装界面，请点击「更新」完成升级")
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            assertTrue(store.state.value.appUpdate.hasUpdate)
            store.startAppUpdateAction()
            advanceUntilIdle()

            assertEquals(
                "https://github.com/letrahoo/lework/releases/download/v0.9.3/lework-v0.9.3-android-release.apk",
                receivedUrl,
            )
            assertEquals("lework-v0.9.3-android-release.apk", receivedFile)
            assertEquals("45fb1eae74494488241af714fb2dfa4e4dede3f081f71aea4a23a8afcba601ff", receivedSha)
            assertEquals(
                "https://github.com/letrahoo/lework/releases/download/v0.9.3/SHA256SUMS.txt",
                receivedChecksumsUrl,
            )
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
            assertFalse(store.state.value.appUpdate.installing)
            assertEquals(1f, store.state.value.appUpdate.installProgressFraction)
            assertEquals(
                "已校验安装包并打开系统安装界面，请点击「更新」完成升级",
                store.state.value.appUpdate.installStatusText,
            )
            assertNull(store.state.value.appUpdate.installError)

            // Failure surfaces actionable inline error without opening browser
            JvmPlatformTestHooks.onInstallAndroidUpdate = { _, _, _, _, _ ->
                Result.failure(IllegalStateException("尚未开启「允许安装未知应用」权限"))
            }
            store.startAppUpdateAction()
            advanceUntilIdle()
            assertFalse(store.state.value.appUpdate.installing)
            val err = assertNotNull(store.state.value.appUpdate.installError)
            assertTrue(err.contains("允许安装未知应用"))
            assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())

            // When in-app installer is unavailable, falls back to external APK URL
            JvmPlatformTestHooks.canInstallAndroidUpdate = false
            store.startAppUpdateAction()
            assertTrue(
                JvmPlatformTestHooks.openedUrls.contains(
                    "https://github.com/letrahoo/lework/releases/download/v0.9.3/lework-v0.9.3-android-release.apk",
                ),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun storeCancelAppUpdateInstallAbortsInFlightAndroidDownloadAndAllowsRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            JvmPlatformTestHooks.platformNameOverride = "Android 15"
            JvmPlatformTestHooks.appVersionOverride = "v0.9.2 (90200)"
            JvmPlatformTestHooks.canInstallAndroidUpdate = true
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(GitHubReleaseFetchPayload(jsonBody = sampleAndroidReleaseJson("v0.9.3")))
            }

            val gate = CompletableDeferred<Unit>()
            var cancelled = false
            var attempt = 0
            JvmPlatformTestHooks.onInstallAndroidUpdate = { _, fileName, _, _, onProgress ->
                attempt++
                if (attempt == 1) {
                    onProgress(0.25f, "正在下载 $fileName (25%)…")
                    try {
                        gate.await()
                        Result.success("unexpected")
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    }
                } else {
                    Result.success("已校验安装包并打开系统安装界面")
                }
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            store.startAppUpdateAction()
            testScheduler.runCurrent()
            assertTrue(store.state.value.appUpdate.installing)

            store.cancelAppUpdateInstall()
            advanceUntilIdle()
            assertTrue(cancelled)
            assertFalse(store.state.value.appUpdate.installing)
            assertEquals("已取消下载更新", store.state.value.appUpdate.installStatusText)
            assertNull(store.state.value.appUpdate.installError)

            // Retry works immediately after cancel
            store.startAppUpdateAction()
            advanceUntilIdle()
            assertEquals(2, attempt)
            assertFalse(store.state.value.appUpdate.installing)
            assertEquals("已校验安装包并打开系统安装界面", store.state.value.appUpdate.installStatusText)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun mobileAndroidFlowShowsTopBarUpdateDotSupportsInAppInstallCancelAndDismissal() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.platformNameOverride = "Android 15"
        JvmPlatformTestHooks.appVersionOverride = "v0.9.2 (90200)"
        JvmPlatformTestHooks.canInstallAndroidUpdate = true
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(mode = "auto", dismissedUpdateTag = null)
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            Result.success(GitHubReleaseFetchPayload(jsonBody = sampleAndroidReleaseJson("v0.9.3")))
        }

        val firstAttemptGate = CompletableDeferred<Unit>()
        var attempts = 0
        JvmPlatformTestHooks.onInstallAndroidUpdate = { _, fileName, _, _, onProgress ->
            attempts++
            if (attempts == 1) {
                onProgress(0.35f, "正在下载 $fileName (35% · 14.3 / 41.0 MB)…")
                firstAttemptGate.await()
                Result.success("unreachable")
            } else {
                onProgress(1f, "校验通过，正在打开系统安装界面…")
                Result.success("已校验安装包并打开系统安装界面，请点击「更新」完成升级")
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
            store.state.value.hasEnteredWorkspace && store.state.value.appUpdate.hasVisibleBanner
        }

        // TopBar menu icon displays subtle non-intrusive green update indicator
        onNodeWithTag("topbar_update_badge_dot", useUnmergedTree = true).assertIsDisplayed()

        // Open drawer -> click update pill -> update dialog opens with direct-install CTA & package size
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
        onNodeWithText("41.0 MB", substring = true).assertIsDisplayed()
        onNodeWithText("下载并安装更新", substring = true).assertIsDisplayed()

        // Tap primary button -> starts in-app download & exposes cancel button
        onNodeWithTag("app_update_primary_action_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_cancel_install_btn").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("app_update_progress_box").assertIsDisplayed()
        onNodeWithTag("app_update_cancel_install_btn").performClick()

        waitUntil(timeoutMillis = 3_000L) { !store.state.value.appUpdate.installing }
        onNodeWithText("已取消下载更新", substring = true).assertIsDisplayed()

        // Retry completes in-app install without opening external browser
        onNodeWithTag("app_update_primary_action_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            attempts == 2 && !store.state.value.appUpdate.installing
        }
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
        onNodeWithText("已校验安装包并打开系统安装界面", substring = true).assertIsDisplayed()

        // Dismiss version -> closes dialog and clears TopBar dot
        onNodeWithTag("app_update_dismiss_version_btn").performClick()
        waitUntil(timeoutMillis = 3_000L) {
            !store.state.value.appUpdate.showUpdateDialog && !store.state.value.appUpdate.hasVisibleBanner
        }
        assertTrue(onAllNodesWithTag("topbar_update_badge_dot", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun narrowAndroidUpdateDialogStacksPrimaryActionFullWidthWithoutVerticalWrapping() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.platformNameOverride = "Android 15"
        JvmPlatformTestHooks.canInstallAndroidUpdate = false

        val release = AppReleaseInfo(
            tagName = "v0.9.3",
            version = SemVer(0, 9, 3),
            title = "Lework v0.9.3",
            htmlUrl = "https://github.com/letrahoo/lework/releases/tag/v0.9.3",
            publishedAt = "2026-11-28T05:06:45Z",
            releaseNotes = """
                ### Build Artifacts (`v0.9.3`)

                | Platform | Artifact | Version Metadata |
                | --- | --- | --- |
                | **macOS Desktop (Apple Silicon)** | `Lework-v0.9.3-macos-arm64.dmg` | App `v0.9.3` (DMG bundle `1.9.3`) |
                | **Android** | `` | `versionName=0.9.3`, `versionCode=90300` |
                | **Checksums** | `SHA256SUMS.txt` | SHA-256 verification digests |
            """.trimIndent(),
            androidApkAsset = ReleaseAssetInfo(
                name = "lework-v0.9.3-android-release.apk",
                downloadUrl = "https://github.com/letrahoo/lework/releases/download/v0.9.3/lework-v0.9.3-android-release.apk",
                sizeBytes = 19_598_657L,
            ),
        )
        val updateState = AppUpdateState(
            currentVersion = "v0.9.0",
            latestRelease = release,
            hasUpdate = true,
            showUpdateDialog = true,
        )

        setContent {
            Box(modifier = Modifier.size(width = 360.dp, height = 780.dp)) {
                AppUpdateDialog(
                    updateState = updateState,
                    onCheckAgain = {},
                    onStartUpdate = {},
                    onCancelInstall = {},
                    onOpenReleasePage = {},
                    onDismissVersion = {},
                    onClose = {},
                )
            }
        }
        waitForIdle()

        val primaryBounds = onNodeWithTag("app_update_primary_action_btn").fetchSemanticsNode().boundsInRoot
        val dismissBounds = onNodeWithTag("app_update_dismiss_version_btn").fetchSemanticsNode().boundsInRoot
        val releasePageBounds = onNodeWithTag("app_update_open_release_page_btn").fetchSemanticsNode().boundsInRoot

        // Primary CTA must stay horizontal and wide rather than collapsing into a tall vertical pill
        assertTrue(
            primaryBounds.width > primaryBounds.height * 3f,
            "Expected wide horizontal primary CTA, got bounds=$primaryBounds",
        )
        assertTrue(
            primaryBounds.height <= 64f,
            "Expected single-line primary CTA height, got bounds=$primaryBounds",
        )
        // Secondary links sit on a separate row cleanly below the primary button without colliding
        assertTrue(
            primaryBounds.bottom <= dismissBounds.top + 1f && primaryBounds.bottom <= releasePageBounds.top + 1f,
            "Expected primary CTA above secondary actions: primary=$primaryBounds, dismiss=$dismissBounds, release=$releasePageBounds",
        )
        assertTrue(
            dismissBounds.right <= releasePageBounds.left + 1f,
            "Expected secondary buttons not to overlap: dismiss=$dismissBounds, release=$releasePageBounds",
        )
        // Release notes table keeps all 3 columns intact even with empty `` cell
        onNodeWithTag("md_table_cell_2_0", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("md_table_cell_2_1", useUnmergedTree = true).assertExists()
        onNodeWithTag("md_table_cell_2_2", useUnmergedTree = true).assertExists()
    }
}
