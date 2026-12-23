package dev.lework.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.ClipEntry
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skia.Image as SkiaImage

/**
 * Controllable JVM host platform hooks used by headless unit & Compose UI stress tests.
 */
object JvmPlatformTestHooks {
    private val _foreground = MutableStateFlow(true)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    private val _clipboardFocusEpoch = MutableStateFlow(0L)
    val clipboardFocusEpoch: StateFlow<Long> = _clipboardFocusEpoch.asStateFlow()

    private val _networkEpoch = MutableStateFlow(0L)
    val networkEpoch: StateFlow<Long> = _networkEpoch.asStateFlow()

    private val _bonjourUrls = MutableStateFlow<List<String>>(emptyList())
    val bonjourUrls: StateFlow<List<String>> = _bonjourUrls.asStateFlow()

    private val _incomingPairingUri = MutableStateFlow<String?>(null)
    val incomingPairingUri: StateFlow<String?> = _incomingPairingUri.asStateFlow()

    var candidateUrls: List<String> = listOf("https://127.0.0.1:64450")
    var lastGoodUrl: String? = null
    var savedRelayUrls: List<String> = emptyList()
    var savedToken: String? = "test-feishu-token"
    var savedUserName: String? = "Owner"
    var savedPrefs: SavedSessionPrefs = SavedSessionPrefs(mode = "auto")
    var pinnedFingerprints: Set<String> = emptySet()
    var bonjourStartedCount: Int = 0
    var clipboardText: String = ""
    var clipboardHtml: String? = null
    var clipboardWriteSucceeds: Boolean = true
    var clipboardChangeCount: Long = 0L
    var lastAppWrittenClipboardChangeCount: Long? = null
    var clipboardChangeTokenOverride: String? = null
    var clipboardHasTextOverride: Boolean? = null
    var clipboardReadableNow: Boolean = true
    var clipboardReadCount: Int = 0
    val openedUrls = mutableListOf<String>()
    val openedLocalFiles = mutableListOf<String>()
    var canOpenLocalFiles: Boolean = false
    var installedExternalApps: List<ExternalAppOption> = emptyList()
    val openedExternalAppRequests = mutableListOf<Triple<String, String, Int?>>()
    var canOpenExternalAppPaths: Boolean = true
    var openExternalAppSucceeds: Boolean = true
    val remoteTunnelBaseUrls = mutableSetOf<String>()
    var localDirectoryPickSupported: Boolean = true
    var nextPickedLocalDirectory: String? = null
    var localDirectoryPickCallCount: Int = 0

    var tsnetAvailable: Boolean = false
    var tsnetEnabled: Boolean = false
    var tsnetControlUrl: String? = null
    var tsnetStatus: MobileTsnetStatus = MobileTsnetStatus()
    var tsnetForwardersByIp: MutableMap<String, String> = mutableMapOf()
    var qrScanSupported: Boolean = false
    var nextScannedQrResult: String? = null
    var pairedHosts: List<PairedHost> = emptyList()
    var activeHostId: String? = null
    val hostTokens = mutableMapOf<String, String>()
    internal val mobileOAuthSessions = mutableMapOf<String, String>()
    var imagePickSupported: Boolean = true
    var filePickSupported: Boolean = true
    var cameraCaptureSupported: Boolean = true
    var nextPickedImage: PickedImagePayload? = null
    var nextPickedImages: List<PickedImagePayload> = emptyList()
    var nextPickedFiles: List<PickedFilePayload> = emptyList()
    var nextFilePickOutcome: FilePickOutcome? = null
    var nextClipboardImages: List<PickedImagePayload> = emptyList()
    var lastImagePickSource: ImagePickSource? = null
    var filePickCallCount: Int = 0
    var signingExpiryHours: Int? = null
    var keyboardDismissCount: Int = 0
    var simulateDesktopLayout: Boolean = false
    var devPreviewMode: Boolean = false
    var sshConnectSupported: Boolean = false
    var sshConfigHosts: List<String> = emptyList()
    var nextSshPairingResult: Result<String> = Result.failure(IllegalStateException("No mock SSH pairing configured"))
    var globalCliStatus: GlobalCliInstallStatus = GlobalCliInstallStatus(supported = false)
    var onInstallGlobalCli: (() -> Result<GlobalCliInstallStatus>)? = null
    var onUninstallGlobalCli: (() -> Result<GlobalCliInstallStatus>)? = null
    val runtimeLogs = mutableListOf<String>()
    var fakeRuntimeLogPath: String? = null
    var appVersionOverride: String? = null
    var platformNameOverride: String? = null
    var localTimezoneOverride: String? = null
    var clientDiagnosticsOverride: ClientDiagnosticInfo? = null
    var onFetchLatestRelease: (suspend (apiUrl: String, fallbackWebUrl: String) -> Result<GitHubReleaseFetchPayload>)? = null
    var onFetchAppleAppStoreLookup: (suspend () -> Result<AppleAppStoreLookupPayload>)? = null
    var onOpenIosAppUpdateDestination: ((IosAppUpdateLaunchRequest) -> Boolean)? = null
    val iosUpdateLaunchRequests = mutableListOf<IosAppUpdateLaunchRequest>()
    var canInstallDesktopUpdate: Boolean = false
    var onInstallDesktopUpdate: (
        suspend (
            downloadUrl: String,
            expectedFileName: String,
            expectedSha256: String?,
            checksumsUrl: String?,
            onProgress: (Float?, String) -> Unit,
        ) -> Result<String>
    )? = null
    var canInstallAndroidUpdate: Boolean = false
    var onInstallAndroidUpdate: (
        suspend (
            downloadUrl: String,
            expectedFileName: String,
            expectedSha256: String?,
            checksumsUrl: String?,
            onProgress: (Float?, String) -> Unit,
        ) -> Result<String>
    )? = null
    var nextBiometricResult: Boolean = true
    val biometricAuthRequests = mutableListOf<String>()
    var inAppPortalBrowserSupported: Boolean = false
    val openedInAppPortals = mutableListOf<InAppPortalRequest>()
    var nextInAppPortalLaunchSucceeds: Boolean = true
    var nextInAppPortalError: String? = null
    var localNotificationsSupported: Boolean = true
    var localNotificationLabel: String = "macOS 系统通知"
    var localNotificationPermission: LocalNotificationPermission = LocalNotificationPermission.GRANTED
    var nextRequestedNotificationPermission: LocalNotificationPermission? = null
    var nextLocalNotificationResult: LocalNotificationDeliveryResult =
        LocalNotificationDeliveryResult(delivered = true, detail = "测试通知已送达")
    val deliveredLocalNotifications = mutableListOf<LocalNotificationRequest>()

