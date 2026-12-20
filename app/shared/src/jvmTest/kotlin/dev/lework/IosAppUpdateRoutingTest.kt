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
import dev.lework.platform.AppUpdateDestinationKind
import dev.lework.platform.AppleAppStoreLookupPayload
import dev.lework.platform.GitHubReleaseFetchPayload
import dev.lework.platform.IosAppUpdateLaunchRequest
import dev.lework.platform.IosInstallChannel
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.store.APPLE_TESTFLIGHT_APP_STORE_URL
import dev.lework.store.APPLE_TESTFLIGHT_SCHEME_URL
import dev.lework.store.ConsoleStore
import dev.lework.store.SemVer
import dev.lework.store.buildIosUpdateLaunchCandidates
import dev.lework.store.isAppStoreLookupEmptyResult
import dev.lework.store.isTrustedAppleAppStoreUrl
import dev.lework.store.normalizeAppleAppId
import dev.lework.store.normalizeTrustedTestFlightUrl
import dev.lework.store.parseAppStoreLookupJson
import dev.lework.ui.ConsoleApp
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

class IosAppUpdateRoutingTest {
    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    private fun appStoreLookupJson(
        bundleId: String = "com.example.lework",
        version: String = "0.13.0",
        trackId: Long = 6741234567L,
        trackViewUrl: String = "https://apps.apple.com/cn/app/lework/id$trackId?uo=4",
        releaseNotes: String = "修复连接体验并优化响应速度。",
    ): String =
        """
        {
          "resultCount": 1,
          "results": [
            {
              "trackId": $trackId,
              "trackName": "Lework",
              "bundleId": "$bundleId",
              "version": "$version",
              "trackViewUrl": "$trackViewUrl",
              "releaseNotes": "$releaseNotes",
              "currentVersionReleaseDate": "2026-12-20T08:00:00Z"
            }
          ]
        }
        """.trimIndent()

    private fun githubReleaseJson(tag: String = "v0.13.0"): String =
        """
        {
          "tag_name": "$tag",
          "name": "Lework $tag",
          "draft": false,
          "prerelease": false,
          "html_url": "https://github.com/letrahoo/lework/releases/tag/$tag",
          "published_at": "2026-12-20T09:00:00Z",
          "body": "* feat(ios): optimize iOS update flow",
          "assets": []
        }
        """.trimIndent()

    @Test
    fun parsesAppleAppStoreLookupJsonAndValidatesTrustBoundaries() {
        val listing = parseAppStoreLookupJson(
            jsonBody = appStoreLookupJson(),
            expectedBundleId = "com.example.lework",
        )
        assertNotNull(listing)
        assertEquals("com.example.lework", listing.bundleId)
        assertEquals(SemVer(0, 13, 0), listing.version)
        assertEquals(6741234567L, listing.trackId)
        assertEquals("https://apps.apple.com/cn/app/lework/id6741234567?uo=4", listing.storeUrl)
        assertEquals("修复连接体验并优化响应速度。", listing.releaseNotes)

        // Mismatched bundleId is ignored
        assertNull(
            parseAppStoreLookupJson(
                jsonBody = appStoreLookupJson(bundleId = "com.other.app"),
                expectedBundleId = "com.example.lework",
            ),
        )

        // Empty result is detected explicitly
        val emptyJson = """{"resultCount": 0, "results": []}"""
        assertTrue(isAppStoreLookupEmptyResult(emptyJson))
        assertNull(parseAppStoreLookupJson(emptyJson, expectedBundleId = "com.example.lework"))

        // Untrusted store URL falls back to canonical Apple App Store URL using trackId
        val fallbackStore = parseAppStoreLookupJson(
            jsonBody = appStoreLookupJson(trackViewUrl = "https://evil.example/app/id6741234567"),
            expectedBundleId = "com.example.lework",
        )
        assertNotNull(fallbackStore)
        assertEquals("https://apps.apple.com/app/id6741234567", fallbackStore.storeUrl)

        assertTrue(isTrustedAppleAppStoreUrl("https://apps.apple.com/cn/app/lework/id6741234567"))
        assertFalse(isTrustedAppleAppStoreUrl("https://apps.apple.com@evil.example/id6741234567"))
        assertFalse(isTrustedAppleAppStoreUrl("http://apps.apple.com/app/id6741234567"))
        assertFalse(isTrustedAppleAppStoreUrl("$(LEWORK_IOS_APP_STORE_ID)"))

        assertEquals("6741234567", normalizeAppleAppId("6741234567"))
        assertEquals("6741234567", normalizeAppleAppId("id6741234567"))
        assertNull(normalizeAppleAppId("$(LEWORK_IOS_APP_STORE_ID)"))
        assertNull(normalizeAppleAppId("abc123"))

        assertEquals(
            "https://testflight.apple.com/join/AbCd1234",
            normalizeTrustedTestFlightUrl("https://testflight.apple.com/join/AbCd1234"),
        )
        assertEquals(
            "itms-beta://testflight.apple.com/v1/app/6741234567",
            normalizeTrustedTestFlightUrl("itms-beta://testflight.apple.com/v1/app/6741234567"),
        )
        assertNull(normalizeTrustedTestFlightUrl("https://evil.example/join/AbCd1234"))
        assertNull(normalizeTrustedTestFlightUrl("$(LEWORK_IOS_TESTFLIGHT_URL)"))
    }

