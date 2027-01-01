@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
    kotlin.io.encoding.ExperimentalEncodingApi::class,
)

package dev.lework.platform

import androidx.compose.ui.platform.ClipEntry
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.lework.protocol.PortalHealthArchiveSpec
import dev.lework.protocol.ProtocolJson
import dev.lework.store.APPLE_ITUNES_LOOKUP_BASE_URL
import dev.lework.store.APPLE_TESTFLIGHT_SCHEME_URL
import dev.lework.store.buildIosUpdateLaunchCandidates
import dev.lework.store.isTrustedGitHubReleaseUrl
import dev.lework.store.normalizeAppleAppId
import dev.lework.store.normalizeTrustedTestFlightUrl
import dev.lework.store.parseAppStoreLookupJson
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.builtins.ListSerializer
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface as SkiaSurface
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSCalendarUnitHour
import platform.Foundation.NSCalendarUnitMinute
import platform.Foundation.NSCalendarUnitMonth
import platform.Foundation.NSCalendarUnitSecond
import platform.Foundation.NSCalendarUnitYear
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.NSFileManager
import platform.Foundation.NSFilePosixPermissions
import platform.Foundation.NSFileSize
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleCountryCode
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSString
import platform.Foundation.NSTimeZone
import platform.Foundation.localTimeZone
import platform.Foundation.timeZoneWithName
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLRequestUseProtocolCachePolicy
import platform.Foundation.NSURLSession
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.currentLocale
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataUsingEncoding
import platform.Foundation.numberWithInt
import platform.Foundation.setHTTPMethod
import platform.Foundation.setValue
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIDevice
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.UIKit.endEditing
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import platform.posix.AF_INET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fputs
import platform.posix.sockaddr

private const val KEY_LAST_GOOD_URL = "lework.last.good.url"
private const val KEY_RELAY_URLS = "lework.relay.urls"
private const val KEY_PREF_ENGINE = "lework.pref.engine"
private const val KEY_PREF_PROVIDER = "lework.pref.provider"
private const val KEY_PREF_MODEL = "lework.pref.model"
private const val KEY_PREF_EFFORT = "lework.pref.effort"
private const val KEY_PREF_MODE = "lework.pref.mode"
private const val KEY_PREF_WORKSPACE = "lework.pref.workspace"
private const val KEY_TSNET_ENABLED = "lework.tsnet.enabled"
private const val KEY_TSNET_CONTROL_URL = "lework.tsnet.control.url"
private const val KEY_PAIRED_HOSTS = "lework.paired.hosts.json"
private const val KEY_ACTIVE_HOST_ID = "lework.active.host.id"
private const val KC_ACCOUNT_TOKEN = "hub.access-token"
private const val KC_ACCOUNT_USER = "hub.user-name"
private const val KC_ACCOUNT_PINS = "hub.pinned-fingerprints"
private const val KC_ACCOUNT_TSNET_IDENTITY = "tsnet.identity-vault.v1"
private const val POSIX_OWNER_READ_WRITE = 384 // 0600

interface IosNativeDelegate {
    fun requestApnsRegistration()
    fun tsnetStart(stateDir: String, hostname: String, controlUrl: String, authKey: String, reqId: Long)
    fun tsnetStatus(reqId: Long)
    fun tsnetLogin(controlUrl: String, authKey: String, reqId: Long)
    fun tsnetLogout(reqId: Long)
    fun tsnetEnsureForwarder(tailscaleIp: String, reqId: Long)
    fun presentQrScanner(reqId: Long)
    fun presentImagePicker(reqId: Long, useCamera: Boolean, maxCount: Int)
    fun presentFilePicker(reqId: Long, maxCount: Int)
    fun presentPortalWebView(
        portalId: String,
        title: String,
        url: String,
        useTailnetProxy: Boolean,
        embeddedOnly: Boolean,
        proxyRulesJson: String,
        healthArchiveJson: String?,
        reqId: Long,
    )
    fun queryLocalNotificationPermission(reqId: Long)
    fun requestLocalNotificationPermission(reqId: Long)
    fun deliverLocalNotification(
        id: String,
        title: String,
        subtitle: String,
        body: String,
        deepLink: String,
        urgent: Boolean,
        reqId: Long,
    )
}

/**
 * Bridge registered by Swift (`NativeBridges.swift`) at app launch to connect:
 * 1. Embedded Go `libtsnetbridge.a` (`LeworkTsnet*` C functions)
 * 2. `AVCaptureSession` QR code scanner sheet
 * 3. `PHPickerViewController` multi-image picker, `UIDocumentPickerViewController` file picker & `UIImagePickerController` camera capture
 * 4. `.onOpenURL` (`lework://pair` & `lework://session`) deep-link forwarding
 */
object IosNativeBridge {
    internal var delegate: IosNativeDelegate? = null
    private var nextReqId: Long = 1L
    private val pendingTsnet = mutableMapOf<Long, (String) -> Unit>()
    private val pendingQr = mutableMapOf<Long, (String?) -> Unit>()
    private val pendingImages = mutableMapOf<Long, (List<PickedImagePayload>) -> Unit>()
    private val pendingFiles = mutableMapOf<Long, (FilePickOutcome) -> Unit>()
    private val pendingPortalErrors = mutableMapOf<Long, (String) -> Unit>()
    private val pendingNotifPerm = mutableMapOf<Long, (LocalNotificationPermission) -> Unit>()
    private val pendingNotifDelivery = mutableMapOf<Long, (LocalNotificationDeliveryResult) -> Unit>()

    internal val incomingUriFlow = MutableStateFlow<String?>(null)
    internal val networkEpochFlow = MutableStateFlow(0L)
    internal var tsnetProxyUrls: List<String> = emptyList()

    internal val attentionEndpoint = MutableStateFlow<AttentionEndpoint?>(null)

    fun updateApnsRegistration(deviceToken: String?, environment: String) {
        val token = deviceToken?.lowercase()
        if (token == null) {
            attentionEndpoint.value = null
        } else if (environment in setOf("sandbox", "production") &&
            token.length in 2..512 && token.length % 2 == 0 && token.all { it in '0'..'9' || it in 'a'..'f' }
        ) {
            attentionEndpoint.value = AttentionEndpoint("ios", token, environment)
        }
    }

    fun registerDelegate(delegate: IosNativeDelegate) {
        this.delegate = delegate
    }

    fun notifyNetworkChanged(tsnetJson: String, isWifi: Boolean) {
        logRuntimeEvent("IOS_NET", "network changed isWifi=$isWifi nextEpoch=${networkEpochFlow.value + 1L}")
        if (!isWifi) {
            IosDiscoveryBus.updateBonjour(emptyList())
        } else {
            IosBonjourScanner.startOrRefresh()
        }
        if (tsnetJson.isNotBlank() && tsnetJson != "{}") {
            parseMobileTsnetJson(tsnetJson)
        }
        networkEpochFlow.value = networkEpochFlow.value + 1L
    }

    internal fun allocTsnetCallback(cb: (String) -> Unit): Long {
        val id = nextReqId++
        pendingTsnet[id] = cb
        return id
    }

    internal fun cancelTsnetCallback(reqId: Long) {
        pendingTsnet.remove(reqId)
    }

    internal fun allocQrCallback(cb: (String?) -> Unit): Long {
        val id = nextReqId++
        pendingQr[id] = cb
        return id
    }

    internal fun allocImagesCallback(cb: (List<PickedImagePayload>) -> Unit): Long {
        val id = nextReqId++
        pendingImages[id] = cb
        return id
    }

    internal fun allocFilesCallback(cb: (FilePickOutcome) -> Unit): Long {
        val id = nextReqId++
        pendingFiles[id] = cb
        return id
    }

    internal fun allocPortalErrorCallback(cb: (String) -> Unit): Long {
        val id = nextReqId++
        pendingPortalErrors[id] = cb
        return id
    }

    fun reportPortalError(reqId: Long, message: String) {
        val cb = pendingPortalErrors.remove(reqId) ?: return
        dispatch_async(dispatch_get_main_queue()) {
            cb.invoke(message)
        }
    }

    fun clearPortalErrorCallback(reqId: Long) {
        pendingPortalErrors.remove(reqId)
    }

    internal fun allocNotifPermCallback(cb: (LocalNotificationPermission) -> Unit): Long {
        val id = nextReqId++
        pendingNotifPerm[id] = cb
        return id
    }

    internal fun cancelNotifPermCallback(reqId: Long) {
        pendingNotifPerm.remove(reqId)
    }

    internal fun allocNotifDeliveryCallback(cb: (LocalNotificationDeliveryResult) -> Unit): Long {
        val id = nextReqId++
        pendingNotifDelivery[id] = cb
        return id
    }

    internal fun cancelNotifDeliveryCallback(reqId: Long) {
        pendingNotifDelivery.remove(reqId)
    }

    fun completeLocalNotificationPermission(reqId: Long, status: String) {
        val perm = when (status.trim().lowercase()) {
            "granted" -> LocalNotificationPermission.GRANTED
            "denied" -> LocalNotificationPermission.DENIED
            "unsupported" -> LocalNotificationPermission.UNSUPPORTED
            else -> LocalNotificationPermission.NOT_DETERMINED
        }
        pendingNotifPerm.remove(reqId)?.invoke(perm)
    }

    fun completeLocalNotificationDelivery(reqId: Long, delivered: Boolean, error: String?) {
        val res = if (delivered) {
            LocalNotificationDeliveryResult(delivered = true, detail = "已通过 iOS 通知中心展示")
        } else {
            LocalNotificationDeliveryResult(delivered = false, error = error?.ifBlank { null } ?: "iOS 通知发送失败")
        }
        pendingNotifDelivery.remove(reqId)?.invoke(res)
    }