    fun recordRuntimeLog(line: String) {
        synchronized(runtimeLogs) {
            if (runtimeLogs.size >= 500) {
                runtimeLogs.removeAt(0)
            }
            runtimeLogs.add(line)
        }
    }

    fun snapshotRuntimeLogs(): List<String> = synchronized(runtimeLogs) { runtimeLogs.toList() }

    fun setForeground(isForeground: Boolean) {
        val prev = _foreground.value
        _foreground.value = isForeground
        if (!prev && isForeground) {
            _clipboardFocusEpoch.value = _clipboardFocusEpoch.value + 1L
        }
    }

    fun bumpClipboardFocusEpoch() {
        _clipboardFocusEpoch.value = _clipboardFocusEpoch.value + 1L
    }

    fun setExternalClipboardText(text: String) {
        clipboardText = text
        clipboardHtml = null
        clipboardChangeCount += 1L
    }

    fun bumpNetworkEpoch() {
        _networkEpoch.value = _networkEpoch.value + 1L
    }

    fun setBonjourUrls(urls: List<String>) {
        _bonjourUrls.value = urls
    }

    fun emitIncomingPairingUri(uri: String?) {
        _incomingPairingUri.value = uri
    }

    fun reset() {
        _foreground.value = true
        _clipboardFocusEpoch.value = 0L
        _networkEpoch.value = 0L
        _bonjourUrls.value = emptyList()
        _incomingPairingUri.value = null
        candidateUrls = listOf("https://127.0.0.1:64450")
        lastGoodUrl = null
        savedRelayUrls = emptyList()
        savedToken = "test-feishu-token"
        savedUserName = "Owner"
        savedPrefs = SavedSessionPrefs(mode = "auto")
        pinnedFingerprints = emptySet()
        bonjourStartedCount = 0
        clipboardText = ""
        clipboardHtml = null
        clipboardWriteSucceeds = true
        clipboardChangeCount = 0L
        lastAppWrittenClipboardChangeCount = null
        clipboardChangeTokenOverride = null
        clipboardHasTextOverride = null
        clipboardReadableNow = true
        clipboardReadCount = 0
        openedUrls.clear()
        openedLocalFiles.clear()
        canOpenLocalFiles = false
        installedExternalApps = emptyList()
        openedExternalAppRequests.clear()
        canOpenExternalAppPaths = true
        openExternalAppSucceeds = true
        remoteTunnelBaseUrls.clear()
        localDirectoryPickSupported = true
        nextPickedLocalDirectory = null
        localDirectoryPickCallCount = 0
        tsnetAvailable = false
        tsnetEnabled = false
        tsnetControlUrl = null
        tsnetStatus = MobileTsnetStatus()
        tsnetForwardersByIp.clear()
        qrScanSupported = false
        nextScannedQrResult = null
        pairedHosts = emptyList()
        activeHostId = null
        hostTokens.clear()
        mobileOAuthSessions.clear()
        imagePickSupported = true
        filePickSupported = true
        cameraCaptureSupported = true
        nextPickedImage = null
        nextPickedImages = emptyList()
        nextPickedFiles = emptyList()
        nextFilePickOutcome = null
        nextClipboardImages = emptyList()
        lastImagePickSource = null
        filePickCallCount = 0
        signingExpiryHours = null
        keyboardDismissCount = 0
        simulateDesktopLayout = false
        devPreviewMode = false
        sshConnectSupported = false
        sshConfigHosts = emptyList()
        nextSshPairingResult = Result.failure(IllegalStateException("No mock SSH pairing configured"))
        globalCliStatus = GlobalCliInstallStatus(supported = false)
        onInstallGlobalCli = null
        onUninstallGlobalCli = null
        synchronized(runtimeLogs) { runtimeLogs.clear() }
        fakeRuntimeLogPath = null
        appVersionOverride = null
        platformNameOverride = null
        localTimezoneOverride = null
        clientDiagnosticsOverride = null
        onFetchLatestRelease = null
        onFetchAppleAppStoreLookup = null
        onOpenIosAppUpdateDestination = null
        iosUpdateLaunchRequests.clear()
        canInstallDesktopUpdate = false
        onInstallDesktopUpdate = null
        canInstallAndroidUpdate = false
        onInstallAndroidUpdate = null
        nextBiometricResult = true
        biometricAuthRequests.clear()
        inAppPortalBrowserSupported = false
        openedInAppPortals.clear()
        nextInAppPortalLaunchSucceeds = true
        nextInAppPortalError = null
        localNotificationsSupported = true
        localNotificationLabel = "macOS 系统通知"
        localNotificationPermission = LocalNotificationPermission.GRANTED
        nextRequestedNotificationPermission = null
        nextLocalNotificationResult = LocalNotificationDeliveryResult(delivered = true, detail = "测试通知已送达")
        synchronized(deliveredLocalNotifications) { deliveredLocalNotifications.clear() }
    }
}

