package dev.lework.platform

import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Optional native bridge hook registered by `desktopApp` (e.g. macOS `UNUserNotificationCenter`
 * when packaged as an `.app` bundle). Returning `null` gracefully falls back to the built-in
 * cross-platform OS dispatcher below.
 */
interface DesktopNativeNotificationBridge {
    fun isNativeBundleAvailable(): Boolean
    suspend fun queryPermission(): LocalNotificationPermission?
    suspend fun requestPermission(): LocalNotificationPermission?
    suspend fun deliver(request: LocalNotificationRequest): LocalNotificationDeliveryResult?
}

/**
 * Cross-platform JVM Desktop native notification engine supporting:
 * - macOS: Bundled `UNUserNotificationCenter` (click-to-focus & deep link) + `osascript` fallback in dev runs
 * - Linux: `notify-send` (`libnotify`, GNOME/KDE/Wayland/X11) + AWT `SystemTray` fallback
 * - Windows: WinRT Toast via PowerShell (`-EncodedCommand`, UTF-16LE safe) + AWT `SystemTray` fallback
 */
object DesktopNotificationDispatcher {
    @Volatile
    private var nativeBridge: DesktopNativeNotificationBridge? = null

    @Volatile
    private var trayIcon: TrayIcon? = null

    private val trayLock = Any()

    fun registerNativeBridge(bridge: DesktopNativeNotificationBridge?) {
        nativeBridge = bridge
    }

    internal enum class DesktopOs {
        MACOS,
        LINUX,
        WINDOWS,
        OTHER,
    }

    internal fun detectDesktopOs(osName: String = System.getProperty("os.name").orEmpty()): DesktopOs {
        val lower = osName.lowercase()
        return when {
            lower.contains("mac") || lower.contains("darwin") -> DesktopOs.MACOS
            lower.contains("win") -> DesktopOs.WINDOWS
            lower.contains("linux") || lower.contains("unix") || lower.contains("freebsd") -> DesktopOs.LINUX
            else -> DesktopOs.OTHER
        }
    }

    fun channelLabel(osName: String = System.getProperty("os.name").orEmpty()): String =
        when (detectDesktopOs(osName)) {
            DesktopOs.MACOS -> "macOS 系统通知"
            DesktopOs.LINUX -> "Linux 桌面通知"
            DesktopOs.WINDOWS -> "Windows 系统通知"
            DesktopOs.OTHER -> "桌面端系统通知"
        }

    fun isSupported(osName: String = System.getProperty("os.name").orEmpty()): Boolean {
        val os = detectDesktopOs(osName)
        if (os == DesktopOs.MACOS || os == DesktopOs.LINUX || os == DesktopOs.WINDOWS) {
            return true
        }
        return runCatching { !GraphicsEnvironment.isHeadless() && SystemTray.isSupported() }.getOrDefault(false)
    }

    suspend fun queryPermission(): LocalNotificationPermission {
        val bridge = nativeBridge
        if (bridge != null && bridge.isNativeBundleAvailable()) {
            try {
                bridge.queryPermission()?.let { return it }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logRuntimeEvent("NOTIFY", "macOS native permission query failed: ${err.message.orEmpty()}")
            }
        }
        return if (isSupported()) LocalNotificationPermission.GRANTED else LocalNotificationPermission.UNSUPPORTED
    }

    suspend fun requestPermission(): LocalNotificationPermission {
        val bridge = nativeBridge
        if (bridge != null && bridge.isNativeBundleAvailable()) {
            try {
                bridge.requestPermission()?.let { return it }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logRuntimeEvent("NOTIFY", "macOS native permission request failed: ${err.message.orEmpty()}")
            }
        }
        return queryPermission()
    }

    suspend fun deliver(request: LocalNotificationRequest): LocalNotificationDeliveryResult {
        val bridge = nativeBridge
        if (bridge != null && bridge.isNativeBundleAvailable()) {
            try {
                // A late native completion must not result in a second banner from another process.
                return bridge.deliver(request)
                    ?: LocalNotificationDeliveryResult(false, error = "系统尚未确认通知是否送达")
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                return LocalNotificationDeliveryResult(false, error = err.message ?: "无法发送系统通知")
            }
        }

        return withContext(Dispatchers.IO) {
            when (detectDesktopOs()) {
                DesktopOs.MACOS -> deliverMacOsFallback(request)
                DesktopOs.LINUX -> deliverLinux(request)
                DesktopOs.WINDOWS -> deliverWindows(request)
                DesktopOs.OTHER -> deliverAwtTrayFallback(request)
            }
        }
    }

    internal fun buildMacAppleScript(request: LocalNotificationRequest): String {
        val title = escapeAppleScript(request.title.take(120))
        val body = escapeAppleScript(request.body.replace('\n', ' ').trim().take(240))
        val subtitle = request.subtitle?.trim()?.takeIf { it.isNotEmpty() }?.let { escapeAppleScript(it.take(80)) }
        val sound = if (request.urgent) "Glass" else "Pop"
        return buildString {
            append("display notification \"")
            append(body)
            append("\" with title \"")
            append(title)
            append("\"")
            if (subtitle != null) {
                append(" subtitle \"")
                append(subtitle)
                append("\"")
            }
            append(" sound name \"")
            append(sound)
            append("\"")
        }
    }