    fun completeTsnetRequest(reqId: Long, json: String) {
        pendingTsnet.remove(reqId)?.invoke(json)
    }

    fun completeQrScan(reqId: Long, scannedText: String?) {
        pendingQr.remove(reqId)?.invoke(scannedText)
    }

    fun completeMultiImagePick(reqId: Long, payloadsJson: String?) {
        val cb = pendingImages.remove(reqId) ?: return
        if (payloadsJson.isNullOrBlank()) {
            cb.invoke(emptyList())
            return
        }
        val parsed = runCatching {
            ProtocolJson.decodeFromString(ListSerializer(PickedImagePayload.serializer()), payloadsJson)
        }.onFailure { err ->
            logRuntimeEvent("IOS_IMAGE_PICK", "decode failed reqId=$reqId err=${err.message}")
        }.getOrDefault(emptyList())
        cb.invoke(parsed.filter { it.dataBase64.isNotBlank() })
    }

    fun completeFilePick(reqId: Long, payloadJson: String?) {
        val cb = pendingFiles.remove(reqId) ?: return
        if (payloadJson.isNullOrBlank()) {
            cb.invoke(FilePickOutcome())
            return
        }
        val parsed = runCatching {
            ProtocolJson.decodeFromString(FilePickOutcome.serializer(), payloadJson)
        }.onFailure { err ->
            logRuntimeEvent("IOS_FILE_PICK", "decode failed reqId=$reqId err=${err.message}")
        }.getOrDefault(FilePickOutcome())
        cb.invoke(parsed)
    }

    fun completeImagePick(reqId: Long, fileName: String?, mimeType: String?, dataBase64: String?) {
        val cb = pendingImages.remove(reqId) ?: return
        if (dataBase64.isNullOrBlank()) {
            cb.invoke(emptyList())
        } else {
            cb.invoke(
                listOf(
                    PickedImagePayload(
                        fileName = fileName?.ifBlank { null } ?: "image.jpg",
                        mimeType = mimeType?.ifBlank { null } ?: "image/jpeg",
                        dataBase64 = dataBase64,
                    ),
                ),
            )
        }
    }

    fun handleIncomingUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.startsWith("lework://", ignoreCase = true)) {
            logRuntimeEvent("DEEPLINK", "incoming uri=${redactUrlForLog(trimmed)}")
            incomingUriFlow.value = trimmed
        }
    }
}

private object IosDiscoveryBus {
    private val _combined = MutableStateFlow<List<String>>(emptyList())
    val combined: StateFlow<List<String>> = _combined.asStateFlow()
    private var bonjourList: List<String> = emptyList()
    private var tsnetList: List<String> = emptyList()

    fun updateBonjour(urls: List<String>) {
        bonjourList = urls
        _combined.value = (bonjourList + tsnetList).distinct()
    }

    fun updateTsnetProxies(urls: List<String>) {
        IosNativeBridge.tsnetProxyUrls = urls
        tsnetList = urls
        _combined.value = (bonjourList + tsnetList).distinct()
    }
}

/**
 * Minimal Keychain wrapper (generic passwords, this-device-only, available after first unlock so
 * background reconnects work; never synced to iCloud / backups).
 */
private object IosKeychain {
    private const val SERVICE = "dev.lework.lework"

    private fun baseQuery(account: String): CFMutableDictionaryRef? {
        val dict = CFDictionaryCreateMutable(
            null,
            0,
            kCFTypeDictionaryKeyCallBacks.ptr,
            kCFTypeDictionaryValueCallBacks.ptr,
        ) ?: return null
        val svc = CFStringCreateWithCString(null, SERVICE, kCFStringEncodingUTF8)
        val acc = CFStringCreateWithCString(null, account, kCFStringEncodingUTF8)
        if (svc == null || acc == null) {
            if (svc != null) CFRelease(svc)
            if (acc != null) CFRelease(acc)
            CFRelease(dict)
            return null
        }
        CFDictionaryAddValue(dict, kSecClass, kSecClassGenericPassword)
        CFDictionaryAddValue(dict, kSecAttrService, svc)
        CFDictionaryAddValue(dict, kSecAttrAccount, acc)
        CFRelease(svc)
        CFRelease(acc)
        return dict
    }