actual fun platformName(): String =
    if (JvmDesktopRuntime.isEnabled) {
        "macOS Desktop"
    } else {
        JvmPlatformTestHooks.platformNameOverride?.trim()?.takeIf { it.isNotEmpty() } ?: "JVM-Test"
    }

actual fun isDesktopPlatform(): Boolean =
    JvmDesktopRuntime.isEnabled || JvmPlatformTestHooks.simulateDesktopLayout

actual fun isDevPreviewBuild(): Boolean =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.isDevPreviewMode else JvmPlatformTestHooks.devPreviewMode

actual fun appVersionLabel(): String {
    if (!JvmDesktopRuntime.isEnabled) {
        return JvmPlatformTestHooks.appVersionOverride?.trim()?.takeIf { it.isNotEmpty() } ?: "v0.5.0 (test)"
    }
    val ver = System.getProperty("lework.app.version")?.trim()?.takeIf { it.isNotEmpty() } ?: "0.7.0"
    return "Lework Desktop v$ver"
}

actual fun inspectClientDiagnostics(): ClientDiagnosticInfo {
    if (!JvmDesktopRuntime.isEnabled) {
        return JvmPlatformTestHooks.clientDiagnosticsOverride ?: ClientDiagnosticInfo(
            appVersion = appVersionLabel(),
            buildChannel = if (JvmPlatformTestHooks.devPreviewMode) "dev" else "local",
            platform = platformName(),
            osDetail = "JVM Test",
            signingSummary = "测试环境（未签名）",
        )
    }
    return JvmDesktopRuntime.inspectClientDiagnostics()
}

actual fun epochMillis(): Long = System.currentTimeMillis()

actual fun localDateTimeParts(epochMs: Long): LocalDateTimeParts {
    val zone = if (!JvmDesktopRuntime.isEnabled) {
        JvmPlatformTestHooks.localTimezoneOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { tz ->
            runCatching { java.time.ZoneId.of(tz) }.getOrNull()
        } ?: java.time.ZoneId.systemDefault()
    } else {
        java.time.ZoneId.systemDefault()
    }
    val zdt = java.time.Instant.ofEpochMilli(epochMs).atZone(zone)
    return LocalDateTimeParts(
        year = zdt.year,
        month = zdt.monthValue,
        day = zdt.dayOfMonth,
        hour = zdt.hour,
        minute = zdt.minute,
        second = zdt.second,
    )
}

actual fun localTimezoneId(): String {
    if (!JvmDesktopRuntime.isEnabled) {
        JvmPlatformTestHooks.localTimezoneOverride?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }
    return runCatching { java.time.ZoneId.systemDefault().id }.getOrNull()?.takeIf { it.isNotBlank() } ?: "UTC"
}

