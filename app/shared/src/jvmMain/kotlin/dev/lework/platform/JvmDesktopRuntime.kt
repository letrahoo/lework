@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.lework.platform

import dev.lework.protocol.ProtocolJson
import dev.lework.security.toHex
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Image as AwtImage
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import javax.swing.JFileChooser
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface as SkiaSurface

@Serializable
internal data class PersistedDesktopState(
    val lastGoodUrl: String? = null,
    val savedRelayUrls: List<String> = emptyList(),
    val savedToken: String? = null,
    val savedUserName: String? = "Owner",
    val savedPrefs: SavedSessionPrefs = SavedSessionPrefs(mode = "auto"),
    val pinnedFingerprints: Set<String> = emptySet(),
    val tsnetEnabled: Boolean = false,
    val tsnetControlUrl: String? = null,
    val pairedHosts: List<PairedHost> = emptyList(),
    val activeHostId: String? = null,
    val hostTokens: Map<String, String> = emptyMap(),
    val desktopSidebarWidthDp: Float? = null,
)

internal data class LocalMacHubSeed(
    val hubId: String,
    val name: String,
    val port: Int,
    val token: String,
    val fingerprint: String,
    val loopbackUrl: String,
    val certFileName: String,
)

/**
 * Real macOS / JVM Desktop platform runtime used by `:desktopApp`.
 * Remains disabled (`isEnabled == false`) during `:shared:jvmTest` so `JvmPlatformTestHooks` stays 100% deterministic.
 */
object JvmDesktopRuntime {
    @Volatile
    var isEnabled: Boolean = false
        private set

    @Volatile
    var isDevPreviewMode: Boolean = false
        private set

    private const val DEFAULT_PROD_HUB_PORT = 64450
    private const val DEFAULT_DEV_HUB_PORT = 64451

    internal fun resolveDevPreviewMode(
        envDesktopDev: String? = System.getenv("LEWORK_DESKTOP_DEV"),
        envMode: String? = System.getenv("LEWORK_ENV"),
        propDesktopDev: String? = System.getProperty("lework.desktop.dev"),
    ): Boolean {
        val devFlag = envDesktopDev?.trim()?.lowercase()
        if (devFlag in setOf("1", "true", "yes", "on")) return true
        if (devFlag in setOf("0", "false", "no", "off")) return false
        val propFlag = propDesktopDev?.trim()?.lowercase()
        if (propFlag in setOf("1", "true", "yes", "on")) return true
        val mode = envMode?.trim()?.lowercase()
        return mode == "dev" || mode == "beta"
    }

    fun detectDevPreviewMode(): Boolean = resolveDevPreviewMode()

    fun isTsnetDisabledInDevMode(): Boolean =
        isDevPreviewMode && System.getenv("LEWORK_DEV_ENABLE_TSNET")?.trim() != "1"

    fun isGlobalHotkeyDisabledInDevMode(): Boolean =
        isDevPreviewMode && System.getenv("LEWORK_DESKTOP_ENABLE_HOTKEY")?.trim() != "1"

    private fun resolveDevHubPort(): Int =
        System.getenv("LEWORK_DEV_PORT")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: System.getProperty("lework.dev.port")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: DEFAULT_DEV_HUB_PORT

    private fun resolveDevHubFallbackUrl(): String =
        System.getenv("LEWORK_DEV_HUB_URL")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "https://127.0.0.1:${resolveDevHubPort()}"