    fun get(account: String): String? {
        val query = baseQuery(account) ?: return null
        CFDictionaryAddValue(query, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(query, kSecMatchLimit, kSecMatchLimitOne)
        return memScoped {
            val out = alloc<CFTypeRefVar>()
            val status = SecItemCopyMatching(query, out.ptr)
            CFRelease(query)
            val ref = out.value
            if (status != errSecSuccess || ref == null) return@memScoped null
            try {
                val data: CFDataRef = ref.reinterpret()
                val len = CFDataGetLength(data).toInt()
                val bytes = CFDataGetBytePtr(data)?.reinterpret<ByteVar>()?.readBytes(len) ?: return@memScoped null
                bytes.decodeToString()
            } finally {
                CFRelease(ref)
            }
        }
    }

    fun set(account: String, value: String?) {
        baseQuery(account)?.let { q ->
            SecItemDelete(q)
            CFRelease(q)
        }
        if (value.isNullOrEmpty()) return
        val bytes = value.encodeToByteArray()
        val data = bytes.usePinned { pin ->
            CFDataCreate(null, pin.addressOf(0).reinterpret(), bytes.size.convert())
        } ?: return
        val query = baseQuery(account)
        if (query == null) {
            CFRelease(data)
            return
        }
        CFDictionaryAddValue(query, kSecValueData, data)
        CFDictionaryAddValue(query, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        SecItemAdd(query, null)
        CFRelease(data)
        CFRelease(query)
    }
}

private object IosBonjourScanner {
    private val _urls = MutableStateFlow<List<String>>(emptyList())
    val urls: StateFlow<List<String>> = _urls.asStateFlow()

    private var browser: NSNetServiceBrowser? = null
    private val activeServices = mutableListOf<NSNetService>()

    private val serviceDelegate = object : NSObject(), NSNetServiceDelegateProtocol {
        override fun netServiceDidResolveAddress(sender: NSNetService) {
            val port = sender.port.toInt()
            if (port <= 0) return
            val discovered = mutableListOf<String>()

            // 1. Resolved IPv4 socket addresses (fastest direct LAN connection)
            val addrList = sender.addresses
            if (addrList != null) {
                for (item in addrList) {
                    val data = item as? NSData ?: continue
                    if (data.length.toInt() < 8) continue
                    val ptr = data.bytes ?: continue
                    val sa = ptr.reinterpret<sockaddr>().pointed
                    if (sa.sa_family.toInt() == AF_INET) {
                        val raw = ptr.reinterpret<UByteVar>()
                        val b0 = raw[4].toInt()
                        val b1 = raw[5].toInt()
                        val b2 = raw[6].toInt()
                        val b3 = raw[7].toInt()
                        if (b0 != 127 && b0 != 0) {
                            discovered.add("https://$b0.$b1.$b2.$b3:$port")
                        }
                    }
                }
            }

            // 2. TXT `ips=` fallback advertised by Mac Hub
            val txtData = sender.TXTRecordData()
            if (txtData != null) {
                val dict = NSNetService.dictionaryFromTXTRecordData(txtData)
                val ipsData = dict["ips"] as? NSData
                if (ipsData != null && ipsData.length.toInt() > 0) {
                    val csv = NSString.create(data = ipsData, encoding = NSUTF8StringEncoding)?.toString().orEmpty()
                    for (ip in csv.split(',')) {
                        val clean = ip.trim()
                        if (clean.isNotEmpty()) {
                            discovered.add("https://$clean:$port")
                        }
                    }
                }
            }

            // 3. Bonjour `.local` hostname fallback
            val host = sender.hostName?.trim()?.trimEnd('.')
            if (!host.isNullOrEmpty()) {
                discovered.add("https://$host:$port")
            }

            if (discovered.isNotEmpty()) {
                val merged = (discovered + _urls.value).distinct()
                _urls.value = merged
                IosDiscoveryBus.updateBonjour(merged)
            }
        }
    }

    private val browserDelegate = object : NSObject(), NSNetServiceBrowserDelegateProtocol {
        override fun netServiceBrowser(
            browser: NSNetServiceBrowser,
            didFindService: NSNetService,
            moreComing: Boolean,
        ) {
            if (!activeServices.contains(didFindService)) {
                activeServices.add(didFindService)
            }
            didFindService.delegate = serviceDelegate
            didFindService.resolveWithTimeout(5.0)
        }
    }

    fun startOrRefresh() {
        dispatch_async(dispatch_get_main_queue()) {
            browser?.stop()
            activeServices.forEach { it.stop() }
            activeServices.clear()

            val nextBrowser = NSNetServiceBrowser()
            nextBrowser.delegate = browserDelegate
            browser = nextBrowser
            nextBrowser.searchForServicesOfType("_lework._tcp.", inDomain = "local.")
        }
    }
}

private object IosAppLifecycle {
    private val _isForeground = MutableStateFlow(true)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()
    private val _clipboardFocusEpoch = MutableStateFlow(0L)
    val clipboardFocusEpoch: StateFlow<Long> = _clipboardFocusEpoch.asStateFlow()
    private var registered = false
    private var activeObserver: Any? = null
    private var bgObserver: Any? = null

    fun ensureRegistered() {
        if (registered) return
        registered = true
        dispatch_async(dispatch_get_main_queue()) {
            val center = NSNotificationCenter.defaultCenter
            activeObserver = center.addObserverForName(
                name = UIApplicationDidBecomeActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                if (!_isForeground.value) {
                    logRuntimeEvent("IOS_LIFE", "UIApplicationDidBecomeActive")
                }
                _isForeground.value = true
                _clipboardFocusEpoch.value = _clipboardFocusEpoch.value + 1L
            }
            bgObserver = center.addObserverForName(
                name = UIApplicationDidEnterBackgroundNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                if (_isForeground.value) {
                    logRuntimeEvent("IOS_LIFE", "UIApplicationDidEnterBackground")
                }
                _isForeground.value = false
            }
        }
    }
}

actual fun platformName(): String =
    "${UIDevice.currentDevice.systemName()} ${UIDevice.currentDevice.systemVersion}"

actual fun appVersionLabel(): String {
    val info = NSBundle.mainBundle.infoDictionary
    val displayVer = (info?.get("LeworkDisplayVersion") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val shortVer = displayVer ?: (info?.get("CFBundleShortVersionString") as? String ?: "0.5.0")
    val buildVer = info?.get("CFBundleVersion") as? String ?: "1"
    return "v$shortVer ($buildVer)"
}

actual fun inspectClientDiagnostics(): ClientDiagnosticInfo {
    val info = NSBundle.mainBundle.infoDictionary
    val displayVer = (info?.get("LeworkDisplayVersion") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val shortVer = displayVer ?: (info?.get("CFBundleShortVersionString") as? String ?: "0.5.0")
    val buildVer = info?.get("CFBundleVersion") as? String ?: "1"
    val channel = (info?.get("LeworkBuildChannel") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: if (shortVer.contains("-dev")) "local" else "release"
    val bundleId = NSBundle.mainBundle.bundleIdentifier
    val prov = parseIosProvisioningMetadata()
    val signSummary = when {
        prov == null -> {
            val receiptUrl = NSBundle.mainBundle.appStoreReceiptURL
            val receiptPath = receiptUrl?.path
            val receiptExists = receiptPath != null && NSFileManager.defaultManager.fileExistsAtPath(receiptPath)
            when {
                receiptExists && receiptUrl.lastPathComponent == "sandboxReceipt" -> "TestFlight（Apple 分发）"
                receiptExists -> "App Store（Apple 分发）"
                else -> "未嵌入描述文件（模拟器或未签名）"
            }
        }
        prov.ttlDays != null && prov.ttlDays <= 14 -> {
            val daysPart = prov.remainingDays?.let { " · 剩 ${it} 天" }.orEmpty()
            val teamPart = prov.teamId?.let { " · Team $it" }.orEmpty()
            "个人开发（${prov.ttlDays} 天$teamPart$daysPart）"
        }
        else -> {
            val ttlPart = prov.ttlDays?.let { "${it} 天" } ?: "付费开发者"
            val daysPart = prov.remainingDays?.let { " · 剩 ${it} 天" }.orEmpty()
            val teamPart = prov.teamId?.let { " · Team $it" }.orEmpty()
            "Apple 开发者（$ttlPart$teamPart$daysPart）"
        }
    }
    val signDetail = prov?.let { p ->
        listOfNotNull(
            p.teamName?.let { "Team: $it" },
            p.teamId?.let { "ID: $it" },
            p.expirationIso?.let { "Expires: ${it.substringBefore('T')}" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
    }
    return ClientDiagnosticInfo(
        appVersion = "v$shortVer ($buildVer)",
        buildChannel = channel,
        platform = platformName(),
        osDetail = "${UIDevice.currentDevice.model} · ${platformName()}",
        signingSummary = signSummary,
        signingDetail = signDetail,
        bundleId = bundleId,
    )
}

actual fun epochMillis(): Long =
    (NSDate().timeIntervalSince1970 * 1000.0).toLong()

actual fun localDateTimeParts(epochMs: Long): LocalDateTimeParts {
    val date = NSDate.dateWithTimeIntervalSince1970(epochMs.toDouble() / 1000.0)
    val units = NSCalendarUnitYear or
        NSCalendarUnitMonth or
        NSCalendarUnitDay or
        NSCalendarUnitHour or
        NSCalendarUnitMinute or
        NSCalendarUnitSecond
    val comps = NSCalendar.currentCalendar.components(units, fromDate = date)
    return LocalDateTimeParts(
        year = comps.year.toInt(),
        month = comps.month.toInt(),
        day = comps.day.toInt(),
        hour = comps.hour.toInt(),
        minute = comps.minute.toInt(),
        second = comps.second.toInt(),
    )
}

actual fun localTimezoneId(): String =
    NSTimeZone.localTimeZone.name.ifBlank { "UTC" }

actual fun timezoneOffsetMinutes(timezoneId: String, epochMs: Long): Int? {
    val clean = timezoneId.trim()
    if (clean.isEmpty()) return null
    val tz = NSTimeZone.timeZoneWithName(clean) ?: return null
    val date = NSDate.dateWithTimeIntervalSince1970(epochMs.toDouble() / 1000.0)
    return (tz.secondsFromGMTForDate(date) / 60L).toInt()
}

actual fun observeAppForeground(): StateFlow<Boolean> {
    IosAppLifecycle.ensureRegistered()
    return IosAppLifecycle.isForeground
}

actual fun observeNetworkEpoch(): StateFlow<Long> = IosNativeBridge.networkEpochFlow.asStateFlow()

actual fun observeBonjourHubUrls(): StateFlow<List<String>> = IosDiscoveryBus.combined

actual fun startBonjourDiscovery() {
    IosBonjourScanner.startOrRefresh()
}

actual fun loadLastGoodHubUrl(): String? =
    NSUserDefaults.standardUserDefaults.stringForKey(KEY_LAST_GOOD_URL)?.takeIf { it.isNotBlank() }

actual fun saveLastGoodHubUrl(url: String?) {
    val d = NSUserDefaults.standardUserDefaults
    if (url.isNullOrBlank()) {
        d.removeObjectForKey(KEY_LAST_GOOD_URL)
    } else {
        d.setObject(url, forKey = KEY_LAST_GOOD_URL)
    }
    d.synchronize()
}

actual fun loadSavedRelayUrls(): List<String> =
    NSUserDefaults.standardUserDefaults
        .stringForKey(KEY_RELAY_URLS)
        .orEmpty()
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }

actual fun saveRelayUrls(urls: List<String>) {
    val d = NSUserDefaults.standardUserDefaults
    val cleaned = urls.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    if (cleaned.isEmpty()) {
        d.removeObjectForKey(KEY_RELAY_URLS)
    } else {
        d.setObject(cleaned.joinToString(","), forKey = KEY_RELAY_URLS)
    }
    d.synchronize()
}

actual fun candidateHubHttpUrls(): List<String> {
    val out = mutableListOf<String>()
    out.addAll(IosBonjourScanner.urls.value)
    out.addAll(IosNativeBridge.tsnetProxyUrls)
    val activeId = loadActiveHostId()
    val hosts = loadPairedHosts()
    if (activeId != null) {
        hosts.firstOrNull { it.hubId == activeId }?.let { out.addAll(it.endpoints) }
    }
    loadLastGoodHubUrl()?.let { out.add(it) }
    out.addAll(loadSavedRelayUrls())
    for (h in hosts) {
        out.addAll(h.endpoints)
    }
    (NSBundle.mainBundle.objectForInfoDictionaryKey("LeworkBootstrapRelay") as? String)
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !it.startsWith("$(") }
        ?.let { out.add(dev.lework.security.normalizeHubBaseUrl(it)) }
    out.add("https://127.0.0.1:64450")
    return out.distinct()
}

actual fun loadSavedAccessToken(): String? =
    IosKeychain.get(KC_ACCOUNT_TOKEN)?.takeIf { it.isNotBlank() }

actual fun loadSavedAuthUserName(): String? =
    IosKeychain.get(KC_ACCOUNT_USER)

actual fun saveAuthSession(token: String?, userName: String?) {
    if (token.isNullOrBlank()) {
        IosKeychain.set(KC_ACCOUNT_TOKEN, null)
        IosKeychain.set(KC_ACCOUNT_USER, null)
    } else {
        IosKeychain.set(KC_ACCOUNT_TOKEN, token)
        IosKeychain.set(KC_ACCOUNT_USER, userName ?: "Owner")
    }
}

actual fun loadPinnedHubFingerprints(): Set<String> =
    IosKeychain.get(KC_ACCOUNT_PINS).orEmpty()
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.length == 64 }
        .toSet()

actual fun savePinnedHubFingerprints(fingerprints: Set<String>) {
    IosKeychain.set(KC_ACCOUNT_PINS, fingerprints.joinToString(",").ifEmpty { null })
}

actual fun loadSessionPrefs(): SavedSessionPrefs {
    val d = NSUserDefaults.standardUserDefaults
    val favs = d.stringForKey("lework_pref_fav_models")
        .orEmpty()
        .split('|')
        .map { it.trim() }
        .filter { it.contains(':') }
    val pinned = d.stringForKey("lework_pref_pinned_sessions")
        .orEmpty()
        .split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val pinnedPortals = decodePinnedPortals(d.stringForKey("lework_pref_pinned_portals"))
        ?: emptyList()
    val collapsedGroups = d.stringForKey("lework_pref_collapsed_project_groups")
        .orEmpty()
        .split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    val unreadKeys = d.stringForKey("lework_pref_unread_sessions")
        .orEmpty()
        .split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    val trackedActiveKeys = d.stringForKey("lework_pref_tracked_active_sessions")
        .orEmpty()
        .split('|')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    val groupByProject = when (d.stringForKey("lework_pref_sidebar_group_by_project")?.trim()?.lowercase()) {
        "false" -> false
        else -> true
    }
    val localNotificationsEnabled = when (d.stringForKey("lework_pref_local_notifications_enabled")?.trim()?.lowercase()) {
        "false" -> false
        else -> true
    }
    val notifyFocusedOther = when (d.stringForKey("lework_pref_notify_focused_other")?.trim()?.lowercase()) {
        "false" -> false
        else -> true
    }
    val autoDetectClipboardShare = when (d.stringForKey("lework_pref_auto_detect_clipboard_share")?.trim()?.lowercase()) {
        "false" -> false
        else -> true
    }
    return SavedSessionPrefs(
        engineId = d.stringForKey(KEY_PREF_ENGINE)?.ifBlank { null } ?: "claude",
        providerId = d.stringForKey(KEY_PREF_PROVIDER)?.ifBlank { null },
        modelId = d.stringForKey(KEY_PREF_MODEL)?.ifBlank { null },
        reasoningEffort = d.stringForKey(KEY_PREF_EFFORT)?.ifBlank { null } ?: "medium",
        mode = d.stringForKey(KEY_PREF_MODE)?.ifBlank { null } ?: "ask",
        workspacePath = d.stringForKey(KEY_PREF_WORKSPACE).orEmpty(),
        lastModelByEngine = decodeModelChoices(d.stringForKey("lework_pref_engine_models")),
        favoriteModelKeys = favs,
        pinnedSessionIds = pinned,
        pinnedPortals = pinnedPortals,
        dismissedUpdateTag = d.stringForKey("lework_pref_dismissed_update_tag")?.ifBlank { null },
        sidebarGroupByProject = groupByProject,
        collapsedProjectGroupKeys = collapsedGroups,
        unreadSessionKeys = unreadKeys,
        trackedActiveSessionKeys = trackedActiveKeys,
        themeMode = d.stringForKey("lework_pref_theme_mode")?.ifBlank { null } ?: "everforest",
        localNotificationsEnabled = localNotificationsEnabled,
        notifyWhenFocusedOtherSession = notifyFocusedOther,
        autoDetectClipboardShare = autoDetectClipboardShare,
    )
}

actual fun saveSessionPrefs(prefs: SavedSessionPrefs) {
    val d = NSUserDefaults.standardUserDefaults
    d.setObject(encodeModelChoices(prefs.lastModelByEngine), forKey = "lework_pref_engine_models")
    d.setObject(prefs.engineId, forKey = KEY_PREF_ENGINE)
    if (prefs.providerId != null) d.setObject(prefs.providerId, forKey = KEY_PREF_PROVIDER)
    else d.removeObjectForKey(KEY_PREF_PROVIDER)
    if (prefs.modelId != null) d.setObject(prefs.modelId, forKey = KEY_PREF_MODEL)
    else d.removeObjectForKey(KEY_PREF_MODEL)
    d.setObject(prefs.reasoningEffort, forKey = KEY_PREF_EFFORT)
    d.setObject(prefs.mode, forKey = KEY_PREF_MODE)
    d.setObject(prefs.workspacePath, forKey = KEY_PREF_WORKSPACE)
    if (prefs.favoriteModelKeys.isNotEmpty()) {
        d.setObject(prefs.favoriteModelKeys.joinToString("|"), forKey = "lework_pref_fav_models")
    } else {
        d.removeObjectForKey("lework_pref_fav_models")
    }
    if (prefs.pinnedSessionIds.isNotEmpty()) {
        d.setObject(prefs.pinnedSessionIds.joinToString("|"), forKey = "lework_pref_pinned_sessions")
    } else {
        d.removeObjectForKey("lework_pref_pinned_sessions")
    }
    val cleanPinnedPortals = sanitizePinnedPortals(prefs.pinnedPortals)
    if (cleanPinnedPortals.isNotEmpty()) {
        d.setObject(encodePinnedPortals(cleanPinnedPortals), forKey = "lework_pref_pinned_portals")
    } else {
        d.removeObjectForKey("lework_pref_pinned_portals")
    }
    if (!prefs.dismissedUpdateTag.isNullOrBlank()) {
        d.setObject(prefs.dismissedUpdateTag, forKey = "lework_pref_dismissed_update_tag")
    } else {
        d.removeObjectForKey("lework_pref_dismissed_update_tag")
    }
    d.setObject(if (prefs.sidebarGroupByProject) "true" else "false", forKey = "lework_pref_sidebar_group_by_project")
    d.setObject(
        if (prefs.localNotificationsEnabled) "true" else "false",
        forKey = "lework_pref_local_notifications_enabled",
    )
    d.setObject(
        if (prefs.notifyWhenFocusedOtherSession) "true" else "false",
        forKey = "lework_pref_notify_focused_other",
    )
    d.setObject(
        if (prefs.autoDetectClipboardShare) "true" else "false",
        forKey = "lework_pref_auto_detect_clipboard_share",
    )
    if (prefs.collapsedProjectGroupKeys.isNotEmpty()) {
        d.setObject(
            prefs.collapsedProjectGroupKeys.joinToString("|"),
            forKey = "lework_pref_collapsed_project_groups",
        )
    } else {
        d.removeObjectForKey("lework_pref_collapsed_project_groups")
    }
    if (prefs.unreadSessionKeys.isNotEmpty()) {
        d.setObject(
            prefs.unreadSessionKeys.distinct().joinToString("|"),
            forKey = "lework_pref_unread_sessions",
        )
    } else {
        d.removeObjectForKey("lework_pref_unread_sessions")
    }
    if (prefs.trackedActiveSessionKeys.isNotEmpty()) {
        d.setObject(
            prefs.trackedActiveSessionKeys.distinct().joinToString("|"),
            forKey = "lework_pref_tracked_active_sessions",
        )
    } else {
        d.removeObjectForKey("lework_pref_tracked_active_sessions")
    }
    d.setObject(prefs.themeMode, forKey = "lework_pref_theme_mode")
    d.synchronize()
}

actual fun openExternalUrl(url: String) {
    logRuntimeEvent("EXTERNAL_URL", "open ${redactUrlForLog(url)}")
    val nsUrl = NSURL.URLWithString(url) ?: return
    dispatch_async(dispatch_get_main_queue()) {
        UIApplication.sharedApplication.openURL(
            nsUrl,
            options = emptyMap<Any?, Any>(),
            completionHandler = null,
        )
    }
}

actual fun canOpenLocalFileExternally(path: String): Boolean = false

actual fun openLocalFileExternally(path: String): Boolean = false

private var lastAppWrittenPasteboardChangeCount: Long? = null

actual fun copyTextToClipboard(text: String): Boolean =
    runCatching {
        val pb = UIPasteboard.generalPasteboard
        pb.string = text
        lastAppWrittenPasteboardChangeCount = pb.changeCount.toLong()
    }.isSuccess

actual fun copyRichTableToClipboard(plainTsv: String, htmlTable: String): Boolean =
    runCatching {
        val pb = UIPasteboard.generalPasteboard
        pb.string = plainTsv
        lastAppWrittenPasteboardChangeCount = pb.changeCount.toLong()
    }.isSuccess

actual fun createPlainTextClipEntry(text: String): ClipEntry? = null

private fun iosTsnetStateDir(): String {
    val dirs = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
    val base = (dirs.firstOrNull() as? String)?.takeIf { it.isNotBlank() } ?: "/tmp"
    val target = "$base/lework-tsnet"
    runCatching {
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = target,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        // Exclude tsnet WireGuard/node keys from iCloud / iTunes backups
        NSURL.fileURLWithPath(target).setResourceValue(true, forKey = NSURLIsExcludedFromBackupKey, error = null)
    }
    return target
}

private fun iosTsnetHostname(): String {
    val raw = UIDevice.currentDevice.name
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifEmpty { "iphone" }
    return "lework-ios-${raw.take(24)}"
}

private fun parseMobileTsnetJson(rawJson: String): MobileTsnetStatus {
    val hasBridge = IosNativeBridge.delegate != null
    val parsed = runCatching {
        ProtocolJson.decodeFromString(MobileTsnetStatus.serializer(), rawJson)
    }.getOrElse { err ->
        MobileTsnetStatus(
            available = hasBridge,
            backendState = "Error",
            error = err.message ?: "Invalid tsnet JSON",
        )
    }
    val orderedPeers = prioritizeTsnetPeers(parsed.peers, loadPairedHosts(), loadActiveHostId())
    val withAvail = parsed.copy(available = hasBridge, peers = orderedPeers)
    val liveProxies = orderedPeers
        .filterNot { it.isMobileClientNode() }
        .ifEmpty { orderedPeers }
        .mapNotNull { it.localProxyUrl?.takeIf { u -> u.isNotBlank() } }
    IosDiscoveryBus.updateTsnetProxies(liveProxies)
    return withAvail
}

private object IosTsnetIdentityStore {
    @kotlin.concurrent.Volatile
    private var lastSyncedEncoded: String? = null

    private fun readUtf8File(path: String): String? {
        val data = NSData.create(contentsOfFile = path) ?: return null
        if (data.length.toInt() <= 0) return null
        return NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
    }

    private fun writeUtf8FileAtomic(path: String, content: String): Boolean {
        val nsStr = NSString.create(string = content)
        val data = nsStr.dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        val ok = data.writeToFile(path, atomically = true)
        if (ok) {
            runCatching {
                NSFileManager.defaultManager.setAttributes(
                    attributes = mapOf(NSFilePosixPermissions to NSNumber.numberWithInt(POSIX_OWNER_READ_WRITE)),
                    ofItemAtPath = path,
                    error = null,
                )
            }
        }
        return ok
    }

    fun loadVault(): TsnetIdentityVaultSnapshot? =
        decodeTsnetIdentityVault(IosKeychain.get(KC_ACCOUNT_TSNET_IDENTITY))

    fun restoreToStateDirIfNeeded(stateDir: String) {
        val statePath = "$stateDir/tailscaled.state"
        val existing = readUtf8File(statePath)
        val vault = loadVault()
        if (!shouldRestoreTsnetState(existing, vault) || vault == null) return
        if (!writeUtf8FileAtomic(statePath, vault.tailscaledStateJson)) return

        encodeTsnetBridgeSettingsJson(vault.controlUrl)?.let { settingsJson ->
            writeUtf8FileAtomic("$stateDir/bridge-settings.json", settingsJson)
        }
        val d = NSUserDefaults.standardUserDefaults
        d.setBool(true, forKey = KEY_TSNET_ENABLED)
        vault.controlUrl?.let { d.setObject(it, forKey = KEY_TSNET_CONTROL_URL) }
        d.synchronize()
        lastSyncedEncoded = encodeTsnetIdentityVault(
            tailscaledStateJson = vault.tailscaledStateJson,
            controlUrl = vault.controlUrl,
            enabled = vault.enabled,
        )
        logRuntimeEvent("IOS_TSNET", "restored persisted device identity from Keychain vault")
    }

    fun backupFromStateDirIfAuthenticated(stateDir: String, controlUrl: String?) {
        val raw = readUtf8File("$stateDir/tailscaled.state") ?: return
        val encoded = encodeTsnetIdentityVault(
            tailscaledStateJson = raw,
            controlUrl = controlUrl,
            enabled = true,
        ) ?: return
        if (encoded == lastSyncedEncoded) return
        IosKeychain.set(KC_ACCOUNT_TSNET_IDENTITY, encoded)
        lastSyncedEncoded = encoded
        logRuntimeEvent("IOS_TSNET", "synced authenticated device identity to Keychain vault")
    }

    fun clearVault() {
        lastSyncedEncoded = null
        IosKeychain.set(KC_ACCOUNT_TSNET_IDENTITY, null)
    }

    fun clearVaultAndLocalFiles(stateDir: String) {
        clearVault()
        val fm = NSFileManager.defaultManager
        for (name in listOf("tailscaled.state", "tailscaled.state.lkg", "bridge-settings.json")) {
            runCatching { fm.removeItemAtPath("$stateDir/$name", error = null) }
        }
    }
}

actual fun isMobileTsnetAvailable(): Boolean = IosNativeBridge.delegate != null

actual suspend fun startMobileTsnet(controlUrl: String?): MobileTsnetStatus {
    val d = IosNativeBridge.delegate
        ?: return MobileTsnetStatus(available = false, backendState = "Unavailable")
    val stateDir = iosTsnetStateDir()
    IosTsnetIdentityStore.restoreToStateDirIfNeeded(stateDir)
    val host = iosTsnetHostname()
    val ctrl = (controlUrl ?: loadSavedTsnetControlUrl()).orEmpty()
    val raw = suspendCancellableCoroutine<String> { cont ->
        var reqId: Long? = null
        cont.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                reqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (!cont.isActive) return@dispatch_async
            val id = IosNativeBridge.allocTsnetCallback { json ->
                if (cont.isActive) cont.resume(json)
            }
            reqId = id
            d.tsnetStart(stateDir, host, ctrl, "", id)
        }
    }
    return parseMobileTsnetJson(raw).also { parsed ->
        if (parsed.backendState == "Running") {
            IosTsnetIdentityStore.backupFromStateDirIfAuthenticated(stateDir, ctrl.ifBlank { null })
        }
    }
}

actual suspend fun queryMobileTsnetStatus(): MobileTsnetStatus {
    val d = IosNativeBridge.delegate
        ?: return MobileTsnetStatus(available = false, backendState = "Unavailable")
    val raw = suspendCancellableCoroutine<String> { cont ->
        var reqId: Long? = null
        cont.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                reqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (!cont.isActive) return@dispatch_async
            val id = IosNativeBridge.allocTsnetCallback { json ->
                if (cont.isActive) cont.resume(json)
            }
            reqId = id
            d.tsnetStatus(id)
        }
    }
    return parseMobileTsnetJson(raw).also { parsed ->
        if (parsed.backendState == "Running") {
            IosTsnetIdentityStore.backupFromStateDirIfAuthenticated(
                iosTsnetStateDir(),
                loadSavedTsnetControlUrl(),
            )
        }
    }
}

actual suspend fun ensureMobileTsnetForwarder(tailscaleIp: String): String? {
    val cleanIp = tailscaleIp.trim()
    if (cleanIp.isEmpty()) return null
    val d = IosNativeBridge.delegate ?: return null
    val raw = suspendCancellableCoroutine<String> { cont ->
        var reqId: Long? = null
        cont.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                reqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (!cont.isActive) return@dispatch_async
            val id = IosNativeBridge.allocTsnetCallback { json ->
                if (cont.isActive) cont.resume(json)
            }
            reqId = id
            d.tsnetEnsureForwarder(cleanIp, id)
        }
    }
    return runCatching {
        val parsed = ProtocolJson.decodeFromString(TsnetEnsureForwarderResult.serializer(), raw)
        if (parsed.ok) parsed.localProxyUrl?.takeIf { it.isNotBlank() } else null
    }.getOrNull()
}

actual suspend fun loginMobileTsnet(controlUrl: String?, authKey: String?): MobileTsnetStatus {
    val d = IosNativeBridge.delegate
        ?: return MobileTsnetStatus(available = false, backendState = "Unavailable")
    val stateDir = iosTsnetStateDir()
    IosTsnetIdentityStore.restoreToStateDirIfNeeded(stateDir)
    val host = iosTsnetHostname()
    val ctrl = (controlUrl ?: loadSavedTsnetControlUrl()).orEmpty()
    val key = authKey.orEmpty()
    val raw = suspendCancellableCoroutine<String> { cont ->
        var startReqId: Long? = null
        var loginReqId: Long? = null
        cont.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                startReqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
                loginReqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (!cont.isActive) return@dispatch_async
            val startId = IosNativeBridge.allocTsnetCallback { _ ->
                if (!cont.isActive) return@allocTsnetCallback
                val loginId = IosNativeBridge.allocTsnetCallback { json ->
                    if (cont.isActive) cont.resume(json)
                }
                loginReqId = loginId
                d.tsnetLogin(ctrl, key, loginId)
            }
            startReqId = startId
            d.tsnetStart(stateDir, host, ctrl, key, startId)
        }
    }
    return parseMobileTsnetJson(raw).also { parsed ->
        if (parsed.backendState == "Running") {
            IosTsnetIdentityStore.backupFromStateDirIfAuthenticated(stateDir, ctrl.ifBlank { null })
        }
    }
}