actual fun timezoneOffsetMinutes(timezoneId: String, epochMs: Long): Int? {
    val clean = timezoneId.trim()
    if (clean.isEmpty()) return null
    return runCatching {
        java.time.ZoneId.of(clean).rules.getOffset(java.time.Instant.ofEpochMilli(epochMs)).totalSeconds / 60
    }.getOrNull()
}

actual fun observeAppForeground(): StateFlow<Boolean> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.foreground else JvmPlatformTestHooks.foreground

actual fun observeNetworkEpoch(): StateFlow<Long> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.networkEpoch else JvmPlatformTestHooks.networkEpoch

actual fun candidateHubHttpUrls(): List<String> =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.candidateUrls()
    } else {
        (JvmPlatformTestHooks.bonjourUrls.value +
            JvmPlatformTestHooks.tsnetStatus.peers.mapNotNull { it.localProxyUrl } +
            listOfNotNull(JvmPlatformTestHooks.lastGoodUrl) +
            JvmPlatformTestHooks.savedRelayUrls +
            JvmPlatformTestHooks.candidateUrls).distinct()
    }

actual fun observeBonjourHubUrls(): StateFlow<List<String>> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.combinedUrls else JvmPlatformTestHooks.bonjourUrls

actual fun startBonjourDiscovery() {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.startBonjourDiscovery()
    } else {
        JvmPlatformTestHooks.bonjourStartedCount++
    }
}

actual fun loadLastGoodHubUrl(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadLastGoodUrl() else JvmPlatformTestHooks.lastGoodUrl

actual fun saveLastGoodHubUrl(url: String?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveLastGoodUrl(url)
    } else {
        JvmPlatformTestHooks.lastGoodUrl = url?.takeIf { it.isNotBlank() }
    }
}

actual fun loadSavedRelayUrls(): List<String> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadRelayUrls() else JvmPlatformTestHooks.savedRelayUrls

actual fun saveRelayUrls(urls: List<String>) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveRelayUrls(urls)
    } else {
        JvmPlatformTestHooks.savedRelayUrls = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    }
}

actual fun loadSavedAccessToken(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadAccessToken() else JvmPlatformTestHooks.savedToken

actual fun loadSavedAuthUserName(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadAuthUserName() else JvmPlatformTestHooks.savedUserName

actual fun saveAuthSession(token: String?, userName: String?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveAuthSession(token, userName)
    } else if (token.isNullOrBlank()) {
        JvmPlatformTestHooks.savedToken = null
        JvmPlatformTestHooks.savedUserName = null
    } else {
        JvmPlatformTestHooks.savedToken = token
        JvmPlatformTestHooks.savedUserName = userName ?: "Owner"
    }
}

actual fun loadSessionPrefs(): SavedSessionPrefs =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadPrefs() else JvmPlatformTestHooks.savedPrefs

actual fun saveSessionPrefs(prefs: SavedSessionPrefs) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.savePrefs(prefs)
    } else {
        JvmPlatformTestHooks.savedPrefs = prefs
    }
}

actual fun openExternalUrl(url: String) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.openExternalUrl(url)
    } else {
        JvmPlatformTestHooks.openedUrls.add(url)
    }
}

actual fun canOpenLocalFileExternally(path: String): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.canOpenLocalFileExternally(path)
    } else {
        JvmPlatformTestHooks.canOpenLocalFiles
    }

actual fun openLocalFileExternally(path: String): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.openLocalFileExternally(path)
    } else if (JvmPlatformTestHooks.canOpenLocalFiles) {
        JvmPlatformTestHooks.openedLocalFiles.add(path)
        true
    } else {
        false
    }

actual fun detectInstalledExternalApps(): List<ExternalAppOption> =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.detectInstalledExternalApps()
    } else {
        JvmPlatformTestHooks.installedExternalApps
    }

actual fun canOpenPathInExternalApp(path: String): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.canOpenPathInExternalApp(path)
    } else {
        path.isNotBlank() && JvmPlatformTestHooks.canOpenExternalAppPaths
    }

actual fun openPathInExternalApp(path: String, appId: String, lineNumber: Int?): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.openPathInExternalApp(path, appId, lineNumber)
    } else if (JvmPlatformTestHooks.openExternalAppSucceeds) {
        JvmPlatformTestHooks.openedExternalAppRequests.add(Triple(path, appId, lineNumber))
        true
    } else {
        false
    }

actual fun isRemoteTunnelEndpoint(baseUrl: String, hubId: String?): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.isRemoteTunnelEndpoint(baseUrl, hubId)
    } else {
        val clean = baseUrl.trim().trimEnd('/')
        clean.isNotEmpty() && clean in JvmPlatformTestHooks.remoteTunnelBaseUrls
    }