    internal fun localHubPortOrDefault(): Int {
        System.getenv("LEWORK_TSNET_HUB_PORT")?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }?.let { return it }
        localMacLoopbackUrl?.substringAfter("127.0.0.1:", "")?.substringBefore('/')?.toIntOrNull()
            ?.takeIf { it in 1..65535 }
            ?.let { return it }
        return if (isDevPreviewMode) resolveDevHubPort() else DEFAULT_PROD_HUB_PORT
    }

    private val stateLock = Any()
    private val logLock = Any()
    private var stateFile: File = File(System.getProperty("user.home"), ".lework/desktop/client-state.json")
    private var runtimeLogFile: File = File(System.getProperty("user.home"), ".lework/desktop/runtime.log")
    private const val MAX_RUNTIME_LOG_BYTES = 2L * 1024L * 1024L
    private var persisted = PersistedDesktopState()
    @Volatile
    private var localMacHubId: String? = null
    @Volatile
    private var localMacLoopbackUrl: String? = null

    private val _foreground = MutableStateFlow(true)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    private val _networkEpoch = MutableStateFlow(0L)
    val networkEpoch: StateFlow<Long> = _networkEpoch.asStateFlow()

    private val _combinedUrls = MutableStateFlow<List<String>>(emptyList())
    val combinedUrls: StateFlow<List<String>> = _combinedUrls.asStateFlow()

    private val _incomingPairingUri = MutableStateFlow<String?>(null)
    val incomingPairingUri: StateFlow<String?> = _incomingPairingUri.asStateFlow()

    @Volatile
    private var bonjourUrls: List<String> = emptyList()
    @Volatile
    internal var tsnetProxyUrls: List<String> = emptyList()
    @Volatile
    internal var tsnetProxyPorts: Set<Int> = emptySet()
    @Volatile
    internal var tsnetForwarderSecret: String = ""

    private var dnsSdBrowseProc: Process? = null
    private val sshTunnelProcesses = ConcurrentHashMap<String, Pair<Int, Process>>()
    private val SSH_TARGET_REGEX = Regex("^[A-Za-z0-9._@-]+(?::\\d{1,5})?$")
    private val FORGE_HOST_PATTERNS = listOf(
        "github.com",
        "gitlab.com",
        "gitee.com",
        "bitbucket.org",
        "ssh.dev.azure.com",
    )
    private val FORGE_HOST_PREFIXES = listOf(
        "git.",
        "gitlab.",
        "code.",
        "gerrit.",
        "gitea.",
        "bitbucket.",
    )

    fun initialize(customStateDir: File? = null, devPreviewOverride: Boolean? = null) {
        synchronized(stateLock) {
            isDevPreviewMode = devPreviewOverride ?: detectDevPreviewMode()
            val defaultRelativeDir = if (isDevPreviewMode) ".lework-dev/desktop" else ".lework/desktop"
            val baseDir = customStateDir ?: File(
                System.getenv("LEWORK_DESKTOP_HOME")?.takeIf { it.isNotBlank() }
                    ?: File(System.getProperty("user.home"), defaultRelativeDir).absolutePath,
            )
            ensurePrivateDir(baseDir)
            stateFile = File(baseDir, "client-state.json")
            synchronized(logLock) {
                runtimeLogFile = File(baseDir, "runtime.log")
            }
            persisted = loadStateFromDisk(stateFile)
            isEnabled = true
            seedLocalMacHubIfAvailable()
        }
        logRuntimeEvent(
            "DESKTOP",
            "runtime initialized devPreview=$isDevPreviewMode stateDir=${stateFile.parentFile?.absolutePath.orEmpty()}",
        )
        registerDesktopUriHandler()
        Runtime.getRuntime().addShutdownHook(
            Thread {
                shutdown()
            },
        )
    }

    @Volatile
    private var cachedBundleSigningPair: Pair<String, String?>? = null

    private fun resolveRunningMacAppBundle(): File? {
        val jpackagePath = System.getProperty("jpackage.app-path")?.trim()?.takeIf { it.isNotEmpty() }
        if (jpackagePath != null) {
            var cursor: File? = File(jpackagePath)
            while (cursor != null) {
                if (cursor.name.endsWith(".app", ignoreCase = true) && cursor.isDirectory) return cursor
                cursor = cursor.parentFile
            }
        }
        val appRes = System.getProperty("compose.application.resources.dir")?.trim()?.takeIf { it.isNotEmpty() }
        if (appRes != null) {
            var cursor: File? = File(appRes)
            while (cursor != null) {
                if (cursor.name.endsWith(".app", ignoreCase = true) && cursor.isDirectory) return cursor
                cursor = cursor.parentFile
            }
        }
        return null
    }

    private fun inspectMacBundleSigning(): Pair<String, String?> {
        cachedBundleSigningPair?.let { return it }
        val osName = System.getProperty("os.name").orEmpty()
        if (!osName.contains("Mac", ignoreCase = true)) {
            return ("桌面端构建" to null).also { cachedBundleSigningPair = it }
        }
        val bundle = resolveRunningMacAppBundle()
            ?: return ("源码直跑（未打包）" to null).also { cachedBundleSigningPair = it }
        val result = runCatching {
            val proc = ProcessBuilder("/usr/bin/codesign", "-dvv", bundle.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor(3, TimeUnit.SECONDS)
            val authority = Regex("""(?m)^Authority=(.+)$""").find(out)?.groupValues?.get(1)?.trim()
            val team = Regex("""(?m)^TeamIdentifier=(.+)$""").find(out)?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() && !it.equals("not set", ignoreCase = true) }
            val signature = Regex("""(?m)^Signature=(.+)$""").find(out)?.groupValues?.get(1)?.trim()
            val summary = when {
                authority?.startsWith("Developer ID Application:") == true ->
                    if (team != null) "Developer ID（Team $team）" else "Developer ID"
                authority?.startsWith("Apple Development:") == true ->
                    if (team != null) "Apple Development（Team $team）" else "Apple Development"
                !authority.isNullOrBlank() ->
                    if (team != null) "$authority（Team $team）" else authority
                signature.equals("adhoc", ignoreCase = true) -> "Ad-hoc（未正式签名）"
                else -> "未检测到签名"
            }
            val detail = listOfNotNull(
                authority?.let { "Authority: $it" },
                team?.let { "Team: $it" },
                "Bundle: ${bundle.name}",
            ).joinToString(" · ").takeIf { it.isNotBlank() }
            summary to detail
        }.getOrElse {
            "签名检测不可用" to bundle.name
        }
        cachedBundleSigningPair = result
        return result
    }

    fun inspectClientDiagnostics(): ClientDiagnosticInfo {
        val rawVer = System.getProperty("lework.app.version")?.trim()?.takeIf { it.isNotEmpty() } ?: "0.7.0"
        val channel = System.getProperty("lework.build.channel")?.trim()?.takeIf { it.isNotEmpty() }
            ?: when {
                isDevPreviewMode -> "dev"
                rawVer.contains("-dev") -> "local"
                else -> "release"
            }
        val osDetail = listOf(
            System.getProperty("os.name").orEmpty().trim(),
            System.getProperty("os.version").orEmpty().trim(),
            System.getProperty("os.arch").orEmpty().trim().takeIf { it.isNotEmpty() }?.let { "($it)" }.orEmpty(),
        ).filter { it.isNotEmpty() }.joinToString(" ")
        val (signSummary, signDetail) = inspectMacBundleSigning()
        return ClientDiagnosticInfo(
            appVersion = "v$rawVer",
            buildChannel = channel,
            platform = "macOS Desktop",
            osDetail = osDetail,
            signingSummary = signSummary,
            signingDetail = signDetail,
            bundleId = if (isDevPreviewMode) "com.letra.lework.desktop.dev" else "com.letra.lework.desktop",
        )
    }

    fun runtimeLogPath(): String = synchronized(logLock) { runtimeLogFile.absolutePath }

    internal fun desktopBaseDir(): File = synchronized(stateLock) {
        val defaultRelativeDir = if (isDevPreviewMode) ".lework-dev/desktop" else ".lework/desktop"
        stateFile.parentFile ?: File(
            System.getenv("LEWORK_DESKTOP_HOME")?.takeIf { it.isNotBlank() }
                ?: File(System.getProperty("user.home"), defaultRelativeDir).absolutePath,
        )
    }

    internal fun tsnetStateDir(): File = File(desktopBaseDir(), "tsnet")

    internal fun ensurePrivateDirectory(dir: File) {
        ensurePrivateDir(dir)
    }

    fun logRuntimeEvent(tag: String, message: String) {
        val line = formatRuntimeLogLine(System.currentTimeMillis(), tag, message)
        if (System.getenv("LEWORK_DEBUG_LOG") == "1" || System.getProperty("lework.debug.log") == "true") {
            System.err.println(line)
        }
        synchronized(logLock) {
            runCatching {
                val target = runtimeLogFile
                target.parentFile?.let { ensurePrivateDir(it) }
                if (target.isFile && target.length() >= MAX_RUNTIME_LOG_BYTES) {
                    val rotated = File(target.parentFile, "${target.name}.1")
                    runCatching {
                        Files.move(
                            target.toPath(),
                            rotated.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }.onFailure {
                        runCatching { rotated.delete() }
                        runCatching { target.renameTo(rotated) }
                    }
                }
                val isNew = !target.exists()
                target.appendText(line + "\n")
                if (isNew) {
                    runCatching {
                        Files.setPosixFilePermissions(
                            target.toPath(),
                            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                        )
                    }
                }
            }
        }
    }

    fun shutdown() {
        logRuntimeEvent("DESKTOP", "runtime shutdown")
        runCatching { dnsSdBrowseProc?.destroy() }
        dnsSdBrowseProc = null
        DesktopTsnetDaemon.stopSync()
        for ((_, entry) in sshTunnelProcesses) {
            runCatching { entry.second.destroy() }
        }
        sshTunnelProcesses.clear()
    }

    fun onWindowFocusChanged(focused: Boolean) {
        val prev = _foreground.value
        _foreground.value = focused
        if (prev != focused) {
            logRuntimeEvent("WINDOW", "focus changed $prev->$focused")
        }
    }

    fun emitIncomingPairingUri(uri: String?) {
        val clean = uri?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            logRuntimeEvent("DEEPLINK", "incoming uri=${redactUrlForLog(clean)}")
        }
        _incomingPairingUri.value = clean
    }

    private fun registerDesktopUriHandler() {
        runCatching {
            if (Desktop.isDesktopSupported()) {
                val desktop = Desktop.getDesktop()
                if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
                    desktop.setOpenURIHandler { event ->
                        val raw = event.uri?.toString()?.trim().orEmpty()
                        if (raw.startsWith("lework://", ignoreCase = true)) {
                            emitIncomingPairingUri(raw)
                        }
                    }
                }
            }
        }
    }

    private fun ensurePrivateDir(dir: File) {
        dir.mkdirs()
        runCatching {
            Files.setPosixFilePermissions(
                dir.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
    }

    private fun loadStateFromDisk(file: File): PersistedDesktopState {
        if (!file.isFile) return PersistedDesktopState()
        return runCatching {
            val raw = file.readText()
            ProtocolJson.decodeFromString(PersistedDesktopState.serializer(), raw)
        }.getOrDefault(PersistedDesktopState())
    }

    private fun persistLocked() {
        runCatching {
            ensurePrivateDir(stateFile.parentFile)
            val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
            val json = ProtocolJson.encodeToString(PersistedDesktopState.serializer(), persisted)
            tmp.writeText(json + "\n")
            runCatching {
                Files.setPosixFilePermissions(
                    tmp.toPath(),
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                )
            }
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure {
            runCatching {
                val json = ProtocolJson.encodeToString(PersistedDesktopState.serializer(), persisted)
                stateFile.writeText(json + "\n")
            }
        }
    }

    internal fun resolveLocalHubCertFile(leworkHome: File): File? =
        listOf(
            File(leworkHome, "tls/hub-cert.pem"),
            File(leworkHome, "tls/cert.pem"),
        ).firstOrNull { it.isFile }

    internal fun readLocalMacHubSeed(leworkHome: File): LocalMacHubSeed? {
        val cfgFile = File(leworkHome, "config.json")
        val certFile = resolveLocalHubCertFile(leworkHome) ?: return null
        if (!cfgFile.isFile) return null

        val cfgObj = ProtocolJson.parseToJsonElement(cfgFile.readText()).jsonObject
        val hubId = cfgObj["hubId"]?.jsonPrimitive?.content?.trim().orEmpty()
        val name = cfgObj["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "本机 Mac" }
        val port = cfgObj["port"]?.jsonPrimitive?.intOrNull ?: 64450
        val token = cfgObj["token"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (hubId.isEmpty() || token.isEmpty()) return null

        val cf = CertificateFactory.getInstance("X.509")
        val x509 = ByteArrayInputStream(certFile.readBytes()).use { cf.generateCertificate(it) as X509Certificate }
        val fp = MessageDigest.getInstance("SHA-256").digest(x509.encoded).toHex().lowercase()
        return LocalMacHubSeed(
            hubId = hubId,
            name = name,
            port = port,
            token = token,
            fingerprint = fp,
            loopbackUrl = "https://127.0.0.1:$port",
            certFileName = certFile.name,
        )
    }

    internal fun applyLocalMacHubSeed(
        current: PersistedDesktopState,
        seed: LocalMacHubSeed,
        nowMs: Long = System.currentTimeMillis(),
    ): PersistedDesktopState {
        val nextPins = current.pinnedFingerprints + seed.fingerprint
        val nextHostTokens = current.hostTokens + (seed.hubId to seed.token)
        val existing = current.pairedHosts.firstOrNull { it.hubId == seed.hubId }
        val mergedEndpoints = (listOf(seed.loopbackUrl) + existing?.endpoints.orEmpty()).distinct().take(8)
        val seededHost = PairedHost(
            hubId = seed.hubId,
            name = seed.name,
            fingerprint = seed.fingerprint,
            endpoints = mergedEndpoints,
            userName = existing?.userName ?: "Owner",
            lastConnectedAt = existing?.lastConnectedAt ?: nowMs,
            customName = existing?.customName,
        )
        val nextHosts = prioritizeLocalHostEndpoints(
            hosts = listOf(seededHost) + current.pairedHosts.filterNot { it.hubId == seed.hubId },
            localHubId = seed.hubId,
            localLoopbackUrl = seed.loopbackUrl,
        )
        val nextActiveId = current.activeHostId ?: seed.hubId
        val nextSavedToken = if (nextActiveId == seed.hubId) seed.token else (current.savedToken ?: seed.token)
        return current.copy(
            pinnedFingerprints = nextPins,
            hostTokens = nextHostTokens,
            pairedHosts = nextHosts,
            activeHostId = nextActiveId,
            savedToken = nextSavedToken,
            savedUserName = current.savedUserName ?: "Owner",
        )
    }

    /**
     * Automatically imports the local Mac's `~/.lework/config.json` & `~/.lework/tls/hub-cert.pem`
     * (with legacy `tls/cert.pem` fallback) when running under the same macOS user account so first
     * launch connects to localhost with zero setup.
     */
    private fun seedLocalMacHubIfAvailable() {
        runCatching {
            val defaultHubDir = if (isDevPreviewMode) ".lework-dev" else ".lework"
            val leworkHome = File(
                System.getenv("LEWORK_HOME")?.takeIf { it.isNotBlank() }
                    ?: File(System.getProperty("user.home"), defaultHubDir).absolutePath,
            )
            val seed = readLocalMacHubSeed(leworkHome) ?: run {
                val cfgExists = File(leworkHome, "config.json").isFile
                val certExists = resolveLocalHubCertFile(leworkHome) != null
                if (cfgExists || certExists) {
                    logRuntimeEvent(
                        "DESKTOP",
                        "local hub auto-seed skipped cfgExists=$cfgExists certExists=$certExists",
                    )
                }
                return@runCatching
            }
            localMacHubId = seed.hubId
            localMacLoopbackUrl = seed.loopbackUrl
            val seededState = applyLocalMacHubSeed(persisted, seed)
            persisted = if (isDevPreviewMode) {
                // Hard-bind Dev preview client strictly to its isolated Dev Hub so it can never
                // accidentally roam onto Production hosts stored from another environment.
                val devHost = seededState.pairedHosts.firstOrNull { it.hubId == seed.hubId }
                seededState.copy(
                    pairedHosts = listOfNotNull(devHost?.copy(endpoints = listOf(seed.loopbackUrl))),
                    activeHostId = seed.hubId,
                    savedToken = seed.token,
                    lastGoodUrl = seed.loopbackUrl,
                    savedRelayUrls = emptyList(),
                    tsnetEnabled = false,
                )
            } else {
                seededState
            }
            persistLocked()
            logRuntimeEvent(
                "DESKTOP",
                "seeded local hub hubId=${seed.hubId} endpoint=${seed.loopbackUrl} cert=${seed.certFileName}",
            )
        }.onFailure { err ->
            logRuntimeEvent(
                "DESKTOP",
                "local hub auto-seed failed err=${err::class.simpleName}:${err.message.orEmpty()}",
            )
        }
    }

    internal fun updateTsnetProxies(urls: List<String>) {
        tsnetProxyUrls = urls
        tsnetProxyPorts = urls.mapNotNull { u ->
            u.substringAfter("127.0.0.1:", "").substringBefore('/').toIntOrNull()
        }.toSet()
        val next = (bonjourUrls + tsnetProxyUrls).distinct()
        if (next != _combinedUrls.value) {
            logRuntimeEvent("DISCOVERY", "tsnet proxies updated count=${urls.size} combined=${next.size}")
        }
        _combinedUrls.value = next
    }

    private fun updateBonjourUrls(urls: List<String>) {
        bonjourUrls = urls
        val next = (bonjourUrls + tsnetProxyUrls).distinct()
        if (next != _combinedUrls.value) {
            logRuntimeEvent("DISCOVERY", "bonjour urls updated count=${urls.size} urls=${urls.take(4).joinToString(",") { redactUrlForLog(it) }}")
        }
        _combinedUrls.value = next
    }

    internal fun prioritizeLocalHostEndpoints(
        hosts: List<PairedHost>,
        localHubId: String?,
        localLoopbackUrl: String?,
    ): List<PairedHost> {
        if (localHubId.isNullOrBlank() || localLoopbackUrl.isNullOrBlank()) return hosts
        return hosts.map { host ->
            if (host.hubId == localHubId) {
                host.copy(endpoints = (listOf(localLoopbackUrl) + host.endpoints).distinct().take(8))
            } else {
                host
            }
        }
    }

    internal fun buildCandidateUrls(
        activeHostId: String?,
        pairedHosts: List<PairedHost>,
        localHubId: String?,
        localLoopbackUrl: String?,
        tunnelUrls: List<String>,
        combinedDiscoveredUrls: List<String>,
        lastGoodUrl: String?,
        savedRelayUrls: List<String>,
        isDevPreview: Boolean = false,
        devHubFallbackUrl: String? = null,
    ): List<String> {
        val loopback = localLoopbackUrl?.takeIf { it.isNotBlank() }
        if (isDevPreview) {
            val localHostEndpoints = localHubId?.let { id ->
                pairedHosts.firstOrNull { it.hubId == id }?.endpoints
            }.orEmpty().filter { url ->
                val lower = url.lowercase()
                (lower.startsWith("https://127.0.0.1:") || lower.startsWith("https://localhost:")) &&
                    !lower.endsWith(":$DEFAULT_PROD_HUB_PORT") &&
                    !lower.contains(":$DEFAULT_PROD_HUB_PORT/")
            }
            val safeFallback = devHubFallbackUrl?.trim()?.takeIf { it.isNotEmpty() }
            return (listOfNotNull(loopback) + localHostEndpoints + listOfNotNull(safeFallback)).distinct()
        }
        val activeHostEndpoints = activeHostId?.let { id ->
            pairedHosts.firstOrNull { it.hubId == id }?.endpoints
        }.orEmpty()
        val ordered = if (loopback != null && (activeHostId == null || activeHostId == localHubId)) {
            listOf(loopback) +
                activeHostEndpoints +
                tunnelUrls +
                combinedDiscoveredUrls +
                listOfNotNull(lastGoodUrl) +
                savedRelayUrls +
                listOf("https://127.0.0.1:$DEFAULT_PROD_HUB_PORT")
        } else {
            activeHostEndpoints +
                listOfNotNull(localLoopbackUrl) +
                tunnelUrls +
                combinedDiscoveredUrls +
                listOfNotNull(lastGoodUrl) +
                savedRelayUrls +
                listOf("https://127.0.0.1:$DEFAULT_PROD_HUB_PORT")
        }
        return ordered.distinct()
    }

    fun isRemoteTunnelEndpoint(baseUrl: String, hubId: String? = null): Boolean = synchronized(stateLock) {
        val cleanHubId = hubId?.trim().orEmpty()
        if (cleanHubId.isNotEmpty() && !localMacHubId.isNullOrBlank()) {
            return@synchronized cleanHubId != localMacHubId
        }
        val trimmed = baseUrl.trim()
        if (trimmed.isEmpty()) return@synchronized false
        val port = trimmed.substringAfter("127.0.0.1:", "").substringBefore('/').toIntOrNull()
            ?: trimmed.substringAfter("localhost:", "").substringBefore('/').toIntOrNull()
        if (port != null) {
            if (port in tsnetProxyPorts) return@synchronized true
            if (sshTunnelProcesses.values.any { it.first == port }) return@synchronized true
        }
        false
    }

    fun candidateUrls(): List<String> = synchronized(stateLock) {
        val tunnelUrls = if (isDevPreviewMode) {
            emptyList()
        } else {
            sshTunnelProcesses.values.map { "https://127.0.0.1:${it.first}" }
        }
        buildCandidateUrls(
            activeHostId = persisted.activeHostId,
            pairedHosts = persisted.pairedHosts,
            localHubId = localMacHubId,
            localLoopbackUrl = localMacLoopbackUrl,
            tunnelUrls = tunnelUrls,
            combinedDiscoveredUrls = if (isDevPreviewMode) emptyList() else _combinedUrls.value,
            lastGoodUrl = persisted.lastGoodUrl,
            savedRelayUrls = if (isDevPreviewMode) emptyList() else persisted.savedRelayUrls,
            isDevPreview = isDevPreviewMode,
            devHubFallbackUrl = if (isDevPreviewMode) resolveDevHubFallbackUrl() else null,
        )
    }

    fun startBonjourDiscovery() {
        if (isDevPreviewMode) {
            logRuntimeEvent("DISCOVERY", "bonjour discovery disabled in dev preview mode")
            return
        }
        val dnsSd = File("/usr/bin/dns-sd")
        if (!dnsSd.canExecute()) return
        if (dnsSdBrowseProc?.isAlive == true) return
        Thread {
            runCatching {
                val proc = ProcessBuilder(dnsSd.absolutePath, "-B", "_lework._tcp", "local.")
                    .redirectErrorStream(true)
                    .start()
                dnsSdBrowseProc = proc
                val seenInstances = mutableSetOf<String>()
                proc.inputStream.bufferedReader().forEachLine { line ->
                    // Format: Timestamp  A/R Flags if domain serviceType instanceName
                    if (line.contains("_lework._tcp.") && line.contains(" Add ")) {
                        val instance = line.substringAfter("_lework._tcp.").trim()
                        if (instance.isNotEmpty() && seenInstances.add(instance)) {
                            resolveDnsSdInstance(dnsSd.absolutePath, instance)
                        }
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun resolveDnsSdInstance(dnsSdBin: String, instance: String) {
        Thread {
            runCatching {
                val p = ProcessBuilder(dnsSdBin, "-L", instance, "_lework._tcp", "local.")
                    .redirectErrorStream(true)
                    .start()
                val found = mutableListOf<String>()
                var port = 64450
                val readerThread = Thread {
                    runCatching {
                        p.inputStream.bufferedReader().forEachLine { l ->
                            val reachMatch = Regex("can be reached at ([^:\\s]+):(\\d+)").find(l)
                            if (reachMatch != null) {
                                val host = reachMatch.groupValues[1].trimEnd('.')
                                val parsedPort = reachMatch.groupValues[2].toIntOrNull() ?: 64450
                                port = parsedPort
                                if (host.isNotEmpty()) {
                                    found.add("https://$host:$parsedPort")
                                }
                            }
                            val ipsMatch = Regex("\\bips=([^\\s]+)").find(l)
                            if (ipsMatch != null) {
                                for (ip in ipsMatch.groupValues[1].split(',')) {
                                    val clean = ip.trim()
                                    if (clean.isNotEmpty()) {
                                        found.add("https://$clean:$port")
                                    }
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                p.waitFor(1_800, TimeUnit.MILLISECONDS)
                runCatching { p.destroy() }
                readerThread.join(300)
                if (found.isNotEmpty()) {
                    updateBonjourUrls((found + bonjourUrls).distinct())
                }
            }
        }.apply { isDaemon = true }.start()
    }

    // --- Persistence accessors ---
    fun loadLastGoodUrl(): String? = synchronized(stateLock) { persisted.lastGoodUrl }
    fun saveLastGoodUrl(url: String?) = synchronized(stateLock) {
        persisted = persisted.copy(lastGoodUrl = url?.takeIf { it.isNotBlank() })
        persistLocked()
    }

    fun loadRelayUrls(): List<String> = synchronized(stateLock) { persisted.savedRelayUrls }
    fun saveRelayUrls(urls: List<String>) = synchronized(stateLock) {
        persisted = persisted.copy(
            savedRelayUrls = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct(),
        )
        persistLocked()
    }

    fun loadAccessToken(): String? = synchronized(stateLock) { persisted.savedToken }
    fun loadAuthUserName(): String? = synchronized(stateLock) { persisted.savedUserName }
    fun saveAuthSession(token: String?, userName: String?) = synchronized(stateLock) {
        persisted = if (token.isNullOrBlank()) {
            persisted.copy(savedToken = null, savedUserName = null)
        } else {
            persisted.copy(savedToken = token, savedUserName = userName ?: "Owner")
        }
        persistLocked()
    }

    fun loadPrefs(): SavedSessionPrefs = synchronized(stateLock) { persisted.savedPrefs }
    fun savePrefs(prefs: SavedSessionPrefs) = synchronized(stateLock) {
        persisted = persisted.copy(savedPrefs = prefs)
        persistLocked()
    }

    fun loadDesktopSidebarWidthDp(): Float? = synchronized(stateLock) { persisted.desktopSidebarWidthDp }
    fun saveDesktopSidebarWidthDp(widthDp: Float?) = synchronized(stateLock) {
        val normalized = widthDp?.takeIf { it.isFinite() }
        if (persisted.desktopSidebarWidthDp == normalized) return@synchronized
        persisted = persisted.copy(desktopSidebarWidthDp = normalized)
        persistLocked()
    }

    fun loadPins(): Set<String> = synchronized(stateLock) { persisted.pinnedFingerprints }
    fun savePins(pins: Set<String>) = synchronized(stateLock) {
        persisted = persisted.copy(pinnedFingerprints = pins)
        persistLocked()
    }

    fun loadTsnetEnabled(): Boolean = synchronized(stateLock) { persisted.tsnetEnabled }
    fun saveTsnetEnabled(enabled: Boolean, controlUrl: String?) = synchronized(stateLock) {
        persisted = persisted.copy(
            tsnetEnabled = enabled,
            tsnetControlUrl = if (controlUrl != null) controlUrl.ifBlank { null } else persisted.tsnetControlUrl,
        )
        persistLocked()
    }
    fun loadTsnetControlUrl(): String? = synchronized(stateLock) { persisted.tsnetControlUrl }

    fun loadPairedHosts(): List<PairedHost> = synchronized(stateLock) { persisted.pairedHosts }
    fun savePairedHosts(hosts: List<PairedHost>) = synchronized(stateLock) {
        persisted = persisted.copy(
            pairedHosts = prioritizeLocalHostEndpoints(hosts, localMacHubId, localMacLoopbackUrl),
        )
        persistLocked()
    }

    fun loadActiveHostId(): String? = synchronized(stateLock) { persisted.activeHostId }
    fun saveActiveHostId(hubId: String?) = synchronized(stateLock) {
        persisted = persisted.copy(activeHostId = hubId?.takeIf { it.isNotBlank() })
        persistLocked()
    }

    fun loadHostToken(hubId: String): String? = synchronized(stateLock) { persisted.hostTokens[hubId] }
    fun saveHostToken(hubId: String, token: String?) = synchronized(stateLock) {
        val next = persisted.hostTokens.toMutableMap()
        if (token.isNullOrBlank()) next.remove(hubId) else next[hubId] = token
        persisted = persisted.copy(hostTokens = next)
        persistLocked()
    }

    // --- OS Clipboard & Browser ---
    fun openExternalUrl(url: String) {
        logRuntimeEvent("EXTERNAL_URL", "open ${redactUrlForLog(url)}")
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI(url))
                return
            }
        }
        runCatching {
            ProcessBuilder("open", url).start()
        }
    }

    private fun resolveExistingLocalFile(path: String): File? {
        val raw = path.trim()
        if (raw.isEmpty()) return null
        val expanded = when {
            raw == "~" -> System.getProperty("user.home").orEmpty()
            raw.startsWith("~/") -> File(System.getProperty("user.home").orEmpty(), raw.removePrefix("~/")).path
            else -> raw
        }
        if (expanded.isEmpty()) return null
        return runCatching { File(expanded).canonicalFile }.getOrNull()?.takeIf { it.isFile }
    }

    fun canOpenLocalFileExternally(path: String): Boolean = resolveExistingLocalFile(path) != null

    fun openLocalFileExternally(path: String): Boolean {
        val file = resolveExistingLocalFile(path) ?: return false
        logRuntimeEvent("LOCAL_FILE", "openExternal name=${file.name}")
        val openedByDesktop = runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(file)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (openedByDesktop) return true
        return runCatching {
            ProcessBuilder("open", file.absolutePath).start()
            true
        }.getOrDefault(false)
    }

    private const val EXTERNAL_APPS_CACHE_TTL_MS = 30_000L
    @Volatile
    private var cachedExternalApps: List<ExternalAppOption> = emptyList()
    @Volatile
    private var cachedExternalAppsAtMs: Long = 0L

    private fun resolveExistingLocalPath(path: String): File? {
        val raw = path.trim()
        if (raw.isEmpty()) return null
        val expanded = when {
            raw == "~" -> System.getProperty("user.home").orEmpty()
            raw.startsWith("~/") -> File(System.getProperty("user.home").orEmpty(), raw.removePrefix("~/")).path
            else -> raw
        }
        if (expanded.isEmpty()) return null
        return runCatching { File(expanded).canonicalFile }.getOrNull()?.takeIf { it.exists() }
    }

    private fun macAppExists(bundleName: String): Boolean {
        val home = System.getProperty("user.home").orEmpty()
        val candidates = listOf(
            File("/Applications/$bundleName"),
            File("/System/Applications/$bundleName"),
            File("/System/Applications/Utilities/$bundleName"),
            if (home.isNotBlank()) File(home, "Applications/$bundleName") else null,
        )
        return candidates.any { it != null && it.exists() }
    }

    private fun findFirstExecutable(paths: List<String>): String? =
        paths.firstOrNull { p ->
            val f = File(p)
            f.isFile && f.canExecute()
        }

    fun detectInstalledExternalApps(): List<ExternalAppOption> {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        if (!osName.contains("mac")) return emptyList()
        val now = System.currentTimeMillis()
        if (cachedExternalApps.isNotEmpty() && now - cachedExternalAppsAtMs < EXTERNAL_APPS_CACHE_TTL_MS) {
            return cachedExternalApps
        }
        val detected = buildList {
            if (macAppExists("Cursor.app")) add(ExternalAppOption("cursor", "Cursor"))
            if (macAppExists("Visual Studio Code.app")) add(ExternalAppOption("vscode", "VS Code"))
            if (macAppExists("Xcode.app")) add(ExternalAppOption("xcode", "Xcode"))
            if (macAppExists("Rex.app")) add(ExternalAppOption("rex", "Rex"))
            if (macAppExists("iTerm.app")) add(ExternalAppOption("iterm", "iTerm2"))
            if (macAppExists("Terminal.app")) add(ExternalAppOption("terminal", "终端 (Terminal)"))
            add(ExternalAppOption("finder", "访达 (Finder)"))
        }
        cachedExternalApps = detected
        cachedExternalAppsAtMs = now
        return detected
    }

    fun canOpenPathInExternalApp(path: String): Boolean = resolveExistingLocalPath(path) != null

    fun openPathInExternalApp(path: String, appId: String, lineNumber: Int? = null): Boolean {
        val target = resolveExistingLocalPath(path) ?: return false
        val targetDir = if (target.isDirectory) target else (target.parentFile ?: target)
        val home = System.getProperty("user.home").orEmpty()
        val cmd: List<String> = when (appId) {
            "cursor" -> {
                val cli = if (lineNumber != null && target.isFile) {
                    findFirstExecutable(
                        listOfNotNull(
                            "/Applications/Cursor.app/Contents/Resources/app/bin/cursor",
                            home.takeIf { it.isNotBlank() }?.let { "$it/Applications/Cursor.app/Contents/Resources/app/bin/cursor" },
                            "/opt/homebrew/bin/cursor",
                            "/usr/local/bin/cursor",
                        ),
                    )
                } else {
                    null
                }
                if (cli != null && lineNumber != null) {
                    listOf(cli, "--goto", "${target.absolutePath}:$lineNumber")
                } else {
                    listOf("open", "-a", "Cursor", target.absolutePath)
                }
            }
            "vscode" -> {
                val cli = if (lineNumber != null && target.isFile) {
                    findFirstExecutable(
                        listOfNotNull(
                            "/Applications/Visual Studio Code.app/Contents/Resources/app/bin/code",
                            home.takeIf { it.isNotBlank() }?.let { "$it/Applications/Visual Studio Code.app/Contents/Resources/app/bin/code" },
                            "/opt/homebrew/bin/code",
                            "/usr/local/bin/code",
                        ),
                    )
                } else {
                    null
                }
                if (cli != null && lineNumber != null) {
                    listOf(cli, "--goto", "${target.absolutePath}:$lineNumber")
                } else {
                    listOf("open", "-a", "Visual Studio Code", target.absolutePath)
                }
            }
            "xcode" -> listOf("open", "-a", "Xcode", target.absolutePath)
            "rex" -> listOf("open", "-a", "Rex", targetDir.absolutePath)
            "iterm" -> listOf("open", "-a", "iTerm", targetDir.absolutePath)
            "terminal" -> listOf("open", "-a", "Terminal", targetDir.absolutePath)
            "finder" -> if (target.isFile) {
                listOf("open", "-R", target.absolutePath)
            } else {
                listOf("open", target.absolutePath)
            }
            else -> return false
        }
        logRuntimeEvent("EXTERNAL_APP", "launch app=$appId target=${target.name} line=${lineNumber ?: "-"}")
        return runCatching {
            ProcessBuilder(cmd).start()
            true
        }.getOrDefault(false)
    }

    fun copyToClipboard(text: String): Boolean =
        runCatching {
            val selection = StringSelection(text)
            Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, selection)
        }.isSuccess

    fun copyRichHtmlAndTextToClipboard(plainText: String, html: String): Boolean =
        runCatching {
            val htmlStringFlavor = DataFlavor("text/html;class=java.lang.String;charset=utf-8")
            val htmlStreamFlavor = DataFlavor("text/html;class=java.io.InputStream;charset=utf-8")
            val flavors = arrayOf(
                htmlStringFlavor,
                htmlStreamFlavor,
                DataFlavor.stringFlavor,
            )
            val transferable = object : Transferable {
                override fun getTransferDataFlavors(): Array<DataFlavor> = flavors

                override fun isDataFlavorSupported(flavor: DataFlavor): Boolean =
                    flavor.equals(DataFlavor.stringFlavor) ||
                        (flavor.primaryType == "text" && flavor.subType == "html" &&
                            (flavor.representationClass == String::class.java ||
                                flavor.representationClass == InputStream::class.java))

                override fun getTransferData(flavor: DataFlavor): Any = when {
                    flavor.equals(DataFlavor.stringFlavor) -> plainText
                    flavor.primaryType == "text" && flavor.subType == "html" &&
                        flavor.representationClass == String::class.java -> html
                    flavor.primaryType == "text" && flavor.subType == "html" &&
                        flavor.representationClass == InputStream::class.java ->
                        ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
                    else -> throw UnsupportedFlavorException(flavor)
                }
            }
            Toolkit.getDefaultToolkit().systemClipboard.setContents(transferable, null)
        }.isSuccess

    fun readFromClipboard(): String? = runCatching {
        val cb = Toolkit.getDefaultToolkit().systemClipboard
        if (cb.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
            (cb.getData(DataFlavor.stringFlavor) as? String)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
    }.getOrNull()

    private const val MAX_RAW_IMAGE_BYTES = 15 * 1024 * 1024
    private val CLIPBOARD_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "tiff", "tif")
    private val WEB_SAFE_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
    private val PREFERRED_CLIPBOARD_IMAGE_MIMES = listOf(
        "image/png",
        "image/webp",
        "image/jpeg",
        "image/gif",
        "image/tiff",
    )

    fun readImagesFromClipboard(maxCount: Int = 4): List<PickedImagePayload> = runCatching {
        val limit = maxCount.coerceIn(1, 4)
        val transferable = Toolkit.getDefaultToolkit().systemClipboard.getContents(null) ?: return emptyList()
        extractImagesFromTransferable(transferable, limit)
    }.getOrDefault(emptyList())

    internal fun extractImagesFromTransferable(
        transferable: Transferable,
        maxCount: Int = 4,
    ): List<PickedImagePayload> {
        val limit = maxCount.coerceIn(1, 4)

        // Priority 1: Copied image file(s) from Finder / file manager
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val rawFiles = runCatching {
                transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>
            }.getOrNull().orEmpty()
            val imageFiles = rawFiles
                .filterIsInstance<File>()
                .filter { file -> file.isFile && file.extension.lowercase() in CLIPBOARD_IMAGE_EXTENSIONS }
            if (imageFiles.isNotEmpty()) {
                val encoded = mutableListOf<PickedImagePayload>()
                for (file in imageFiles) {
                    if (encoded.size >= limit) break
                    encodePickedImageFile(file)?.let { encoded.add(it) }
                }
                if (encoded.isNotEmpty()) return encoded
            }
        }

        // Priority 2: In-memory bitmap / macOS screenshot / browser "Copy Image"
        if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
            val awtImg = runCatching {
                transferable.getTransferData(DataFlavor.imageFlavor) as? AwtImage
            }.getOrNull()
            if (awtImg != null) {
                val pngBytes = awtImageToPngBytes(awtImg)
                if (pngBytes != null) {
                    val payload = encodePickedImageBytes(
                        rawBytes = pngBytes,
                        fileName = "clipboard-${System.currentTimeMillis()}.png",
                        rawMime = "image/png",
                    )
                    if (payload != null) return listOf(payload)
                }
            }
        }

        // Priority 3: Direct image/* MIME stream / byte-array flavors (Electron, Chromium, native apps)
        val imageFlavors = runCatching { transferable.transferDataFlavors.toList() }
            .getOrDefault(emptyList())
            .filter { flavor ->
                val primary = runCatching { flavor.primaryType }.getOrNull()
                primary.equals("image", ignoreCase = true) &&
                    (InputStream::class.java.isAssignableFrom(flavor.representationClass) ||
                        flavor.representationClass == ByteArray::class.java)
            }
            .sortedBy { flavor ->
                val mime = "${flavor.primaryType}/${flavor.subType}".lowercase()
                val idx = PREFERRED_CLIPBOARD_IMAGE_MIMES.indexOf(mime)
                if (idx >= 0) idx else PREFERRED_CLIPBOARD_IMAGE_MIMES.size
            }

        for (flavor in imageFlavors) {
            val mime = "${flavor.primaryType}/${flavor.subType}".lowercase()
            val rawBytes = readTransferFlavorBytes(transferable, flavor, MAX_RAW_IMAGE_BYTES) ?: continue
            val ext = when (mime) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/jpeg", "image/jpg" -> "jpg"
                else -> "png"
            }
            val payload = encodePickedImageBytes(
                rawBytes = rawBytes,
                fileName = "clipboard-${System.currentTimeMillis()}.$ext",
                rawMime = mime,
            )
            if (payload != null) return listOf(payload)
        }

        return emptyList()
    }

    private fun resolveAwtImageDimensions(img: AwtImage): Pair<Int, Int>? {
        if (img is BufferedImage) {
            return if (img.width > 0 && img.height > 0) img.width to img.height else null
        }
        var w = img.getWidth(null)
        var h = img.getHeight(null)
        if (w <= 0 || h <= 0) {
            val icon = runCatching { ImageIcon(img) }.getOrNull()
            if (icon != null) {
                w = icon.iconWidth
                h = icon.iconHeight
            }
        }
        return if (w > 0 && h > 0) w to h else null
    }

    private fun awtImageToPngBytes(image: AwtImage): ByteArray? = runCatching {
        val resolved: AwtImage = if (image is MultiResolutionImage) {
            val variants = runCatching { image.resolutionVariants }.getOrNull().orEmpty()
            variants.maxByOrNull { variant ->
                val dims = resolveAwtImageDimensions(variant)
                if (dims != null) dims.first.toLong() * dims.second.toLong() else 0L
            } ?: image
        } else {
            image
        }

        val (w, h) = resolveAwtImageDimensions(resolved) ?: return@runCatching null
        if (w > 16_384 || h > 16_384) return@runCatching null

        val buffered = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val graphics = buffered.createGraphics()
        try {
            graphics.drawImage(resolved, 0, 0, w, h, null)
        } finally {
            graphics.dispose()
        }

        val baos = ByteArrayOutputStream()
        if (!ImageIO.write(buffered, "png", baos)) return@runCatching null
        baos.toByteArray().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun readTransferFlavorBytes(
        transferable: Transferable,
        flavor: DataFlavor,
        maxBytes: Int,
    ): ByteArray? = runCatching {
        when (val data = transferable.getTransferData(flavor)) {
            is ByteArray -> data.takeIf { it.isNotEmpty() && it.size <= maxBytes }
            is InputStream -> data.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
            else -> null
        }
    }.getOrNull()

    private fun convertToPngWithImageIo(rawBytes: ByteArray): ByteArray? = runCatching {
        val buffered = ImageIO.read(ByteArrayInputStream(rawBytes)) ?: return@runCatching null
        val baos = ByteArrayOutputStream()
        if (!ImageIO.write(buffered, "png", baos)) return@runCatching null
        baos.toByteArray().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun convertHeicViaSips(file: File): ByteArray? {
        val sips = File("/usr/bin/sips")
        if (!sips.canExecute()) return null
        val tmpOut = runCatching { File.createTempFile("lework-clip-", ".png") }.getOrNull() ?: return null
        return try {
            val proc = ProcessBuilder(
                sips.absolutePath,
                "-s",
                "format",
                "png",
                file.absolutePath,
                "--out",
                tmpOut.absolutePath,
            ).redirectErrorStream(true).start()
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                runCatching { proc.destroyForcibly() }
                return null
            }
            if (proc.exitValue() != 0 || !tmpOut.isFile || tmpOut.length() <= 0 || tmpOut.length() > MAX_RAW_IMAGE_BYTES) {
                return null
            }
            tmpOut.readBytes().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tmpOut.delete() }
        }
    }

    // --- Native Image File Picker ---
    fun pickImages(maxCount: Int, onResult: (List<PickedImagePayload>) -> Unit) {
        Thread {
            val pickedFiles = runCatching {
                val dialog = FileDialog(null as Frame?, "选择要发送的图片", FileDialog.LOAD).apply {
                    isMultipleMode = maxCount > 1
                    setFilenameFilter { _, name ->
                        val lower = name.lowercase()
                        lower.endsWith(".png") ||
                            lower.endsWith(".jpg") ||
                            lower.endsWith(".jpeg") ||
                            lower.endsWith(".webp") ||
                            lower.endsWith(".gif")
                    }
                }
                dialog.isVisible = true
                dialog.files?.toList().orEmpty()
            }.getOrDefault(emptyList())

            val payloads = pickedFiles
                .take(maxCount.coerceIn(1, 4))
                .mapNotNull { file -> encodePickedImageFile(file) }
            onResult(payloads)
        }.apply { isDaemon = true }.start()
    }

    // --- Native Local Directory Picker (macOS Finder NSOpenPanel / Swing fallback) ---
    private val directoryDialogLock = Any()

    fun pickLocalDirectory(initialPath: String? = null, onResult: (String?) -> Unit) {
        Thread {
            val isMac = System.getProperty("os.name").orEmpty().lowercase().contains("mac")
            val pickedPath = runCatching {
                val initDir = initialPath
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { File(it) }
                    ?.takeIf { it.isDirectory }
                if (isMac) {
                    synchronized(directoryDialogLock) {
                        val prevProp = System.getProperty("apple.awt.fileDialogForDirectories")
                        try {
                            System.setProperty("apple.awt.fileDialogForDirectories", "true")
                            val dialog = FileDialog(null as Frame?, "选择项目目录", FileDialog.LOAD).apply {
                                if (initDir != null) {
                                    directory = initDir.absolutePath
                                }
                            }
                            dialog.isVisible = true
                            val dir = dialog.directory
                            val file = dialog.file
                            if (!dir.isNullOrBlank() && !file.isNullOrBlank()) {
                                File(dir, file).canonicalPath
                            } else {
                                null
                            }
                        } finally {
                            if (prevProp == null) {
                                System.clearProperty("apple.awt.fileDialogForDirectories")
                            } else {
                                System.setProperty("apple.awt.fileDialogForDirectories", prevProp)
                            }
                        }
                    }
                } else {
                    val chooser = JFileChooser(initDir ?: File(System.getProperty("user.home"))).apply {
                        dialogTitle = "选择项目目录"
                        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                        isAcceptAllFileFilterUsed = false
                    }
                    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                        chooser.selectedFile?.canonicalPath
                    } else {
                        null
                    }
                }
            }.getOrNull()
            onResult(pickedPath)
        }.apply { isDaemon = true }.start()
    }

    // --- Native General File Picker (Documents, PDF, Code, Logs, etc.) ---
    fun pickFiles(maxCount: Int, onResult: (FilePickOutcome) -> Unit) {
        Thread {
            val pickedFiles = runCatching {
                val dialog = FileDialog(null as Frame?, "选择要附带的文件", FileDialog.LOAD).apply {
                    isMultipleMode = maxCount > 1
                }
                dialog.isVisible = true
                dialog.files?.toList().orEmpty()
            }.getOrDefault(emptyList())

            onResult(encodePickedLocalFiles(pickedFiles, maxCount))
        }.apply { isDaemon = true }.start()
    }

    internal fun encodePickedLocalFiles(files: List<File>, maxCount: Int = MAX_ATTACHED_FILES): FilePickOutcome {
        val rasterExts = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "tiff", "tif")
        val out = mutableListOf<PickedFilePayload>()
        var skippedOversized = 0
        var skippedUnreadable = 0

        for (file in files.take(maxCount.coerceIn(1, MAX_ATTACHED_FILES))) {
            if (!file.isFile || !file.canRead()) {
                skippedUnreadable++
                continue
            }
            val ext = file.extension.lowercase()
            if (ext in rasterExts) {
                val img = encodePickedImageFile(file)
                if (img != null) {
                    out.add(
                        PickedFilePayload(
                            fileName = img.fileName,
                            mimeType = img.mimeType,
                            dataBase64 = img.dataBase64,
                            sizeBytes = (img.dataBase64.length * 3L) / 4L,
                            thumbnailBase64 = img.thumbnailBase64,
                            isImage = true,
                        ),
                    )
                    continue
                }
            }
            val len = file.length()
            if (len > MAX_ATTACHED_FILE_BYTES) {
                skippedOversized++
                continue
            }
            val rawBytes = runCatching { file.readBytes() }.getOrNull()
            if (rawBytes == null) {
                skippedUnreadable++
                continue
            }
            if (rawBytes.size.toLong() > MAX_ATTACHED_FILE_BYTES) {
                skippedOversized++
                continue
            }
            val cleanName = file.name.trim().ifEmpty { "file.bin" }.take(180)
            out.add(
                PickedFilePayload(
                    fileName = cleanName,
                    mimeType = inferMimeTypeFromFileName(cleanName),
                    dataBase64 = Base64.encode(rawBytes),
                    sizeBytes = rawBytes.size.toLong(),
                    isImage = false,
                ),
            )
        }
        return FilePickOutcome(
            files = out,
            skippedOversizedCount = skippedOversized,
            skippedUnreadableCount = skippedUnreadable,
        )
    }

    private fun encodePickedImageFile(file: File): PickedImagePayload? = runCatching {
        if (!file.isFile || file.length() <= 0 || file.length() > MAX_RAW_IMAGE_BYTES) return null
        val rawBytes = file.readBytes()
        val ext = file.extension.lowercase()
        val rawMime = when (ext) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "tiff", "tif" -> "image/tiff"
            "heic" -> "image/heic"
            else -> "image/jpeg"
        }
        encodePickedImageBytes(rawBytes, file.name, rawMime) ?: if (ext == "heic") {
            val pngBytes = convertHeicViaSips(file) ?: return null
            encodePickedImageBytes(pngBytes, "${file.nameWithoutExtension}.png", "image/png")
        } else {
            null
        }
    }.getOrNull()

    internal fun encodePickedImageBytes(
        rawBytes: ByteArray,
        fileName: String,
        rawMime: String,
    ): PickedImagePayload? = runCatching {
        if (rawBytes.isEmpty() || rawBytes.size > MAX_RAW_IMAGE_BYTES) return null

        var effectiveBytes = rawBytes
        var effectiveMime = rawMime.lowercase().trim().let {
            if (it == "image/jpg") "image/jpeg" else it
        }
        val skiaImg = runCatching { SkiaImage.makeFromEncoded(effectiveBytes) }.getOrNull() ?: run {
            val pngFallback = convertToPngWithImageIo(effectiveBytes) ?: return null
            effectiveBytes = pngFallback
            effectiveMime = "image/png"
            SkiaImage.makeFromEncoded(effectiveBytes)
        }

        try {
            val thumbB64 = runCatching {
                val maxThumb = 220
                val scale = minOf(maxThumb.toFloat() / skiaImg.width.toFloat(), maxThumb.toFloat() / skiaImg.height.toFloat(), 1f)
                val tw = (skiaImg.width * scale).toInt().coerceAtLeast(1)
                val th = (skiaImg.height * scale).toInt().coerceAtLeast(1)
                val surface = SkiaSurface.makeRaster(ImageInfo.makeN32Premul(tw, th))
                try {
                    surface.canvas.drawImageRect(
                        skiaImg,
                        Rect.makeWH(skiaImg.width.toFloat(), skiaImg.height.toFloat()),
                        Rect.makeWH(tw.toFloat(), th.toFloat()),
                    )
                    val snapshot = surface.makeImageSnapshot()
                    try {
                        val encoded = snapshot.encodeToData(EncodedImageFormat.JPEG, 72)
                            ?: snapshot.encodeToData(EncodedImageFormat.PNG)
                        if (encoded != null) {
                            try {
                                Base64.encode(encoded.bytes)
                            } finally {
                                encoded.close()
                            }
                        } else {
                            null
                        }
                    } finally {
                        snapshot.close()
                    }
                } finally {
                    surface.close()
                }
            }.getOrNull()

            // Downscale oversized images (or normalize non-web MIME formats) so base64 stays comfortably within protocol 1MB limit
            val isWebMime = effectiveMime in WEB_SAFE_IMAGE_MIMES
            fun renderScaledSnapshot(maxDim: Int): SkiaImage {
                val scale = minOf(maxDim.toFloat() / skiaImg.width.toFloat(), maxDim.toFloat() / skiaImg.height.toFloat(), 1f)
                val w = (skiaImg.width * scale).toInt().coerceAtLeast(1)
                val h = (skiaImg.height * scale).toInt().coerceAtLeast(1)
                val surface = SkiaSurface.makeRaster(ImageInfo.makeN32Premul(w, h))
                return try {
                    surface.canvas.drawImageRect(
                        skiaImg,
                        Rect.makeWH(skiaImg.width.toFloat(), skiaImg.height.toFloat()),
                        Rect.makeWH(w.toFloat(), h.toFloat()),
                    )
                    surface.makeImageSnapshot()
                } finally {
                    surface.close()
                }
            }

            val (finalMime, finalBytes) = if (isWebMime && effectiveBytes.size <= 700_000) {
                effectiveMime to effectiveBytes
            } else if (!isWebMime && effectiveBytes.size <= 700_000) {
                val snapshot = renderScaledSnapshot(1600)
                try {
                    val pngData = snapshot.encodeToData(EncodedImageFormat.PNG)
                    val pngBytes = if (pngData != null) {
                        try {
                            pngData.bytes
                        } finally {
                            pngData.close()
                        }
                    } else {
                        null
                    }
                    if (pngBytes != null && pngBytes.size <= 700_000) {
                        "image/png" to pngBytes
                    } else {
                        val jpgData = snapshot.encodeToData(EncodedImageFormat.JPEG, 82) ?: return null
                        val jpgBytes = try {
                            jpgData.bytes
                        } finally {
                            jpgData.close()
                        }
                        "image/jpeg" to jpgBytes
                    }
                } finally {
                    snapshot.close()
                }
            } else {
                var encodedBytes: ByteArray? = null
                var lastDim = -1
                var cachedSnapshot: SkiaImage? = null
                try {
                    for ((dim, quality) in listOf(1600 to 82, 1600 to 65, 1280 to 58, 1024 to 48)) {
                        val snap = if (dim == lastDim && cachedSnapshot != null) {
                            cachedSnapshot
                        } else {
                            cachedSnapshot?.close()
                            cachedSnapshot = null
                            lastDim = dim
                            renderScaledSnapshot(dim).also { cachedSnapshot = it }
                        }
                        val dataObj = snap.encodeToData(EncodedImageFormat.JPEG, quality) ?: continue
                        val candidate = try {
                            dataObj.bytes
                        } finally {
                            dataObj.close()
                        }
                        encodedBytes = candidate
                        if (candidate.size <= 700_000) break
                    }
                } finally {
                    cachedSnapshot?.close()
                }
                val finalJpg = encodedBytes ?: return null
                "image/jpeg" to finalJpg
            }

            val cleanName = fileName.trim().ifEmpty { "clipboard.png" }.take(120)
            PickedImagePayload(
                fileName = cleanName,
                mimeType = finalMime,
                dataBase64 = Base64.encode(finalBytes),
                thumbnailBase64 = thumbB64,
            )
        } finally {
            skiaImg.close()
        }
    }.getOrNull()

    // --- SSH Config Discovery & One-Click Remote Devbox Pairing ---
    fun listSshConfigHosts(): List<String> = runCatching {
        val sshCfg = File(System.getProperty("user.home"), ".ssh/config")
        if (!sshCfg.isFile) return@runCatching emptyList()
        parseSshConfigHosts(sshCfg.readText())
    }.getOrDefault(emptyList())

    internal fun parseSshConfigHosts(configText: String): List<String> {
        val results = mutableListOf<String>()
        var currentAliases = emptyList<String>()
        var currentUser: String? = null
        var currentHostName: String? = null

        fun isGitForgeHost(raw: String): Boolean {
            val lower = raw.trim().lowercase()
            if (lower.isEmpty()) return false
            if (FORGE_HOST_PATTERNS.any { lower == it || lower.endsWith(".$it") }) return true
            if (FORGE_HOST_PREFIXES.any { lower.startsWith(it) && lower.length > it.length }) return true
            return false
        }

        fun flushBlock() {
            if (currentAliases.isEmpty()) return
            val isGitUser = currentUser?.equals("git", ignoreCase = true) == true
            val isForgeHostName = currentHostName?.let(::isGitForgeHost) == true
            if (!isGitUser && !isForgeHostName) {
                for (alias in currentAliases) {
                    if (isGitForgeHost(alias)) continue
                    if (SSH_TARGET_REGEX.matches(alias) && alias !in results) {
                        results.add(alias)
                    }
                }
            }
            currentAliases = emptyList()
            currentUser = null
            currentHostName = null
        }

        configText.lineSequence().forEach { rawLine ->
            val trimmed = rawLine.substringBefore('#').trim()
            if (trimmed.isEmpty()) return@forEach
            val parts = trimmed.split(Regex("[\\s=]+"), limit = 2)
            if (parts.size < 2) return@forEach
            val key = parts[0].lowercase()
            val value = parts[1].trim()
            when (key) {
                "host" -> {
                    flushBlock()
                    currentAliases = value
                        .split(Regex("\\s+"))
                        .filter { it.isNotEmpty() && !it.contains('*') && !it.contains('?') && !it.startsWith('!') }
                }
                "match" -> flushBlock()
                "user" -> if (currentUser == null) currentUser = value
                "hostname" -> if (currentHostName == null) currentHostName = value
            }
        }
        flushBlock()
        return results.take(8)
    }

    suspend fun requestSshPairingLink(rawTarget: String): Result<String> = withContext(Dispatchers.IO) {
        val clean = rawTarget.trim()
        if (clean.isEmpty() || clean.startsWith("-") || !SSH_TARGET_REGEX.matches(clean)) {
            return@withContext Result.failure(IllegalArgumentException("SSH 主机格式无效，请输入如 devbox 或 user@192.168.10.20"))
        }

        val hostPart = clean.substringBefore(':')
        val customSshPort = clean.substringAfter(':', "").takeIf { it.isNotEmpty() }?.toIntOrNull()

        val sshCmd = mutableListOf(
            "ssh",
            "-o",
            "BatchMode=yes",
            "-o",
            "ConnectTimeout=8",
        )
        if (customSshPort != null) {
            sshCmd.add("-p")
            sshCmd.add(customSshPort.toString())
        }
        sshCmd.add(hostPart)
        sshCmd.add("export PATH=\"\$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\"; lework pair")

        val proc = try {
            ProcessBuilder(sshCmd).start()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return@withContext Result.failure(IllegalStateException("无法启动本机 ssh 命令: ${t.message}"))
        }

        var stdoutText = ""
        var stderrText = ""
        val outThread = Thread { stdoutText = runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault("") }
        val errThread = Thread { stderrText = runCatching { proc.errorStream.bufferedReader().readText() }.getOrDefault("") }
        outThread.start()
        errThread.start()

        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) {
            runCatching { proc.destroyForcibly() }
            return@withContext Result.failure(IllegalStateException("SSH 连接 $hostPart 超时，请确认免密登录可用"))
        }
        outThread.join(1_000)
        errThread.join(1_000)

        val linkMatch = Regex("(lework://pair\\?d=[A-Za-z0-9_-]+)").find(stdoutText)
        if (linkMatch == null) {
            val detail = stderrText.trim().lineSequence().lastOrNull { it.isNotBlank() }
                ?: stdoutText.trim().lineSequence().lastOrNull { it.isNotBlank() }
                ?: "远端未找到 lework 命令，请先在目标主机安装并启动 Lework Hub"
            return@withContext Result.failure(IllegalStateException("无法从 $hostPart 获取配对信息：$detail"))
        }

        val rawDeepLink = linkMatch.groupValues[1]
        val enriched = ensureDirectOrSshTunneledLink(hostPart, customSshPort, rawDeepLink)
        Result.success(enriched)
    }

    /**
     * Checks if at least one remote endpoint in `lework://pair?d=...` is directly TCP-reachable;
     * if firewalled (e.g. behind an SSH jump host), automatically opens a local `ssh -N -L` port forward
     * and prepends `https://127.0.0.1:<localPort>` into the signed fingerprint payload!
     */
    private suspend fun ensureDirectOrSshTunneledLink(
        hostPart: String,
        customSshPort: Int?,
        deepLink: String,
    ): String = runCatching {
        val b64 = deepLink.substringAfter("lework://pair?d=", "")
        if (b64.isEmpty()) return@runCatching deepLink
        val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
        val decodedJson = Base64.UrlSafe.decode(padded).decodeToString()
        val obj = ProtocolJson.parseToJsonElement(decodedJson).jsonObject
        val urls = obj["urls"]?.jsonArray?.mapNotNull { it.jsonPrimitive.content.takeIf { s -> s.isNotBlank() } }.orEmpty()
        val primaryUrl = obj["url"]?.jsonPrimitive?.content.orEmpty()
        val candidates = (urls + listOf(primaryUrl)).filter { it.isNotBlank() }.distinct()

        var remoteHubPort = 64450
        for (u in candidates) {
            val uri = runCatching { URI(u) }.getOrNull() ?: continue
            val h = uri.host ?: continue
            val p = if (uri.port > 0) uri.port else 64450
            remoteHubPort = p
            if (h != "127.0.0.1" && h != "localhost" && isTcpReachable(h, p, 1_400)) {
                return@runCatching deepLink
            }
        }

        // Direct TCP blocked -> open or reuse local SSH port forward `127.0.0.1:<localPort> -> 127.0.0.1:<remoteHubPort>`
        val tunnelKey = "$hostPart:$remoteHubPort"
        val existingTunnel = sshTunnelProcesses[tunnelKey]
        val localPort = if (existingTunnel != null && existingTunnel.second.isAlive) {
            existingTunnel.first
        } else {
            existingTunnel?.second?.let { runCatching { it.destroy() } }
            val freePort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val fwdCmd = mutableListOf(
                "ssh",
                "-o",
                "BatchMode=yes",
                "-o",
                "ExitOnForwardFailure=yes",
                "-o",
                "ServerAliveInterval=20",
                "-o",
                "ServerAliveCountMax=3",
                "-N",
                "-L",
                "127.0.0.1:$freePort:127.0.0.1:$remoteHubPort",
            )
            if (customSshPort != null) {
                fwdCmd.add("-p")
                fwdCmd.add(customSshPort.toString())
            }
            fwdCmd.add(hostPart)
            val tunnelProc = ProcessBuilder(fwdCmd).start()
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && tunnelProc.isAlive) {
                if (isTcpReachable("127.0.0.1", freePort, 250)) break
                delay(120L)
            }
            if (!tunnelProc.isAlive) return@runCatching deepLink
            sshTunnelProcesses[tunnelKey] = freePort to tunnelProc
            freePort
        }

        val tunnelEndpoint = "https://127.0.0.1:$localPort"
        val nextUrls = JsonArray((listOf(tunnelEndpoint) + candidates).distinct().map { JsonPrimitive(it) })
        val patchedObj = buildJsonObject {
            for ((k, v) in obj) {
                when (k) {
                    "url" -> put("url", tunnelEndpoint)
                    "urls" -> put("urls", nextUrls)
                    else -> put(k, v)
                }
            }
            if ("urls" !in obj) put("urls", nextUrls)
            if ("url" !in obj) put("url", tunnelEndpoint)
        }
        val reEncoded = Base64.UrlSafe.encode(patchedObj.toString().encodeToByteArray()).trimEnd('=')
        "lework://pair?d=$reEncoded"
    }.getOrDefault(deepLink)

    private fun isTcpReachable(host: String, port: Int, timeoutMs: Int): Boolean = runCatching {
        Socket().use { sock ->
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            true
        }
    }.getOrDefault(false)
}

/**
 * Embedded `lework-tsnet --client-only` userspace Tailscale mesh manager for macOS Desktop.
 */
internal object DesktopTsnetDaemon {
    private val mutex = Mutex()
    private var proc: Process? = null
    private var controlPort: Int = 0
    private var secret: String = ""

    @Serializable
    private data class ConfigurePayload(
        val controlUrl: String = "",
        val authKey: String = "",
    )

    fun resolveBinary(): File? = resolveBinary(
        envBin = System.getenv("LEWORK_TSNET_BIN"),
        appResourcesDir = System.getProperty("compose.application.resources.dir"),
        userDir = File(System.getProperty("user.dir")),
        userHome = File(System.getProperty("user.home")),
        extractedBinDir = File(JvmDesktopRuntime.desktopBaseDir(), "bin"),
    )

    internal fun resolveBinary(
        envBin: String?,
        appResourcesDir: String?,
        userDir: File,
        userHome: File,
        systemBinDirs: List<File> = listOf(File("/opt/homebrew/bin"), File("/usr/local/bin")),
        extractedBinDir: File = File(userHome, ".lework/desktop/bin"),
    ): File? {
        val cleanEnv = envBin?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanEnv != null) {
            val f = File(cleanEnv)
            if (f.isFile && f.canExecute()) return f
        }
        val cleanAppRes = appResourcesDir?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAppRes != null) {
            val bundled = File(cleanAppRes, "lework-tsnet")
            if (bundled.isFile && bundled.length() > 0L) {
                if (bundled.canExecute()) return bundled
                runCatching { bundled.setExecutable(true, false) }
                if (bundled.canExecute()) return bundled
                // jpackage on macOS strips POSIX +x from app resources, and /Applications or mounted
                // DMGs may be read-only for the active user. Materialize an owner-only executable copy.
                materializeExecutableCopy(bundled, extractedBinDir)?.let { return it }
            }
        }
        val candidates = buildList {
            add(File(userDir, "tsnet-bridge/bin/lework-tsnet"))
            userDir.parentFile?.let { add(File(it, "tsnet-bridge/bin/lework-tsnet")) }
            userDir.parentFile?.parentFile?.let { add(File(it, "tsnet-bridge/bin/lework-tsnet")) }
            add(File(userHome, ".lework/bin/lework-tsnet"))
            for (dir in systemBinDirs) {
                add(File(dir, "lework-tsnet"))
            }
        }
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun sha256HexOfFile(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().toHex().lowercase()
    }.getOrNull()

    private fun materializeExecutableCopy(source: File, targetDir: File): File? = runCatching {
        val sourceHash = sha256HexOfFile(source) ?: return@runCatching null
        JvmDesktopRuntime.ensurePrivateDirectory(targetDir)
        val target = File(targetDir, "lework-tsnet")
        val stampFile = File(targetDir, "lework-tsnet.sha256")
        val existingHash = if (stampFile.isFile) runCatching { stampFile.readText().trim() }.getOrNull() else null
        if (target.isFile && target.canExecute() && target.length() == source.length() && existingHash == sourceHash) {
            return@runCatching target
        }
        val tmp = File(targetDir, "lework-tsnet.tmp.${ProcessHandle.current().pid()}")
        Files.copy(source.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING)
        runCatching {
            Files.setPosixFilePermissions(
                tmp.toPath(),
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }.onFailure {
            tmp.setExecutable(true, true)
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Throwable) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        runCatching {
            stampFile.writeText("$sourceHash\n")
            Files.setPosixFilePermissions(
                stampFile.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
        target.takeIf { it.isFile && it.canExecute() }
    }.getOrNull()

    fun isAvailable(): Boolean = resolveBinary() != null

    private fun sanitizedHostname(): String {
        val raw = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()
            ?.removeSuffix(".local")
            ?.lowercase()
            ?.replace(Regex("[^a-z0-9-]+"), "-")
            ?.trim('-')
            ?: "mac"
        return "lework-desktop-${raw.ifEmpty { "mac" }}".take(48)
    }

    suspend fun ensureStarted(
        controlUrl: String?,
        customBinary: File? = null,
        customStateDir: File? = null,
    ): Boolean = mutex.withLock {
        if (proc?.isAlive == true && controlPort > 0) return@withLock true
        val bin = customBinary ?: resolveBinary() ?: return@withLock false
        withContext(Dispatchers.IO) {
            stopSync()
            val stateDir = (customStateDir ?: JvmDesktopRuntime.tsnetStateDir()).also {
                JvmDesktopRuntime.ensurePrivateDirectory(it)
            }
            val secBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val newSecret = secBytes.joinToString("") { "%02x".format(it) }
            val fwdBytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            val newForwarderSecret = fwdBytes.joinToString("") { "%02x".format(it) }

            val cmd = mutableListOf(
                bin.absolutePath,
                "--client-only",
                "--state-dir",
                stateDir.absolutePath,
                "--hostname",
                sanitizedHostname(),
                "--hub-port",
                JvmDesktopRuntime.localHubPortOrDefault().toString(),
            )
            if (!controlUrl.isNullOrBlank()) {
                cmd.add("--control-url")
                cmd.add(controlUrl.trim())
            }

            val pb = ProcessBuilder(cmd).apply {
                environment()["LEWORK_TSNET_SECRET"] = newSecret
                environment()["LEWORK_FORWARDER_SECRET"] = newForwarderSecret
            }
            val started = runCatching { pb.start() }.getOrNull() ?: run {
                JvmDesktopRuntime.logRuntimeEvent("TSNET", "failed to spawn binary=${bin.name}")
                return@withContext false
            }
            // Bridge stderr can contain credentials; drain without retaining or exposing to UI.
            Thread {
                runCatching {
                    started.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { /* drain */ }
                    }
                }
            }.apply { isDaemon = true }.start()

            val reader = BufferedReader(InputStreamReader(started.inputStream))
            var foundPort = 0
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline && started.isAlive) {
                val line = runCatching { reader.readLine() }.getOrNull() ?: break
                val trimmed = line.trim()
                if (trimmed.startsWith("{")) {
                    val obj = runCatching { ProtocolJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                    val ready = obj?.get("ready")?.jsonPrimitive?.booleanOrNull == true
                    val port = obj?.get("controlPort")?.jsonPrimitive?.intOrNull ?: 0
                    if (ready && port > 0) {
                        foundPort = port
                        break
                    }
                }
            }
            if (foundPort <= 0) {
                val exit = runCatching { if (started.isAlive) "timeout" else started.exitValue().toString() }.getOrDefault("unknown")
                JvmDesktopRuntime.logRuntimeEvent("TSNET", "daemon did not report ready binary=${bin.name} exit=$exit")
                runCatching { started.destroy() }
                return@withContext false
            }
            Thread {
                runCatching { reader.forEachLine { /* drain */ } }
            }.apply { isDaemon = true }.start()

            proc = started
            controlPort = foundPort
            secret = newSecret
            JvmDesktopRuntime.tsnetForwarderSecret = newForwarderSecret
            JvmDesktopRuntime.logRuntimeEvent("TSNET", "daemon started binary=${bin.name} controlPort=$foundPort")
            true
        }
    }

    fun stopSync() {
        val hadProc = proc != null
        runCatching { proc?.destroy() }
        proc = null
        controlPort = 0
        secret = ""
        JvmDesktopRuntime.tsnetForwarderSecret = ""
        JvmDesktopRuntime.updateTsnetProxies(emptyList())
        if (hadProc) {
            JvmDesktopRuntime.logRuntimeEvent("TSNET", "daemon stopped")
        }
    }

    suspend fun stopAndPurgeState(customStateDir: File? = null) = mutex.withLock {
        withContext(Dispatchers.IO) {
            stopSync()
            runCatching { (customStateDir ?: JvmDesktopRuntime.tsnetStateDir()).deleteRecursively() }
        }
    }

    suspend fun callControl(path: String, method: String = "GET", jsonBody: String? = null): MobileTsnetStatus {
        val active = proc?.isAlive == true && controlPort > 0 && secret.isNotEmpty()
        val avail = active || isAvailable()
        if (!active) {
            return MobileTsnetStatus(available = avail, backendState = if (avail) "Stopped" else "Unavailable")
        }
        return withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL("http://127.0.0.1:$controlPort$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 5_000
                    readTimeout = 14_000
                    setRequestProperty("Authorization", "Bearer $secret")
                    if (jsonBody != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }
                if (jsonBody != null) {
                    conn.outputStream.use { it.write(jsonBody.encodeToByteArray()) }
                }
                val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                val raw = stream.bufferedReader().use { it.readText() }
                val parsed = ProtocolJson.decodeFromString(MobileTsnetStatus.serializer(), raw)
                val orderedPeers = prioritizeTsnetPeers(
                    parsed.peers,
                    JvmDesktopRuntime.loadPairedHosts(),
                    JvmDesktopRuntime.loadActiveHostId(),
                )
                val withAvail = parsed.copy(available = true, peers = orderedPeers)
                val nonClientProxies = orderedPeers
                    .filterNot { it.isMobileClientNode() }
                    .mapNotNull { it.localProxyUrl?.takeIf { u -> u.isNotBlank() } }
                val allProxies = (
                    nonClientProxies + orderedPeers.mapNotNull { it.localProxyUrl?.takeIf { u -> u.isNotBlank() } }
                ).distinct()
                JvmDesktopRuntime.updateTsnetProxies(allProxies)
                withAvail
            }.getOrElse { err ->
                MobileTsnetStatus(
                    available = avail,
                    backendState = "Error",
                    error = err.message ?: "Desktop tsnet bridge error",
                )
            }
        }
    }

    @Serializable
    private data class EnsureForwarderPayload(
        val tailscaleIp: String,
    )

    suspend fun ensureForwarder(tailscaleIp: String): String? {
        val cleanIp = tailscaleIp.trim()
        if (cleanIp.isEmpty()) return null
        val active = proc?.isAlive == true && controlPort > 0 && secret.isNotEmpty()
        if (!active) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val body = ProtocolJson.encodeToString(
                    EnsureForwarderPayload.serializer(),
                    EnsureForwarderPayload(tailscaleIp = cleanIp),
                )
                val conn = (URL("http://127.0.0.1:$controlPort/v1/forwarder/ensure").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 8_000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $secret")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(body.encodeToByteArray()) }
                if (conn.responseCode !in 200..299) return@runCatching null
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val parsed = ProtocolJson.decodeFromString(TsnetEnsureForwarderResult.serializer(), raw)
                if (parsed.ok) parsed.localProxyUrl?.takeIf { it.isNotBlank() } else null
            }.getOrNull()
        }
    }

    suspend fun configureAndCall(controlUrl: String?, authKey: String?, nextPath: String): MobileTsnetStatus {
        if (!ensureStarted(controlUrl)) {
            val avail = isAvailable()
            return MobileTsnetStatus(
                available = avail,
                backendState = if (avail) "Error" else "Unavailable",
                error = if (avail) "Failed to start embedded desktop tsnet daemon" else null,
            )
        }
        if (!controlUrl.isNullOrBlank() || !authKey.isNullOrBlank()) {
            val body = ProtocolJson.encodeToString(
                ConfigurePayload.serializer(),
                ConfigurePayload(controlUrl = controlUrl?.trim().orEmpty(), authKey = authKey?.trim().orEmpty()),
            )
            callControl("/v1/configure", "POST", body)
        }
        return callControl(nextPath, if (nextPath == "/v1/status") "GET" else "POST", if (nextPath == "/v1/status") null else "{}")
    }
}