actual suspend fun logoutMobileTsnet(): MobileTsnetStatus {
    val d = IosNativeBridge.delegate
        ?: return MobileTsnetStatus(available = false, backendState = "Unavailable")
    val raw = suspendCancellableCoroutine<String> { cont ->
        var reqId: Long? = null
        cont.invokeOnCancellation {
            dispatch_async(dispatch_get_main_queue()) {
                reqId?.let { IosNativeBridge.cancelTsnetCallback(it) }
            }
        }
        dispatch_async(dispatch_get_main_queue()) {
            if (!cont.isActive) return@dispatch_async
            val id = IosNativeBridge.allocTsnetCallback { json ->
                if (cont.isActive) cont.resume(json)
            }
            reqId = id
            d.tsnetLogout(id)
        }
    }
    IosTsnetIdentityStore.clearVaultAndLocalFiles(iosTsnetStateDir())
    IosDiscoveryBus.updateTsnetProxies(emptyList())
    return parseMobileTsnetJson(raw)
}

actual fun loadSavedTsnetEnabled(): Boolean {
    if (NSUserDefaults.standardUserDefaults.boolForKey(KEY_TSNET_ENABLED)) return true
    return IosTsnetIdentityStore.loadVault()?.enabled == true
}

actual fun saveTsnetEnabled(enabled: Boolean, controlUrl: String?) {
    if (!enabled) {
        IosTsnetIdentityStore.clearVault()
    }
    val d = NSUserDefaults.standardUserDefaults
    d.setBool(enabled, forKey = KEY_TSNET_ENABLED)
    if (controlUrl != null) {
        val clean = controlUrl.trim()
        if (clean.isEmpty()) d.removeObjectForKey(KEY_TSNET_CONTROL_URL)
        else d.setObject(clean, forKey = KEY_TSNET_CONTROL_URL)
    }
    d.synchronize()
}