actual fun canPickLocalDirectory(): Boolean =
    if (JvmDesktopRuntime.isEnabled) true else (JvmPlatformTestHooks.simulateDesktopLayout && JvmPlatformTestHooks.localDirectoryPickSupported)

actual fun requestLocalDirectoryPick(initialPath: String?, onResult: (String?) -> Unit) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.pickLocalDirectory(initialPath, onResult)
    } else {
        JvmPlatformTestHooks.localDirectoryPickCallCount++
        onResult(JvmPlatformTestHooks.nextPickedLocalDirectory)
    }
}

actual fun copyTextToClipboard(text: String): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.copyToClipboard(text)
    } else if (JvmPlatformTestHooks.clipboardWriteSucceeds) {
        JvmPlatformTestHooks.clipboardText = text
        JvmPlatformTestHooks.clipboardHtml = null
        JvmPlatformTestHooks.clipboardChangeCount += 1L
        JvmPlatformTestHooks.lastAppWrittenClipboardChangeCount = JvmPlatformTestHooks.clipboardChangeCount
        true
    } else {
        false
    }

actual fun copyRichTableToClipboard(plainTsv: String, htmlTable: String): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.copyRichHtmlAndTextToClipboard(plainText = plainTsv, html = htmlTable)
    } else if (JvmPlatformTestHooks.clipboardWriteSucceeds) {
        JvmPlatformTestHooks.clipboardText = plainTsv
        JvmPlatformTestHooks.clipboardHtml = htmlTable
        JvmPlatformTestHooks.clipboardChangeCount += 1L
        JvmPlatformTestHooks.lastAppWrittenClipboardChangeCount = JvmPlatformTestHooks.clipboardChangeCount
        true
    } else {
        false
    }

actual fun createPlainTextClipEntry(text: String): ClipEntry? = ClipEntry(StringSelection(text))

private val desktopStaticClipboardFocusEpoch = MutableStateFlow(0L)

actual fun observeClipboardFocusEpoch(): StateFlow<Long> =
    if (JvmDesktopRuntime.isEnabled) desktopStaticClipboardFocusEpoch else JvmPlatformTestHooks.clipboardFocusEpoch

actual fun probeClipboardMetadata(): ClipboardProbeMetadata =
    if (JvmDesktopRuntime.isEnabled) {
        ClipboardProbeMetadata(changeToken = null, hasText = false, readableNow = false)
    } else {
        val readable = JvmPlatformTestHooks.foreground.value && JvmPlatformTestHooks.clipboardReadableNow
        val hasText = JvmPlatformTestHooks.clipboardHasTextOverride ?: JvmPlatformTestHooks.clipboardText.isNotBlank()
        val token = JvmPlatformTestHooks.clipboardChangeTokenOverride ?: JvmPlatformTestHooks.clipboardChangeCount.toString()
        val fromSelf = JvmPlatformTestHooks.lastAppWrittenClipboardChangeCount != null &&
            JvmPlatformTestHooks.lastAppWrittenClipboardChangeCount == JvmPlatformTestHooks.clipboardChangeCount
        ClipboardProbeMetadata(
            changeToken = token,
            hasText = hasText,
            readableNow = readable,
            fromSelf = fromSelf,
        )
    }

actual fun readTextFromClipboard(): String? =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.readFromClipboard()
    } else {
        JvmPlatformTestHooks.clipboardReadCount += 1
        JvmPlatformTestHooks.clipboardText.takeIf { it.isNotBlank() }
    }

actual fun readImagesFromClipboard(maxCount: Int): List<PickedImagePayload> =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.readImagesFromClipboard(maxCount.coerceIn(1, 4))
    } else {
        JvmPlatformTestHooks.nextClipboardImages.take(maxCount.coerceIn(1, 4))
    }

actual fun canConnectViaSsh(): Boolean =
    if (JvmDesktopRuntime.isEnabled) true else JvmPlatformTestHooks.sshConnectSupported

actual fun listSshConfigHosts(): List<String> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.listSshConfigHosts() else JvmPlatformTestHooks.sshConfigHosts

actual suspend fun requestSshHostPairingLink(sshTarget: String): Result<String> =
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.requestSshPairingLink(sshTarget)
    } else {
        JvmPlatformTestHooks.nextSshPairingResult
    }

actual fun inspectGlobalCliStatus(): GlobalCliInstallStatus =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopCliInstaller.inspectStatus()
    } else {
        JvmPlatformTestHooks.globalCliStatus
    }

actual suspend fun installGlobalCliCommand(): Result<GlobalCliInstallStatus> =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopCliInstaller.install()
    } else {
        JvmPlatformTestHooks.onInstallGlobalCli?.invoke()
            ?: Result.success(JvmPlatformTestHooks.globalCliStatus)
    }

