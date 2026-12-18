package dev.lework.desktop

import dev.lework.platform.DesktopNativeNotificationBridge
import dev.lework.platform.LocalNotificationDeliveryResult
import dev.lework.platform.LocalNotificationPermission
import dev.lework.platform.LocalNotificationRequest
import dev.lework.platform.logRuntimeEvent
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * macOS native notification bridge backed by `UNUserNotificationCenter`
 * (`native/macos/libLeworkMacNotification.dylib`).
 *
 * Automatically activates when running inside a packaged `.app` bundle (so notifications display
 * Lework's icon and clicking opens the target session directly), and cleanly yields to the
 * `osascript` fallback when running unbundled via `./gradlew :desktopApp:run`.
 */
internal object MacNotificationBridge : DesktopNativeNotificationBridge {
    private const val RESOURCE_PATH = "/native/macos/libLeworkMacNotification.dylib"

    private val loadLock = Any()
    private val nextReqId = AtomicLong(1L)
    private val pendingPermissions = ConcurrentHashMap<Long, CompletableDeferred<LocalNotificationPermission>>()
    private val pendingDeliveries = ConcurrentHashMap<Long, CompletableDeferred<LocalNotificationDeliveryResult>>()

    @Volatile
    private var initAttempted: Boolean = false

    @Volatile
    private var bundleBridgeReady: Boolean = false

    @Volatile
    private var onClickedCallback: ((deepLink: String?) -> Unit)? = null

    val isMacOs: Boolean
        get() = System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)

    fun initialize(onNotificationClicked: (deepLink: String?) -> Unit): Boolean {
        onClickedCallback = onNotificationClicked
        if (!isMacOs) return false
        return ensureInitialized()
    }

    override fun isNativeBundleAvailable(): Boolean = ensureInitialized()

    override suspend fun queryPermission(): LocalNotificationPermission? {
        if (!ensureInitialized()) return null
        val id = nextReqId.getAndIncrement()
        val deferred = CompletableDeferred<LocalNotificationPermission>()
        pendingPermissions[id] = deferred
        return try {
            nativeQueryPermission(id)
            withTimeoutOrNull(4_000L) { deferred.await() }
        } finally {
            pendingPermissions.remove(id)
        }
    }

    override suspend fun requestPermission(): LocalNotificationPermission? {
        if (!ensureInitialized()) return null
        val id = nextReqId.getAndIncrement()
        val deferred = CompletableDeferred<LocalNotificationPermission>()
        pendingPermissions[id] = deferred
        return try {
            nativeRequestPermission(id)
            withTimeoutOrNull(30_000L) { deferred.await() }
        } finally {
            pendingPermissions.remove(id)
        }
    }

    override suspend fun deliver(request: LocalNotificationRequest): LocalNotificationDeliveryResult? {
        if (!ensureInitialized()) return null
        val id = nextReqId.getAndIncrement()
        val deferred = CompletableDeferred<LocalNotificationDeliveryResult>()
        pendingDeliveries[id] = deferred
        return try {
            nativeDeliverNotification(
                reqId = id,
                notificationId = request.id,
                title = request.title,
                subtitle = request.subtitle.orEmpty(),
                body = request.body,
                deepLink = request.deepLink.orEmpty(),
                urgent = request.urgent,
            )
            withTimeoutOrNull(5_000L) { deferred.await() }
        } finally {
            pendingDeliveries.remove(id)
        }
    }

    @JvmStatic
    fun onNativePermissionResult(reqId: Long, code: Int) {
        val perm = when (code) {
            1 -> LocalNotificationPermission.GRANTED
            2 -> LocalNotificationPermission.DENIED
            3 -> LocalNotificationPermission.UNSUPPORTED
            else -> LocalNotificationPermission.NOT_DETERMINED
        }
        pendingPermissions.remove(reqId)?.complete(perm)
    }

    @JvmStatic
    fun onNativeDeliveryResult(reqId: Long, ok: Boolean, error: String?) {
        val res = if (ok) {
            LocalNotificationDeliveryResult(delivered = true, detail = "已通过 macOS 通知中心展示")
        } else {
            LocalNotificationDeliveryResult(delivered = false, error = error?.ifBlank { null } ?: "macOS 通知发送失败")
        }
        pendingDeliveries.remove(reqId)?.complete(res)
    }

    @JvmStatic
    fun onNativeNotificationClicked(deepLink: String?) {
        val cb = onClickedCallback ?: return
        SwingUtilities.invokeLater {
            cb(deepLink?.trim()?.takeIf { it.isNotEmpty() })
        }
    }

    private fun ensureInitialized(): Boolean {
        if (bundleBridgeReady) return true
        if (!isMacOs) return false
        synchronized(loadLock) {
            if (bundleBridgeReady) return true
            if (initAttempted) return false
            initAttempted = true
            val bytes = MacNotificationBridge::class.java.getResourceAsStream(RESOURCE_PATH)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                logRuntimeEvent("NOTIFY", "macOS notification dylib resource missing at $RESOURCE_PATH")
                return false
            }
            val ok = runCatching {
                val targetFile = extractDylib(bytes)
                System.load(targetFile.absolutePath)
                nativeInitialize()
            }.onFailure { err ->
                logRuntimeEvent("NOTIFY", "failed to init macOS notification bridge: ${err.message.orEmpty()}")
            }.getOrDefault(false)
            bundleBridgeReady = ok
            logRuntimeEvent("NOTIFY", "macOS UNUserNotificationCenter bridge active=$ok")
            return ok
        }
    }

    private fun extractDylib(bytes: ByteArray): File {
        val digestHex = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .take(6)
            .joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
        val fileName = "libLeworkMacNotification-$digestHex.dylib"
        val desktopHome = System.getenv("LEWORK_DESKTOP_HOME")?.takeIf { it.isNotBlank() }
            ?: File(System.getProperty("user.home"), ".lework/desktop").absolutePath
        val cacheDir = File(desktopHome, "native")
        return runCatching {
            cacheDir.mkdirs()
            val candidate = File(cacheDir, fileName)
            if (!candidate.isFile || !candidate.readBytes().contentEquals(bytes)) {
                val tmp = File(cacheDir, "$fileName.tmp.${ProcessHandle.current().pid()}")
                tmp.writeBytes(bytes)
                runCatching {
                    Files.setPosixFilePermissions(
                        tmp.toPath(),
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                        ),
                    )
                }
                Files.move(
                    tmp.toPath(),
                    candidate.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            }
            candidate
        }.getOrElse {
            val fallback = Files.createTempFile("libLeworkMacNotification-", ".dylib").toFile()
            fallback.writeBytes(bytes)
            fallback.setExecutable(true, true)
            fallback.deleteOnExit()
            fallback
        }
    }

    @JvmStatic
    private external fun nativeInitialize(): Boolean

    @JvmStatic
    private external fun nativeQueryPermission(reqId: Long)

    @JvmStatic
    private external fun nativeRequestPermission(reqId: Long)

    @JvmStatic
    private external fun nativeDeliverNotification(
        reqId: Long,
        notificationId: String,
        title: String,
        subtitle: String,
        body: String,
        deepLink: String,
        urgent: Boolean,
    )
}