actual fun loadSavedTsnetControlUrl(): String? =
    NSUserDefaults.standardUserDefaults.stringForKey(KEY_TSNET_CONTROL_URL)?.takeIf { it.isNotBlank() }
        ?: IosTsnetIdentityStore.loadVault()?.controlUrl

actual fun canScanQrCode(): Boolean = IosNativeBridge.delegate != null

actual fun requestQrCodeScan(onResult: (String?) -> Unit) {
    val d = IosNativeBridge.delegate
    if (d == null) {
        onResult(null)
    } else {
        dispatch_async(dispatch_get_main_queue()) {
            val id = IosNativeBridge.allocQrCallback(onResult)
            d.presentQrScanner(id)
        }
    }
}

actual fun observeIncomingPairingUri(): StateFlow<String?> = IosNativeBridge.incomingUriFlow.asStateFlow()

actual fun consumeIncomingPairingUri() {
    IosNativeBridge.incomingUriFlow.value = null
}

actual fun loadPairedHosts(): List<PairedHost> {
    val raw = NSUserDefaults.standardUserDefaults.stringForKey(KEY_PAIRED_HOSTS) ?: return emptyList()
    return runCatching {
        ProtocolJson.decodeFromString(ListSerializer(PairedHost.serializer()), raw)
    }.getOrDefault(emptyList())
}