actual suspend fun uninstallGlobalCliCommand(): Result<GlobalCliInstallStatus> =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopCliInstaller.uninstall()
    } else {
        JvmPlatformTestHooks.onUninstallGlobalCli?.invoke()
            ?: Result.success(JvmPlatformTestHooks.globalCliStatus.copy(installed = false, installedPath = null))
    }

actual fun loadPinnedHubFingerprints(): Set<String> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadPins() else JvmPlatformTestHooks.pinnedFingerprints

actual fun savePinnedHubFingerprints(fingerprints: Set<String>) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.savePins(fingerprints)
    } else {
        JvmPlatformTestHooks.pinnedFingerprints = fingerprints
    }
}

actual fun isMobileTsnetAvailable(): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        !JvmDesktopRuntime.isTsnetDisabledInDevMode() && DesktopTsnetDaemon.isAvailable()
    } else {
        JvmPlatformTestHooks.tsnetAvailable
    }

actual suspend fun startMobileTsnet(controlUrl: String?): MobileTsnetStatus =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopTsnetDaemon.configureAndCall(controlUrl ?: loadSavedTsnetControlUrl(), null, "/v1/status")
    } else {
        JvmPlatformTestHooks.tsnetStatus
    }

actual suspend fun queryMobileTsnetStatus(): MobileTsnetStatus =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopTsnetDaemon.callControl("/v1/status")
    } else {
        JvmPlatformTestHooks.tsnetStatus
    }

actual suspend fun loginMobileTsnet(controlUrl: String?, authKey: String?): MobileTsnetStatus =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopTsnetDaemon.configureAndCall(controlUrl ?: loadSavedTsnetControlUrl(), authKey, "/v1/login")
    } else {
        JvmPlatformTestHooks.tsnetStatus
    }

actual suspend fun logoutMobileTsnet(): MobileTsnetStatus {
    if (JvmDesktopRuntime.isEnabled) {
        runCatching { DesktopTsnetDaemon.callControl("/v1/logout", "POST", "{}") }
        DesktopTsnetDaemon.stopAndPurgeState()
        return MobileTsnetStatus(available = DesktopTsnetDaemon.isAvailable(), backendState = "NeedsLogin")
    }
    JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(available = JvmPlatformTestHooks.tsnetAvailable, backendState = "NeedsLogin")
    return JvmPlatformTestHooks.tsnetStatus
}

actual suspend fun ensureMobileTsnetForwarder(tailscaleIp: String): String? =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopTsnetDaemon.ensureForwarder(tailscaleIp)
    } else {
        JvmPlatformTestHooks.tsnetForwardersByIp[tailscaleIp.trim()]
    }

actual fun loadSavedTsnetEnabled(): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        !JvmDesktopRuntime.isTsnetDisabledInDevMode() && JvmDesktopRuntime.loadTsnetEnabled()
    } else {
        JvmPlatformTestHooks.tsnetEnabled
    }

actual fun saveTsnetEnabled(enabled: Boolean, controlUrl: String?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveTsnetEnabled(enabled, controlUrl)
    } else {
        JvmPlatformTestHooks.tsnetEnabled = enabled
        if (controlUrl != null) JvmPlatformTestHooks.tsnetControlUrl = controlUrl.ifBlank { null }
    }
}

actual fun loadSavedTsnetControlUrl(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadTsnetControlUrl() else JvmPlatformTestHooks.tsnetControlUrl

actual fun canScanQrCode(): Boolean =
    if (JvmDesktopRuntime.isEnabled) false else JvmPlatformTestHooks.qrScanSupported

actual fun requestQrCodeScan(onResult: (String?) -> Unit) {
    onResult(if (JvmDesktopRuntime.isEnabled) null else JvmPlatformTestHooks.nextScannedQrResult)
}

actual fun observeIncomingPairingUri(): StateFlow<String?> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.incomingPairingUri else JvmPlatformTestHooks.incomingPairingUri

actual fun consumeIncomingPairingUri() {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.emitIncomingPairingUri(null)
    } else {
        JvmPlatformTestHooks.emitIncomingPairingUri(null)
    }
}

actual fun loadPairedHosts(): List<PairedHost> =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadPairedHosts() else JvmPlatformTestHooks.pairedHosts

actual fun savePairedHosts(hosts: List<PairedHost>) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.savePairedHosts(hosts)
    } else {
        JvmPlatformTestHooks.pairedHosts = hosts
    }
}

actual fun loadActiveHostId(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadActiveHostId() else JvmPlatformTestHooks.activeHostId

actual fun saveActiveHostId(hubId: String?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveActiveHostId(hubId)
    } else {
        JvmPlatformTestHooks.activeHostId = hubId?.takeIf { it.isNotBlank() }
    }
}

actual fun loadHostAccessToken(hubId: String): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.loadHostToken(hubId) else JvmPlatformTestHooks.hostTokens[hubId]