    internal fun buildLinuxNotifySendArgs(request: LocalNotificationRequest): List<String> {
        val urgency = if (request.urgent) "critical" else "normal"
        val fullBody = buildString {
            val sub = request.subtitle?.trim().orEmpty()
            if (sub.isNotEmpty()) {
                append(sub)
                append('\n')
            }
            append(request.body.trim())
        }.take(400)
        return listOf(
            "notify-send",
            "--app-name=Lework",
            "--urgency=$urgency",
            "--icon=dialog-information",
            "--",
            request.title.take(140),
            fullBody,
        )
    }

    internal fun buildWindowsToastPowerShell(request: LocalNotificationRequest): String {
        val title = escapeXml(request.title.take(140))
        val body = escapeXml(
            buildString {
                val sub = request.subtitle?.trim().orEmpty()
                if (sub.isNotEmpty()) {
                    append(sub)
                    append(" — ")
                }
                append(request.body.replace('\n', ' ').trim())
            }.take(320),
        )
        return """
            [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
            [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null
            ${'$'}xml = New-Object Windows.Data.Xml.Dom.XmlDocument
            ${'$'}xml.LoadXml('<toast><visual><binding template="ToastText02"><text id="1">$title</text><text id="2">$body</text></binding></visual></toast>')
            ${'$'}toast = [Windows.UI.Notifications.ToastNotification]::new(${'$'}xml)
            [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier('Lework').Show(${'$'}toast)
        """.trimIndent()
    }

    private fun deliverMacOsFallback(request: LocalNotificationRequest): LocalNotificationDeliveryResult {
        val script = buildMacAppleScript(request)
        val res = execCommand(listOf("/usr/bin/osascript", "-e", script), timeoutSec = 5)
        return if (res.first) {
            LocalNotificationDeliveryResult(delivered = true, detail = "已通过 macOS 系统通知展示")
        } else {
            val tray = deliverAwtTrayFallback(request)
            if (tray.delivered) tray else LocalNotificationDeliveryResult(delivered = false, error = res.second)
        }
    }

    private fun deliverLinux(request: LocalNotificationRequest): LocalNotificationDeliveryResult {
        val res = execCommand(buildLinuxNotifySendArgs(request), timeoutSec = 5)
        if (res.first) {
            return LocalNotificationDeliveryResult(delivered = true, detail = "已通过 Linux 桌面通知展示")
        }
        val tray = deliverAwtTrayFallback(request)
        return if (tray.delivered) {
            tray
        } else {
            LocalNotificationDeliveryResult(
                delivered = false,
                error = "未找到 notify-send（libnotify），且系统托盘不可用：${res.second}",
            )
        }
    }

    private fun deliverWindows(request: LocalNotificationRequest): LocalNotificationDeliveryResult {
        val psScript = buildWindowsToastPowerShell(request)
        val encoded = Base64.getEncoder().encodeToString(psScript.toByteArray(StandardCharsets.UTF_16LE))
        val res = execCommand(
            listOf(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-WindowStyle",
                "Hidden",
                "-EncodedCommand",
                encoded,
            ),
            timeoutSec = 8,
        )
        if (res.first) {
            return LocalNotificationDeliveryResult(delivered = true, detail = "已通过 Windows 系统通知展示")
        }
        val tray = deliverAwtTrayFallback(request)
        return if (tray.delivered) {
            tray
        } else {
            LocalNotificationDeliveryResult(
                delivered = false,
                error = "Windows 系统通知调用失败：${res.second}",
            )
        }
    }

    private fun deliverAwtTrayFallback(request: LocalNotificationRequest): LocalNotificationDeliveryResult {
        return runCatching {
            if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) {
                return LocalNotificationDeliveryResult(delivered = false, error = "当前桌面环境不支持系统托盘通知")
            }
            val icon = ensureTrayIcon()
                ?: return LocalNotificationDeliveryResult(delivered = false, error = "无法初始化系统托盘图标")
            val messageType = if (request.urgent) TrayIcon.MessageType.WARNING else TrayIcon.MessageType.INFO
            icon.displayMessage(request.title.take(120), request.body.take(240), messageType)
            LocalNotificationDeliveryResult(delivered = true, detail = "已通过系统托盘通知展示")
        }.getOrElse { err ->
            LocalNotificationDeliveryResult(delivered = false, error = err.message ?: "系统通知发送失败")
        }
    }

    private fun ensureTrayIcon(): TrayIcon? = synchronized(trayLock) {
        trayIcon?.let { return it }
        val tray = SystemTray.getSystemTray()
        val img: Image = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).apply {
            val g = createGraphics()
            g.color = java.awt.Color(0xA7, 0xC0, 0x80)
            g.fillOval(2, 2, 12, 12)
            g.dispose()
        }
        val created = TrayIcon(img, "Lework").apply {
            isImageAutoSize = true
        }
        tray.add(created)
        trayIcon = created
        created
    }

    private fun execCommand(args: List<String>, timeoutSec: Long): Pair<Boolean, String> {
        return runCatching {
            val proc = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false to "通知命令执行超时"
            }
            val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            if (proc.exitValue() == 0) {
                true to output
            } else {
                false to output.ifBlank { "退出码 ${proc.exitValue()}" }
            }
        }.getOrElse { err ->
            false to (err.message ?: "无法启动系统通知进程")
        }
    }

    private fun escapeAppleScript(raw: String): String =
        raw.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", " ")
            .replace("\n", " ")

    private fun escapeXml(raw: String): String =
        raw.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}