actual fun savePairedHosts(hosts: List<PairedHost>) {
    val d = NSUserDefaults.standardUserDefaults
    if (hosts.isEmpty()) {
        d.removeObjectForKey(KEY_PAIRED_HOSTS)
    } else {
        val raw = ProtocolJson.encodeToString(ListSerializer(PairedHost.serializer()), hosts)
        d.setObject(raw, forKey = KEY_PAIRED_HOSTS)
    }
    d.synchronize()
}

actual fun loadActiveHostId(): String? =
    NSUserDefaults.standardUserDefaults.stringForKey(KEY_ACTIVE_HOST_ID)?.takeIf { it.isNotBlank() }

actual fun saveActiveHostId(hubId: String?) {
    val d = NSUserDefaults.standardUserDefaults
    if (hubId.isNullOrBlank()) d.removeObjectForKey(KEY_ACTIVE_HOST_ID)
    else d.setObject(hubId, forKey = KEY_ACTIVE_HOST_ID)
    d.synchronize()
}

actual fun loadHostAccessToken(hubId: String): String? =
    IosKeychain.get("hub.token.$hubId")?.takeIf { it.isNotBlank() }

actual fun saveHostAccessToken(hubId: String, token: String?) {
    IosKeychain.set("hub.token.$hubId", token?.takeIf { it.isNotBlank() })
}

internal actual fun loadMobileOAuthSession(hubId: String): String? =
    IosKeychain.get("hub.oauth.$hubId")

internal actual fun saveMobileOAuthSession(hubId: String, session: String?) {
    IosKeychain.set("hub.oauth.$hubId", session)
}

actual fun canPickImages(): Boolean = IosNativeBridge.delegate != null

actual fun canPickFiles(): Boolean = IosNativeBridge.delegate != null

actual fun canCaptureCameraImage(): Boolean = IosNativeBridge.delegate != null

actual fun requestImagePick(onResult: (PickedImagePayload?) -> Unit) {
    requestMultiImagePick(source = ImagePickSource.LIBRARY, maxCount = 1) { list ->
        onResult(list.firstOrNull())
    }
}

actual fun requestMultiImagePick(
    source: ImagePickSource,
    maxCount: Int,
    onResult: (List<PickedImagePayload>) -> Unit,
) {
    val d = IosNativeBridge.delegate
    if (d == null) {
        onResult(emptyList())
    } else {
        val clamped = maxCount.coerceIn(1, 4)
        val useCamera = source == ImagePickSource.CAMERA
        dispatch_async(dispatch_get_main_queue()) {
            val id = IosNativeBridge.allocImagesCallback(onResult)
            d.presentImagePicker(id, useCamera, clamped)
        }
    }
}

actual fun requestFilePick(
    maxCount: Int,
    onResult: (FilePickOutcome) -> Unit,
) {
    val d = IosNativeBridge.delegate
    if (d == null) {
        onResult(FilePickOutcome())
    } else {
        val clamped = maxCount.coerceIn(1, MAX_ATTACHED_FILES)
        dispatch_async(dispatch_get_main_queue()) {
            val id = IosNativeBridge.allocFilesCallback(onResult)
            d.presentFilePicker(id, clamped)
        }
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

private data class IosProvisioningMetadata(
    val teamId: String?,
    val teamName: String?,
    val ttlDays: Int?,
    val expirationIso: String?,
    val remainingHours: Int?,
) {
    val remainingDays: Int?
        get() = remainingHours?.let { (it / 24).coerceAtLeast(0) }
}

private fun parseIosProvisioningMetadata(): IosProvisioningMetadata? {
    val path = NSBundle.mainBundle.pathForResource("embedded", ofType = "mobileprovision") ?: return null
    val data = NSData.create(contentsOfFile = path) ?: return null
    val len = data.length.toInt()
    if (len <= 0 || len > 512 * 1024) return null
    val ptr = data.bytes?.reinterpret<ByteVar>() ?: return null
    val rawBytes = ptr.readBytes(len)
    val latin1 = buildString(rawBytes.size) {
        for (b in rawBytes) append((b.toInt() and 0xFF).toChar())
    }
    val expIso = Regex("<key>ExpirationDate</key>\\s*<date>([^<]+)</date>").find(latin1)?.groupValues?.get(1)?.trim()
    val expEpochSec = expIso?.let { parseIso8601UtcEpochSeconds(it) }
    val remainingHours = expEpochSec?.let {
        val nowEpochSec = NSDate().timeIntervalSince1970.toLong()
        ((it - nowEpochSec) / 3600L).toInt()
    }
    val teamId = Regex("<key>TeamIdentifier</key>\\s*<array>\\s*<string>([^<]+)</string>")
        .find(latin1)?.groupValues?.get(1)?.trim()
    val teamName = Regex("<key>TeamName</key>\\s*<string>([^<]+)</string>")
        .find(latin1)?.groupValues?.get(1)?.trim()
    val ttlDays = Regex("<key>TimeToLive</key>\\s*<integer>(\\d+)</integer>")
        .find(latin1)?.groupValues?.get(1)?.toIntOrNull()
    return IosProvisioningMetadata(
        teamId = teamId,
        teamName = teamName,
        ttlDays = ttlDays,
        expirationIso = expIso,
        remainingHours = remainingHours,
    )
}

actual fun signingExpiryRemainingHours(): Int? {
    val remainingHours = parseIosProvisioningMetadata()?.remainingHours ?: return null
    // Only surface reminder when provisioning profile is within <= 8 days of expiry
    return if (remainingHours <= 192) remainingHours else null
}

private fun parseIso8601UtcEpochSeconds(iso: String): Long? {
    val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})Z$").find(iso) ?: return null
    val year = m.groupValues[1].toIntOrNull() ?: return null
    val month = m.groupValues[2].toIntOrNull() ?: return null
    val day = m.groupValues[3].toIntOrNull() ?: return null
    val hour = m.groupValues[4].toIntOrNull() ?: return null
    val min = m.groupValues[5].toIntOrNull() ?: return null
    val sec = m.groupValues[6].toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..31) return null

    fun isLeap(y: Int): Boolean = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)
    var days = 0L
    for (y in 1970 until year) {
        days += if (isLeap(y)) 366L else 365L
    }
    val monthLengths = intArrayOf(31, if (isLeap(year)) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
    for (idx in 0 until (month - 1)) {
        days += monthLengths[idx]
    }
    days += (day - 1)
    return days * 86_400L + hour * 3_600L + min * 60L + sec
}

actual fun dismissNativeKeyboard() {
    dispatch_async(dispatch_get_main_queue()) {
        UIApplication.sharedApplication.sendAction(
            action = NSSelectorFromString("resignFirstResponder"),
            to = null,
            from = null,
            forEvent = null,
        )
        @Suppress("DEPRECATION")
        UIApplication.sharedApplication.keyWindow?.endEditing(true)
    }
}

internal actual fun observeApnsEndpoint(): kotlinx.coroutines.flow.Flow<AttentionEndpoint?> {
    IosNativeBridge.delegate?.requestApnsRegistration()
    return IosNativeBridge.attentionEndpoint
}

actual fun isDesktopPlatform(): Boolean = false

actual fun isDevPreviewBuild(): Boolean = false

actual fun observeClipboardFocusEpoch(): StateFlow<Long> {
    IosAppLifecycle.ensureRegistered()
    return IosAppLifecycle.clipboardFocusEpoch
}

actual fun probeClipboardMetadata(): ClipboardProbeMetadata = runCatching {
    IosAppLifecycle.ensureRegistered()
    val readableNow = IosAppLifecycle.isForeground.value
    if (!readableNow) {
        return@runCatching ClipboardProbeMetadata(readableNow = false)
    }
    val pb = UIPasteboard.generalPasteboard
    val count = pb.changeCount.toLong()
    ClipboardProbeMetadata(
        changeToken = count.toString(),
        hasText = pb.hasStrings,
        readableNow = true,
        fromSelf = lastAppWrittenPasteboardChangeCount == count,
    )
}.getOrDefault(ClipboardProbeMetadata(readableNow = false))

actual fun readTextFromClipboard(): String? =
    UIPasteboard.generalPasteboard.string?.takeIf { it.isNotBlank() }

actual fun readImagesFromClipboard(maxCount: Int): List<PickedImagePayload> = runCatching {
    val pb = UIPasteboard.generalPasteboard
    val limit = maxCount.coerceIn(1, 4)
    val directImages = if (pb.hasImages) {
        pb.images?.mapNotNull { it as? UIImage }?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(pb.image)
    } else {
        emptyList()
    }
    val uiImages = directImages.ifEmpty {
        val fallbackTypes = listOf(
            "public.png",
            "public.jpeg",
            "public.heic",
            "public.heif",
            "com.compuserve.gif",
            "org.webmproject.webp",
            "public.tiff",
        )
        fallbackTypes.firstNotNullOfOrNull { uti ->
            pb.dataForPasteboardType(uti)?.let { UIImage.imageWithData(it) }
        }?.let { listOf(it) } ?: emptyList()
    }
    if (uiImages.isEmpty()) return@runCatching emptyList()

    val ts = epochMillis()
    uiImages.take(limit).mapIndexedNotNull { idx, img ->
        encodeIosClipboardImage(img, ts, idx + 1)
    }
}.getOrDefault(emptyList())