internal actual fun loadMobileOAuthSession(hubId: String): String? =
    JvmPlatformTestHooks.mobileOAuthSessions[hubId]

internal actual fun saveMobileOAuthSession(hubId: String, session: String?) {
    if (session == null) JvmPlatformTestHooks.mobileOAuthSessions.remove(hubId)
    else JvmPlatformTestHooks.mobileOAuthSessions[hubId] = session
}

actual fun saveHostAccessToken(hubId: String, token: String?) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.saveHostToken(hubId, token)
    } else if (token.isNullOrBlank()) {
        JvmPlatformTestHooks.hostTokens.remove(hubId)
    } else {
        JvmPlatformTestHooks.hostTokens[hubId] = token
    }
}

actual fun canPickImages(): Boolean =
    if (JvmDesktopRuntime.isEnabled) true else JvmPlatformTestHooks.imagePickSupported

actual fun canPickFiles(): Boolean =
    if (JvmDesktopRuntime.isEnabled) true else JvmPlatformTestHooks.filePickSupported

actual fun canCaptureCameraImage(): Boolean =
    if (JvmDesktopRuntime.isEnabled) false else JvmPlatformTestHooks.cameraCaptureSupported

actual fun requestImagePick(onResult: (PickedImagePayload?) -> Unit) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.pickImages(1) { list -> onResult(list.firstOrNull()) }
    } else {
        JvmPlatformTestHooks.lastImagePickSource = ImagePickSource.LIBRARY
        onResult(JvmPlatformTestHooks.nextPickedImage ?: JvmPlatformTestHooks.nextPickedImages.firstOrNull())
    }
}

actual fun requestMultiImagePick(
    source: ImagePickSource,
    maxCount: Int,
    onResult: (List<PickedImagePayload>) -> Unit,
) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.pickImages(maxCount.coerceIn(1, 4), onResult)
    } else {
        JvmPlatformTestHooks.lastImagePickSource = source
        val items = if (JvmPlatformTestHooks.nextPickedImages.isNotEmpty()) {
            JvmPlatformTestHooks.nextPickedImages
        } else {
            listOfNotNull(JvmPlatformTestHooks.nextPickedImage)
        }
        onResult(items.take(maxCount.coerceIn(1, 4)))
    }
}

actual fun requestFilePick(
    maxCount: Int,
    onResult: (FilePickOutcome) -> Unit,
) {
    val limit = maxCount.coerceIn(1, MAX_ATTACHED_FILES)
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.pickFiles(limit, onResult)
    } else {
        JvmPlatformTestHooks.filePickCallCount++
        val outcome = JvmPlatformTestHooks.nextFilePickOutcome ?: FilePickOutcome(
            files = JvmPlatformTestHooks.nextPickedFiles.take(limit),
        )
        onResult(outcome.copy(files = outcome.files.take(limit)))
    }
}

actual fun decodeImageBytes(bytes: ByteArray): ImageBitmap? = runCatching {
    val img = SkiaImage.makeFromEncoded(bytes)
    try {
        img.toComposeImageBitmap()
    } finally {
        img.close()
    }
}.getOrNull()

actual fun signingExpiryRemainingHours(): Int? =
    if (JvmDesktopRuntime.isEnabled) null else JvmPlatformTestHooks.signingExpiryHours

actual fun dismissNativeKeyboard() {
    if (!JvmDesktopRuntime.isEnabled) {
        JvmPlatformTestHooks.keyboardDismissCount++
    }
}

actual fun logRuntimeEvent(tag: String, message: String) {
    if (JvmDesktopRuntime.isEnabled) {
        JvmDesktopRuntime.logRuntimeEvent(tag, message)
    } else {
        JvmPlatformTestHooks.recordRuntimeLog(formatRuntimeLogLine(epochMillis(), tag, message))
    }
}

actual fun runtimeLogFilePath(): String? =
    if (JvmDesktopRuntime.isEnabled) JvmDesktopRuntime.runtimeLogPath() else JvmPlatformTestHooks.fakeRuntimeLogPath

actual suspend fun fetchLatestGitHubReleasePayload(
    apiUrl: String,
    fallbackWebUrl: String,
): Result<GitHubReleaseFetchPayload> =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopReleaseUpdater.fetchLatestReleasePayload(apiUrl, fallbackWebUrl)
    } else {
        JvmPlatformTestHooks.onFetchLatestRelease?.invoke(apiUrl, fallbackWebUrl)
            ?: Result.failure(UnsupportedOperationException("Release check hook not configured in test mode"))
    }

actual suspend fun fetchAppleAppStoreLookupPayload(): Result<AppleAppStoreLookupPayload> =
    if (JvmDesktopRuntime.isEnabled) {
        Result.success(AppleAppStoreLookupPayload(supported = false))
    } else {
        JvmPlatformTestHooks.onFetchAppleAppStoreLookup?.invoke()
            ?: Result.success(AppleAppStoreLookupPayload(supported = false))
    }