    @Test
    fun buildsLaunchCandidatesForAppStoreAndTestFlightAppPages() {
        // 1. App Store destination opens App Store app page
        assertEquals(
            listOf("https://apps.apple.com/cn/app/lework/id6741234567?uo=4"),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(
                    destination = AppUpdateDestinationKind.APPLE_APP_STORE,
                    appStoreUrl = "https://apps.apple.com/cn/app/lework/id6741234567?uo=4",
                    appleAppId = "6741234567",
                ),
                testFlightAppInstalled = true,
            ),
        )

        // 2. TestFlight Public Link (Universal Link) takes priority for app page
        assertEquals(
            listOf(
                "https://testflight.apple.com/join/AbCd1234",
                APPLE_TESTFLIGHT_SCHEME_URL,
            ),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(
                    destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    testFlightUrl = "https://testflight.apple.com/join/AbCd1234",
                    appleAppId = "6741234567",
                ),
                testFlightAppInstalled = true,
            ),
        )
        assertEquals(
            listOf("https://testflight.apple.com/join/AbCd1234"),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(
                    destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    testFlightUrl = "https://testflight.apple.com/join/AbCd1234",
                ),
                testFlightAppInstalled = false,
            ),
        )

        // 3. No public link, numeric Apple App ID deep-links into TestFlight app page with fallback
        assertEquals(
            listOf(
                "itms-beta://testflight.apple.com/v1/app/6741234567",
                "itms-beta://beta.itunes.apple.com/v1/app/6741234567",
                APPLE_TESTFLIGHT_SCHEME_URL,
            ),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(
                    destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    appleAppId = "6741234567",
                ),
                testFlightAppInstalled = true,
            ),
        )
        assertEquals(
            listOf(APPLE_TESTFLIGHT_APP_STORE_URL),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(
                    destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT,
                    appleAppId = "6741234567",
                ),
                testFlightAppInstalled = false,
            ),
        )

        // 4. Neither public link nor Apple App ID -> TestFlight home or TestFlight on App Store
        assertEquals(
            listOf(APPLE_TESTFLIGHT_SCHEME_URL),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT),
                testFlightAppInstalled = true,
            ),
        )
        assertEquals(
            listOf(APPLE_TESTFLIGHT_APP_STORE_URL),
            buildIosUpdateLaunchCandidates(
                request = IosAppUpdateLaunchRequest(destination = AppUpdateDestinationKind.APPLE_TESTFLIGHT),
                testFlightAppInstalled = false,
            ),
        )
    }

    @Test
    fun storeUsesAppStoreDirectlyWhenNewerStoreVersionExistsEvenWithoutGitHub() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
            JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
            var githubCalls = 0
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                githubCalls++
                Result.failure(IllegalStateException("GitHub unreachable"))
            }
            JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
                Result.success(
                    AppleAppStoreLookupPayload(
                        supported = true,
                        bundleId = "com.example.lework",
                        countryCode = "cn",
                        jsonBody = appStoreLookupJson(version = "0.13.0"),
                        installChannel = IosInstallChannel.TESTFLIGHT,
                    ),
                )
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            assertEquals(0, githubCalls)
            assertTrue(store.state.value.appUpdate.hasUpdate)
            val release = store.state.value.appUpdate.latestRelease
            assertNotNull(release)
            assertEquals("v0.13.0", release.tagName)
            assertEquals(AppUpdateDestinationKind.APPLE_APP_STORE, release.destinationKind)
            assertEquals("https://apps.apple.com/cn/app/lework/id6741234567?uo=4", release.appStoreUrl)
            assertEquals(true, release.appStoreListed)

            store.startAppUpdateAction()
            assertEquals(1, JvmPlatformTestHooks.iosUpdateLaunchRequests.size)
            assertEquals(
                AppUpdateDestinationKind.APPLE_APP_STORE,
                JvmPlatformTestHooks.iosUpdateLaunchRequests.single().destination,
            )
            assertEquals(
                "https://apps.apple.com/cn/app/lework/id6741234567?uo=4",
                JvmPlatformTestHooks.iosUpdateLaunchRequests.single().appStoreUrl,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun storeRoutesToTestFlightAppPageWhenAppIsNotOnAppStore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
            JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
            JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
                Result.success(
                    AppleAppStoreLookupPayload(
                        supported = true,
                        bundleId = "com.example.lework",
                        countryCode = "cn",
                        jsonBody = """{"resultCount": 0, "results": []}""",
                        testFlightUrl = "https://testflight.apple.com/join/AbCd1234",
                        appleAppId = "6741234567",
                        installChannel = IosInstallChannel.TESTFLIGHT,
                    ),
                )
            }
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(GitHubReleaseFetchPayload(jsonBody = githubReleaseJson("v0.13.0")))
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            assertTrue(store.state.value.appUpdate.hasUpdate)
            val release = store.state.value.appUpdate.latestRelease
            assertNotNull(release)
            assertEquals("v0.13.0", release.tagName)
            assertEquals(AppUpdateDestinationKind.APPLE_TESTFLIGHT, release.destinationKind)
            assertEquals(false, release.appStoreListed)
            assertEquals("https://testflight.apple.com/join/AbCd1234", release.testFlightUrl)
            assertEquals("6741234567", release.appleAppId)

            store.startAppUpdateAction()
            assertEquals(1, JvmPlatformTestHooks.iosUpdateLaunchRequests.size)
            val launched = JvmPlatformTestHooks.iosUpdateLaunchRequests.single()
            assertEquals(AppUpdateDestinationKind.APPLE_TESTFLIGHT, launched.destination)
            assertEquals("https://testflight.apple.com/join/AbCd1234", launched.testFlightUrl)
            assertEquals("6741234567", launched.appleAppId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun storeKeepsAppStoreInstalledBuildsStrictlyOnAppStoreChannel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
            JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
            var githubCalls = 0
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                githubCalls++
                Result.success(GitHubReleaseFetchPayload(jsonBody = githubReleaseJson("v0.13.0")))
            }
            JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
                Result.success(
                    AppleAppStoreLookupPayload(
                        supported = true,
                        bundleId = "com.example.lework",
                        countryCode = "cn",
                        jsonBody = appStoreLookupJson(version = "0.12.17"),
                        installChannel = IosInstallChannel.APP_STORE,
                    ),
                )
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            assertEquals(0, githubCalls)
            assertFalse(store.state.value.appUpdate.hasUpdate)
            assertNull(store.state.value.appUpdate.checkError)
            assertEquals(
                AppUpdateDestinationKind.APPLE_APP_STORE,
                store.state.value.appUpdate.latestRelease?.destinationKind,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun storeRoutesTestFlightBuildToTestFlightWhenAppStoreLagsBehindGitHub() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
            JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
            JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
                Result.success(
                    AppleAppStoreLookupPayload(
                        supported = true,
                        bundleId = "com.example.lework",
                        countryCode = "cn",
                        jsonBody = appStoreLookupJson(version = "0.12.10", trackId = 6741234567L),
                        installChannel = IosInstallChannel.TESTFLIGHT,
                    ),
                )
            }
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(GitHubReleaseFetchPayload(jsonBody = githubReleaseJson("v0.12.18")))
            }

            val store = ConsoleStore(scope, FakeHubTransport())
            store.checkForAppUpdates(manual = true)
            advanceUntilIdle()

            assertTrue(store.state.value.appUpdate.hasUpdate)
            val release = store.state.value.appUpdate.latestRelease
            assertNotNull(release)
            assertEquals(AppUpdateDestinationKind.APPLE_TESTFLIGHT, release.destinationKind)
            assertEquals(true, release.appStoreListed)
            assertEquals("6741234567", release.appleAppId)
        } finally {
            scope.cancel()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun iosDialogShowsTestFlightActionAndHintWhenAppStoreNotListed() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
        JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
        JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
            Result.success(
                AppleAppStoreLookupPayload(
                    supported = true,
                    bundleId = "com.example.lework",
                    countryCode = "cn",
                    jsonBody = """{"resultCount": 0, "results": []}""",
                    testFlightUrl = "https://testflight.apple.com/join/AbCd1234",
                    appleAppId = "6741234567",
                    installChannel = IosInstallChannel.TESTFLIGHT,
                ),
            )
        }
        JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
            Result.success(GitHubReleaseFetchPayload(jsonBody = githubReleaseJson("v0.13.0")))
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

        store.openAppUpdateDialog()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }

        onNodeWithText("前往 TestFlight 更新").assertIsDisplayed()
        onNodeWithTag("app_update_ios_channel_hint").assertIsDisplayed()
        onNodeWithTag("app_update_open_release_page_btn").assertIsDisplayed()

        onNodeWithTag("app_update_primary_action_btn").performClick()
        assertEquals(1, JvmPlatformTestHooks.iosUpdateLaunchRequests.size)
        assertEquals(
            AppUpdateDestinationKind.APPLE_TESTFLIGHT,
            JvmPlatformTestHooks.iosUpdateLaunchRequests.single().destination,
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun iosDialogShowsAppStoreActionAndHidesGitHubReleaseButtonWhenListedOnAppStore() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.platformNameOverride = "iOS 18.2"
        JvmPlatformTestHooks.appVersionOverride = "v0.12.17 (202612201000)"
        JvmPlatformTestHooks.onFetchAppleAppStoreLookup = {
            Result.success(
                AppleAppStoreLookupPayload(
                    supported = true,
                    bundleId = "com.example.lework",
                    countryCode = "cn",
                    jsonBody = appStoreLookupJson(version = "0.13.0"),
                    installChannel = IosInstallChannel.APP_STORE,
                ),
            )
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

        store.openAppUpdateDialog()
        waitUntil(timeoutMillis = 3_000L) {
            onAllNodesWithTag("app_update_dialog").fetchSemanticsNodes().isNotEmpty()
        }

        onNodeWithText("前往 App Store 更新").assertIsDisplayed()
        assertTrue(onAllNodesWithTag("app_update_ios_channel_hint").fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodesWithTag("app_update_open_release_page_btn").fetchSemanticsNodes().isEmpty())

        onNodeWithTag("app_update_primary_action_btn").performClick()
        assertEquals(1, JvmPlatformTestHooks.iosUpdateLaunchRequests.size)
        assertEquals(
            AppUpdateDestinationKind.APPLE_APP_STORE,
            JvmPlatformTestHooks.iosUpdateLaunchRequests.single().destination,
        )
    }
}