private fun encodeIosClipboardImage(
    image: UIImage,
    ts: Long,
    index: Int,
): PickedImagePayload? = runCatching {
    val jpegData = UIImageJPEGRepresentation(image, 0.85)
    val pngData = if (jpegData == null) UIImagePNGRepresentation(image) else null
    val data = jpegData ?: pngData ?: return@runCatching null
    val rawMime = if (jpegData != null) "image/jpeg" else "image/png"

    val len = data.length.toInt()
    if (len <= 0 || len > 20 * 1024 * 1024) return@runCatching null
    val rawBytes = data.bytes?.reinterpret<ByteVar>()?.readBytes(len) ?: return@runCatching null

    val skiaImg = SkiaImage.makeFromEncoded(rawBytes)
    try {
        val thumbB64 = runCatching {
            val maxThumb = 520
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
                            Base64.encode(encoded.bytes).takeIf { it.length <= 240_000 }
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

        val (finalMime, finalBytes) = if (rawBytes.size <= 700_000) {
            rawMime to rawBytes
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
                        val scale = minOf(dim.toFloat() / skiaImg.width.toFloat(), dim.toFloat() / skiaImg.height.toFloat(), 1f)
                        val w = (skiaImg.width * scale).toInt().coerceAtLeast(1)
                        val h = (skiaImg.height * scale).toInt().coerceAtLeast(1)
                        val surface = SkiaSurface.makeRaster(ImageInfo.makeN32Premul(w, h))
                        try {
                            surface.canvas.drawImageRect(
                                skiaImg,
                                Rect.makeWH(skiaImg.width.toFloat(), skiaImg.height.toFloat()),
                                Rect.makeWH(w.toFloat(), h.toFloat()),
                            )
                            surface.makeImageSnapshot().also { cachedSnapshot = it }
                        } finally {
                            surface.close()
                        }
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
            val finalJpg = encodedBytes ?: return@runCatching null
            "image/jpeg" to finalJpg
        }

        val finalExt = if (finalMime == "image/png") "png" else "jpg"
        PickedImagePayload(
            fileName = "clipboard_${ts}_$index.$finalExt",
            mimeType = finalMime,
            dataBase64 = Base64.encode(finalBytes),
            thumbnailBase64 = thumbB64,
        )
    } finally {
        skiaImg.close()
    }
}.getOrNull()

actual fun canConnectViaSsh(): Boolean = false

actual fun listSshConfigHosts(): List<String> = emptyList()

actual suspend fun requestSshHostPairingLink(sshTarget: String): Result<String> =
    Result.failure(UnsupportedOperationException("仅桌面端支持通过本机 SSH 直连远程主机"))

actual fun inspectGlobalCliStatus(): GlobalCliInstallStatus = GlobalCliInstallStatus(supported = false)

actual suspend fun installGlobalCliCommand(): Result<GlobalCliInstallStatus> =
    Result.failure(UnsupportedOperationException("仅桌面端支持注册全局 lework 命令"))

actual suspend fun uninstallGlobalCliCommand(): Result<GlobalCliInstallStatus> =
    Result.failure(UnsupportedOperationException("仅桌面端支持移除全局 lework 命令"))

private object IosRuntimeLogger {
    private const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    private val queue = dispatch_queue_create("dev.lework.runtimelog", null)

    fun logPath(): String? {
        val dirs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        val base = (dirs.firstOrNull() as? String)?.takeIf { it.isNotBlank() } ?: return null
        return "$base/lework-runtime.log"
    }

    fun append(tag: String, message: String) {
        val safeTag = tag.trim().ifEmpty { "APP" }.take(24)
        val clean = sanitizeRuntimeLogMessage(message)
        val line = formatRuntimeLogLine(epochMillis(), safeTag, clean)
        println("[Lework/$safeTag] $clean")
        val path = logPath() ?: return
        dispatch_async(queue) {
            runCatching {
                val fm = NSFileManager.defaultManager
                val attrs = fm.attributesOfItemAtPath(path, error = null)
                val size = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
                if (size >= MAX_LOG_BYTES) {
                    val rotated = "$path.1"
                    fm.removeItemAtPath(rotated, error = null)
                    fm.moveItemAtPath(path, toPath = rotated, error = null)
                }
                val fp = fopen(path, "a")
                if (fp != null) {
                    try {
                        fputs(line + "\n", fp)
                    } finally {
                        fclose(fp)
                    }
                }
            }
        }
    }
}

actual fun logRuntimeEvent(tag: String, message: String) {
    IosRuntimeLogger.append(tag, message)
}

actual fun runtimeLogFilePath(): String? = IosRuntimeLogger.logPath()

private fun detectIosInstallChannel(): IosInstallChannel {
    if (parseIosProvisioningMetadata() != null) return IosInstallChannel.DEVELOPMENT
    val receiptUrl = NSBundle.mainBundle.appStoreReceiptURL
    val receiptPath = receiptUrl?.path
    val receiptExists = receiptPath != null && NSFileManager.defaultManager.fileExistsAtPath(receiptPath)
    return when {
        receiptExists && receiptUrl.lastPathComponent == "sandboxReceipt" -> IosInstallChannel.TESTFLIGHT
        receiptExists -> IosInstallChannel.APP_STORE
        else -> IosInstallChannel.DEVELOPMENT
    }
}

private fun readInfoPlistConfigValue(key: String): String? =
    (NSBundle.mainBundle.objectForInfoDictionaryKey(key) as? String)
        ?.trim()
        ?.takeIf { it.isNotEmpty() && !it.startsWith("$(") }

private fun currentIosCountryCode(): String? {
    val raw = (NSLocale.currentLocale.objectForKey(NSLocaleCountryCode) as? String)
        ?.trim()
        ?.lowercase()
        .orEmpty()
    return raw.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
}

private suspend fun iosFetchHttps(
    url: String,
    accept: String,
    method: String = "GET",
    ignoreLocalCache: Boolean = false,
): Triple<Int, String, String?> = suspendCancellableCoroutine { cont ->
    val nsUrl = NSURL.URLWithString(url)
    if (nsUrl == null) {
        cont.resume(Triple(0, "", null))
        return@suspendCancellableCoroutine
    }
    val req = NSMutableURLRequest.requestWithURL(
        URL = nsUrl,
        cachePolicy = if (ignoreLocalCache) {
            NSURLRequestReloadIgnoringLocalCacheData
        } else {
            NSURLRequestUseProtocolCachePolicy
        },
        timeoutInterval = 12.0,
    ).apply {
        setHTTPMethod(method)
        setValue(accept, forHTTPHeaderField = "Accept")
        setValue("Lework-iOS/${appVersionLabel()}", forHTTPHeaderField = "User-Agent")
    }
    val task = NSURLSession.sharedSession.dataTaskWithRequest(req) { data, response, _ ->
        val httpResp = response as? NSHTTPURLResponse
        val code = httpResp?.statusCode?.toInt() ?: 0
        val finalUrl = httpResp?.URL?.absoluteString
        val body = if (data != null && data.length.toInt() > 0) {
            NSString.create(data = data, encoding = NSUTF8StringEncoding) as? String ?: ""
        } else {
            ""
        }
        if (cont.isActive) {
            cont.resume(Triple(code, body, finalUrl))
        }
    }
    cont.invokeOnCancellation { task.cancel() }
    task.resume()
}

actual suspend fun fetchLatestGitHubReleasePayload(
    apiUrl: String,
    fallbackWebUrl: String,
): Result<GitHubReleaseFetchPayload> = try {
    if (!isTrustedGitHubReleaseUrl(apiUrl) || !isTrustedGitHubReleaseUrl(fallbackWebUrl)) {
        Result.failure(IllegalArgumentException("更新源地址不受信任"))
    } else {
        val (apiCode, apiBody, _) = iosFetchHttps(apiUrl, accept = "application/vnd.github+json")
        if (apiCode in 200..299 && apiBody.isNotBlank()) {
            Result.success(GitHubReleaseFetchPayload(jsonBody = apiBody))
        } else {
            val (webCode, _, finalUrl) = iosFetchHttps(fallbackWebUrl, accept = "text/html", method = "HEAD")
            if (webCode in 200..399 && !finalUrl.isNullOrBlank() && isTrustedGitHubReleaseUrl(finalUrl)) {
                Result.success(GitHubReleaseFetchPayload(resolvedWebUrl = finalUrl))
            } else {
                Result.failure(IllegalStateException("无法获取最新 Release 信息"))
            }
        }
    }
} catch (ce: CancellationException) {
    throw ce
} catch (e: Exception) {
    Result.failure(e)
}

actual suspend fun fetchAppleAppStoreLookupPayload(): Result<AppleAppStoreLookupPayload> = try {
    val bundleId = NSBundle.mainBundle.bundleIdentifier?.trim()?.takeIf { it.isNotEmpty() }
    val installChannel = detectIosInstallChannel()
    val testFlightUrl = normalizeTrustedTestFlightUrl(readInfoPlistConfigValue("LeworkTestFlightUrl"))
    val appleAppId = normalizeAppleAppId(readInfoPlistConfigValue("LeworkAppleAppId"))
    val countryCode = currentIosCountryCode()

    if (bundleId == null) {
        Result.success(
            AppleAppStoreLookupPayload(
                supported = true,
                bundleId = null,
                countryCode = countryCode,
                lookupError = "无法读取应用 Bundle ID",
                testFlightUrl = testFlightUrl,
                appleAppId = appleAppId,
                installChannel = installChannel,
            ),
        )
    } else {
        val encodedBundleId = bundleId.encodeURLParameter()
        var bestBody: String? = null
        var matchedCountry: String? = countryCode
        var lookupError: String? = null

        val regionalUrl = countryCode?.let {
            "$APPLE_ITUNES_LOOKUP_BASE_URL?bundleId=$encodedBundleId&country=$it&entity=software"
        }
        val defaultUrl = "$APPLE_ITUNES_LOOKUP_BASE_URL?bundleId=$encodedBundleId&entity=software"

        if (regionalUrl != null) {
            val (code, body, _) = iosFetchHttps(
                url = regionalUrl,
                accept = "application/json",
                ignoreLocalCache = true,
            )
            if (code in 200..299 && body.isNotBlank()) {
                bestBody = body
            } else {
                lookupError = "App Store 查询返回状态 $code"
            }
        }

        val regionalListing = bestBody?.let { parseAppStoreLookupJson(it, expectedBundleId = bundleId) }
        val shouldTryDefaultStorefront = regionalListing == null && (regionalUrl == null || countryCode != "us")
        if (shouldTryDefaultStorefront) {
            val (code, body, _) = iosFetchHttps(
                url = defaultUrl,
                accept = "application/json",
                ignoreLocalCache = true,
            )
            if (code in 200..299 && body.isNotBlank()) {
                val defaultListing = parseAppStoreLookupJson(body, expectedBundleId = bundleId)
                if (defaultListing != null || bestBody == null) {
                    bestBody = body
                    matchedCountry = if (defaultListing != null) "us" else matchedCountry
                    lookupError = null
                }
            } else if (bestBody == null) {
                lookupError = "App Store 查询返回状态 $code"
            }
        }

        Result.success(
            AppleAppStoreLookupPayload(
                supported = true,
                bundleId = bundleId,
                countryCode = matchedCountry,
                jsonBody = bestBody,
                lookupError = if (bestBody != null) null else lookupError,
                testFlightUrl = testFlightUrl,
                appleAppId = appleAppId,
                installChannel = installChannel,
            ),
        )
    }
} catch (ce: CancellationException) {
    throw ce
} catch (e: Exception) {
    Result.success(
        AppleAppStoreLookupPayload(
            supported = true,
            bundleId = NSBundle.mainBundle.bundleIdentifier?.trim()?.takeIf { it.isNotEmpty() },
            countryCode = currentIosCountryCode(),
            lookupError = e.message?.takeIf { it.isNotBlank() } ?: "App Store 查询失败",
            testFlightUrl = normalizeTrustedTestFlightUrl(readInfoPlistConfigValue("LeworkTestFlightUrl")),
            appleAppId = normalizeAppleAppId(readInfoPlistConfigValue("LeworkAppleAppId")),
            installChannel = detectIosInstallChannel(),
        ),
    )
}

private fun openIosUrlCandidatesSequentially(candidates: List<String>, index: Int) {
    if (index >= candidates.size) return
    val urlStr = candidates[index]
    val nsUrl = NSURL.URLWithString(urlStr)
    if (nsUrl == null) {
        openIosUrlCandidatesSequentially(candidates, index + 1)
        return
    }
    logRuntimeEvent("UPDATE", "ios opening candidate[$index]=${redactUrlForLog(urlStr)}")
    dispatch_async(dispatch_get_main_queue()) {
        UIApplication.sharedApplication.openURL(
            nsUrl,
            options = emptyMap<Any?, Any>(),
            completionHandler = { ok ->
                if (!ok) {
                    logRuntimeEvent("UPDATE", "ios candidate[$index] open failed, trying fallback")
                    openIosUrlCandidatesSequentially(candidates, index + 1)
                }
            },
        )
    }
}

actual fun openIosAppUpdateDestination(request: IosAppUpdateLaunchRequest): Boolean {
    val probe = buildIosUpdateLaunchCandidates(request, testFlightAppInstalled = true)
    if (probe.isEmpty()) return false
    dispatch_async(dispatch_get_main_queue()) {
        val tfSchemeUrl = NSURL.URLWithString(APPLE_TESTFLIGHT_SCHEME_URL)
        val tfInstalled = tfSchemeUrl != null && UIApplication.sharedApplication.canOpenURL(tfSchemeUrl)
        val candidates = buildIosUpdateLaunchCandidates(request, testFlightAppInstalled = tfInstalled)
        logRuntimeEvent(
            "UPDATE",
            "ios launch destination=${request.destination} tfInstalled=$tfInstalled candidates=${candidates.size}",
        )
        openIosUrlCandidatesSequentially(candidates, index = 0)
    }
    return true
}

actual fun canInstallDesktopDmgUpdate(): Boolean = false

actual suspend fun installDesktopDmgUpdate(
    downloadUrl: String,
    expectedFileName: String,
    expectedSha256: String?,
    checksumsUrl: String?,
    onProgress: (fraction: Float?, statusText: String) -> Unit,
): Result<String> = Result.failure(UnsupportedOperationException("iOS 请前往 GitHub Release 或通过 Mac 更新"))

actual fun canInstallAndroidApkUpdate(): Boolean = false

actual suspend fun installAndroidApkUpdate(
    downloadUrl: String,
    expectedFileName: String,
    expectedSha256: String?,
    checksumsUrl: String?,
    onProgress: (fraction: Float?, statusText: String) -> Unit,
): Result<String> = Result.failure(UnsupportedOperationException("iOS 不支持 APK 自更新"))

actual fun detectInstalledExternalApps(): List<ExternalAppOption> = emptyList()

actual fun canOpenPathInExternalApp(path: String): Boolean = false

actual fun openPathInExternalApp(path: String, appId: String, lineNumber: Int?): Boolean = false

actual fun isRemoteTunnelEndpoint(baseUrl: String, hubId: String?): Boolean = false

actual fun canPickLocalDirectory(): Boolean = false

actual fun requestLocalDirectoryPick(initialPath: String?, onResult: (String?) -> Unit) {
    onResult(null)
}

actual fun requestBiometricAuth(reason: String, onResult: (Boolean) -> Unit) {
    val context = platform.LocalAuthentication.LAContext()
    val policy = platform.LocalAuthentication.LAPolicyDeviceOwnerAuthentication
    if (!context.canEvaluatePolicy(policy, error = null)) {
        onResult(true)
        return
    }
    context.evaluatePolicy(
        policy = policy,
        localizedReason = reason,
    ) { success, _ ->
        dispatch_async(dispatch_get_main_queue()) {
            onResult(success)
        }
    }
}

actual fun supportsInAppPortalBrowser(): Boolean =
    IosNativeBridge.delegate != null

actual fun openPortalInApp(
    request: InAppPortalRequest,
    onError: (String) -> Unit,
): Boolean {
    val delegate = IosNativeBridge.delegate ?: return false
    logRuntimeEvent("PORTAL_WEBVIEW", "open id=${request.portalId} tailnet=${request.useTailnetProxy} rules=${request.proxyRules.size}")
    val rulesJson = ProtocolJson.encodeToString(
        ListSerializer(PortalProxyRulePayload.serializer()),
        request.proxyRules,
    )
    val healthArchiveJson = request.healthArchive?.let {
        ProtocolJson.encodeToString(PortalHealthArchiveSpec.serializer(), it)
    }
    val reqId = IosNativeBridge.allocPortalErrorCallback(onError)
    delegate.presentPortalWebView(
        portalId = request.portalId,
        title = request.title,
        url = request.url,
        useTailnetProxy = request.useTailnetProxy,
        embeddedOnly = request.embeddedOnly,
        proxyRulesJson = rulesJson,
        healthArchiveJson = healthArchiveJson,
        reqId = reqId,
    )
    return true
}

actual fun canDeliverLocalNotifications(): Boolean = IosNativeBridge.delegate != null

actual fun localNotificationChannelLabel(): String = "iOS 系统通知"

actual suspend fun queryLocalNotificationPermission(): LocalNotificationPermission {
    val delegate = IosNativeBridge.delegate ?: return LocalNotificationPermission.UNSUPPORTED
    return suspendCancellableCoroutine { cont ->
        val reqId = IosNativeBridge.allocNotifPermCallback { perm ->
            if (cont.isActive) cont.resume(perm)
        }
        cont.invokeOnCancellation { IosNativeBridge.cancelNotifPermCallback(reqId) }
        delegate.queryLocalNotificationPermission(reqId)
    }
}

actual suspend fun requestLocalNotificationPermission(): LocalNotificationPermission {
    val delegate = IosNativeBridge.delegate ?: return LocalNotificationPermission.UNSUPPORTED
    return suspendCancellableCoroutine { cont ->
        val reqId = IosNativeBridge.allocNotifPermCallback { perm ->
            if (cont.isActive) cont.resume(perm)
        }
        cont.invokeOnCancellation { IosNativeBridge.cancelNotifPermCallback(reqId) }
        delegate.requestLocalNotificationPermission(reqId)
    }
}

actual suspend fun deliverLocalNotification(
    request: LocalNotificationRequest,
): LocalNotificationDeliveryResult {
    val delegate = IosNativeBridge.delegate
        ?: return LocalNotificationDeliveryResult(delivered = false, error = "iOS 通知桥接未就绪")
    return suspendCancellableCoroutine { cont ->
        val reqId = IosNativeBridge.allocNotifDeliveryCallback { res ->
            if (cont.isActive) cont.resume(res)
        }
        cont.invokeOnCancellation { IosNativeBridge.cancelNotifDeliveryCallback(reqId) }
        delegate.deliverLocalNotification(
            id = request.id,
            title = request.title,
            subtitle = request.subtitle.orEmpty(),
            body = request.body,
            deepLink = request.deepLink.orEmpty(),
            urgent = request.urgent,
            reqId = reqId,
        )
    }
}