actual fun openIosAppUpdateDestination(request: IosAppUpdateLaunchRequest): Boolean {
    if (JvmDesktopRuntime.isEnabled) return false
    JvmPlatformTestHooks.iosUpdateLaunchRequests.add(request)
    return JvmPlatformTestHooks.onOpenIosAppUpdateDestination?.invoke(request) ?: true
}

actual fun canInstallDesktopDmgUpdate(): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopReleaseUpdater.canInstallMacDmg()
    } else {
        JvmPlatformTestHooks.canInstallDesktopUpdate
    }

actual suspend fun installDesktopDmgUpdate(
    downloadUrl: String,
    expectedFileName: String,
    expectedSha256: String?,
    checksumsUrl: String?,
    onProgress: (fraction: Float?, statusText: String) -> Unit,
): Result<String> =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopReleaseUpdater.installMacDmgUpdate(
            downloadUrl = downloadUrl,
            expectedFileName = expectedFileName,
            expectedSha256 = expectedSha256,
            checksumsUrl = checksumsUrl,
            onProgress = onProgress,
        )
    } else {
        JvmPlatformTestHooks.onInstallDesktopUpdate?.invoke(
            downloadUrl,
            expectedFileName,
            expectedSha256,
            checksumsUrl,
            onProgress,
        ) ?: Result.failure(UnsupportedOperationException("Desktop updater hook not configured in test mode"))
    }

actual fun canInstallAndroidApkUpdate(): Boolean =
    if (JvmDesktopRuntime.isEnabled) false else JvmPlatformTestHooks.canInstallAndroidUpdate

actual suspend fun installAndroidApkUpdate(
    downloadUrl: String,
    expectedFileName: String,
    expectedSha256: String?,
    checksumsUrl: String?,
    onProgress: (fraction: Float?, statusText: String) -> Unit,
): Result<String> =
    if (JvmDesktopRuntime.isEnabled) {
        Result.failure(UnsupportedOperationException("macOS 桌面端不支持 Android APK 安装"))
    } else {
        JvmPlatformTestHooks.onInstallAndroidUpdate?.invoke(
            downloadUrl,
            expectedFileName,
            expectedSha256,
            checksumsUrl,
            onProgress,
        ) ?: Result.failure(UnsupportedOperationException("Android updater hook not configured in test mode"))
    }

actual fun requestBiometricAuth(reason: String, onResult: (Boolean) -> Unit) {
    if (JvmDesktopRuntime.isEnabled) {
        onResult(true)
    } else {
        JvmPlatformTestHooks.biometricAuthRequests.add(reason)
        onResult(JvmPlatformTestHooks.nextBiometricResult)
    }
}

actual fun supportsInAppPortalBrowser(): Boolean =
    if (JvmDesktopRuntime.isEnabled) false else JvmPlatformTestHooks.inAppPortalBrowserSupported

actual fun openPortalInApp(
    request: InAppPortalRequest,
    onError: (String) -> Unit,
): Boolean {
    if (JvmDesktopRuntime.isEnabled) return false
    JvmPlatformTestHooks.openedInAppPortals.add(request)
    JvmPlatformTestHooks.nextInAppPortalError?.let { err ->
        onError(err)
        return true
    }
    return JvmPlatformTestHooks.nextInAppPortalLaunchSucceeds
}

actual fun canDeliverLocalNotifications(): Boolean =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopNotificationDispatcher.isSupported()
    } else {
        JvmPlatformTestHooks.localNotificationsSupported
    }

actual fun localNotificationChannelLabel(): String =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopNotificationDispatcher.channelLabel()
    } else {
        JvmPlatformTestHooks.localNotificationLabel
    }

actual suspend fun queryLocalNotificationPermission(): LocalNotificationPermission =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopNotificationDispatcher.queryPermission()
    } else {
        JvmPlatformTestHooks.localNotificationPermission
    }

actual suspend fun requestLocalNotificationPermission(): LocalNotificationPermission =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopNotificationDispatcher.requestPermission()
    } else {
        val next = JvmPlatformTestHooks.nextRequestedNotificationPermission
            ?: LocalNotificationPermission.GRANTED
        JvmPlatformTestHooks.localNotificationPermission = next
        next
    }

actual suspend fun deliverLocalNotification(
    request: LocalNotificationRequest,
): LocalNotificationDeliveryResult =
    if (JvmDesktopRuntime.isEnabled) {
        DesktopNotificationDispatcher.deliver(request)
    } else {
        synchronized(JvmPlatformTestHooks.deliveredLocalNotifications) {
            JvmPlatformTestHooks.deliveredLocalNotifications.add(request)
        }
        JvmPlatformTestHooks.nextLocalNotificationResult
    }
