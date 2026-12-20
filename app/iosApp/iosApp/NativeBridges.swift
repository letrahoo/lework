import AVFoundation
import Darwin
import Network
import PhotosUI
import Shared
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import UserNotifications

final class NativeBridgeCoordinator: NSObject, ObservableObject, IosNativeDelegate, UNUserNotificationCenterDelegate {
    @Published var isShowingScanner: Bool = false
    @Published var isShowingPhotoPicker: Bool = false
    @Published var isShowingCameraCapture: Bool = false
    @Published var isShowingDocumentPicker: Bool = false
    @Published var activePortalPresentation: PortalBrowserPresentation?
    @Published var photoSelectionLimit: Int = 4
    @Published var fileSelectionLimit: Int = 4
    private var activeQrReqId: Int64?
    private var activeImageReqId: Int64?
    private var activeFileReqId: Int64?
    private let tsnetQueue = DispatchQueue(label: "dev.lework.tsnet", qos: .userInitiated)
    private let pathMonitor = NWPathMonitor()
    private let pathQueue = DispatchQueue(label: "dev.lework.pathmonitor", qos: .utility)
    private var lastPathSignature: String?
    private var lastPathIsWifi = false
    private var needsForegroundTsnetWake = false
    private var lastKnownTsnetProxyUrls: [String] = []
    private var lifecycleObservers: [NSObjectProtocol] = []

    override init() {
        super.init()
        IosNativeBridge.shared.registerDelegate(delegate: self)
        UNUserNotificationCenter.current().delegate = self
        startPathMonitor()
        startLifecycleObservers()
    }

    deinit {
        pathMonitor.cancel()
        lifecycleObservers.forEach { NotificationCenter.default.removeObserver($0) }
        lifecycleObservers.removeAll()
    }

    func requestApnsRegistration() {
        DispatchQueue.main.async { ApnsRegistration.requestAuthorizationIfNeeded() }
    }

    private func startLifecycleObservers() {
        let center = NotificationCenter.default
        let bgObs = center.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            guard let self else { return }
            self.tsnetQueue.async {
                self.needsForegroundTsnetWake = true
            }
        }
        let fgObs = center.addObserver(
            forName: UIApplication.didBecomeActiveNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.handleAppDidBecomeActive()
        }
        lifecycleObservers = [bgObs, fgObs]
    }

    private func handleAppDidBecomeActive() {
        let activePortal = activePortalPresentation
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            guard self.needsForegroundTsnetWake else { return }
            self.needsForegroundTsnetWake = false

            let currentStatusRaw = self.consumeGoCString(LeworkTsnetStatus())
            let currentState = Self.extractTsnetBackendState(from: currentStatusRaw)
            guard currentState != nil && currentState != "Stopped" else { return }

            let refreshedJson = self.consumeGoCString(LeworkTsnetNotifyLinkChange())
            let nextProxyUrls = Self.extractTsnetProxyUrls(from: refreshedJson)
            let proxyUrlsChanged = !self.lastKnownTsnetProxyUrls.isEmpty && nextProxyUrls != self.lastKnownTsnetProxyUrls
            if !nextProxyUrls.isEmpty {
                self.lastKnownTsnetProxyUrls = nextProxyUrls
            }
            if proxyUrlsChanged {
                let isWifi = self.lastPathIsWifi
                DispatchQueue.main.async {
                    IosNativeBridge.shared.notifyNetworkChanged(tsnetJson: refreshedJson, isWifi: isWifi)
                }
            }

            guard let portal = activePortal, portal.useTailnetProxy else { return }
            let proxyStatusRaw = self.consumeGoCString(LeworkTsnetPortalProxyStatus())
            let proxyStatus = proxyStatusRaw.data(using: .utf8)
                .flatMap { try? JSONDecoder().decode(IosPortalProxyInfo.self, from: $0) }
            let needsRebuild = proxyStatus == nil || !proxyStatus!.running || proxyStatus!.port != portal.proxyPort
            guard needsRebuild else { return }

            let rebuilt = self.configurePortalProxyOnQueue(
                rulesJson: portal.proxyRulesJson,
                embeddedOnly: portal.embeddedOnly,
                forceRestart: false
            )
            guard case let .success(info) = rebuilt else { return }
            DispatchQueue.main.async { [weak self] in
                guard let self, let cur = self.activePortalPresentation, cur.id == portal.id else { return }
                self.activePortalPresentation = cur.withRefreshedProxy(
                    port: info.port,
                    username: info.username,
                    password: info.password
                )
            }
        }
    }

    private func startPathMonitor() {
        pathMonitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let isWifi = path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet)
            let isCell = path.usesInterfaceType(.cellular)
            let ifaceNames = path.availableInterfaces.map(\.name).joined(separator: ",")
            let sig = "\(path.status)-\(isWifi)-\(isCell)-\(ifaceNames)"
            self.tsnetQueue.async { [weak self] in
                self?.lastPathIsWifi = isWifi
            }
            if self.lastPathSignature == nil {
                self.lastPathSignature = sig
                return
            }
            guard self.lastPathSignature != sig else { return }
            self.lastPathSignature = sig
            self.tsnetQueue.async { [weak self] in
                guard let self else { return }
                self.needsForegroundTsnetWake = false
                let json = self.consumeGoCString(LeworkTsnetNotifyLinkChange())
                let urls = Self.extractTsnetProxyUrls(from: json)
                if !urls.isEmpty {
                    self.lastKnownTsnetProxyUrls = urls
                }
                DispatchQueue.main.async {
                    IosNativeBridge.shared.notifyNetworkChanged(tsnetJson: json, isWifi: isWifi)
                }
            }
        }
        pathMonitor.start(queue: pathQueue)
    }

    private static func extractTsnetBackendState(from json: String) -> String? {
        guard let data = json.data(using: .utf8),
              let snap = try? JSONDecoder().decode(IosTsnetSnapshotSummary.self, from: data)
        else { return nil }
        return snap.backendState
    }

    private static func extractTsnetProxyUrls(from json: String) -> [String] {
        guard let data = json.data(using: .utf8),
              let snap = try? JSONDecoder().decode(IosTsnetSnapshotSummary.self, from: data)
        else { return [] }
        return (snap.peers ?? []).compactMap(\.localProxyUrl).filter { !$0.isEmpty }.sorted()
    }

    private func consumeGoCString(_ ptr: UnsafeMutablePointer<CChar>?) -> String {
        guard let ptr else { return "{}" }
        defer { LeworkTsnetFreeString(ptr) }
        return String(cString: ptr)
    }

    func tsnetStart(stateDir: String, hostname: String, controlUrl: String, authKey: String, reqId: Int64) {
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            let cDir = strdup(stateDir)
            let cHost = strdup(hostname)
            let cCtrl = strdup(controlUrl)
            defer {
                free(cDir)
                free(cHost)
                free(cCtrl)
            }
            var json = self.consumeGoCString(LeworkTsnetStart(cDir, cHost, cCtrl))
            if !authKey.isEmpty {
                let cKey = strdup(authKey)
                defer { free(cKey) }
                json = self.consumeGoCString(LeworkTsnetConfigure(cCtrl, cKey))
            }
            let urls = Self.extractTsnetProxyUrls(from: json)
            if !urls.isEmpty {
                self.lastKnownTsnetProxyUrls = urls
            }
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeTsnetRequest(reqId: reqId, json: json)
            }
        }
    }

    func tsnetStatus(reqId: Int64) {
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            let json = self.consumeGoCString(LeworkTsnetStatus())
            let urls = Self.extractTsnetProxyUrls(from: json)
            if !urls.isEmpty {
                self.lastKnownTsnetProxyUrls = urls
            }
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeTsnetRequest(reqId: reqId, json: json)
            }
        }
    }

    func tsnetEnsureForwarder(tailscaleIp: String, reqId: Int64) {
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            let cIp = strdup(tailscaleIp)
            defer { free(cIp) }
            let json = self.consumeGoCString(LeworkTsnetEnsureForwarder(cIp))
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeTsnetRequest(reqId: reqId, json: json)
            }
        }
    }

    func tsnetLogin(controlUrl: String, authKey: String, reqId: Int64) {
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            if !controlUrl.isEmpty || !authKey.isEmpty {
                let cCtrl = strdup(controlUrl)
                let cKey = strdup(authKey)
                defer {
                    free(cCtrl)
                    free(cKey)
                }
                _ = self.consumeGoCString(LeworkTsnetConfigure(cCtrl, cKey))
            }
            let json = self.consumeGoCString(LeworkTsnetLogin())
            let urls = Self.extractTsnetProxyUrls(from: json)
            if !urls.isEmpty {
                self.lastKnownTsnetProxyUrls = urls
            }
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeTsnetRequest(reqId: reqId, json: json)
            }
        }
    }

    func tsnetLogout(reqId: Int64) {
        tsnetQueue.async { [weak self] in
            guard let self else { return }
            self.lastKnownTsnetProxyUrls = []
            self.needsForegroundTsnetWake = false
            let json = self.consumeGoCString(LeworkTsnetLogout())
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeTsnetRequest(reqId: reqId, json: json)
            }
        }
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .sound, .list])
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        if let deepLink = response.notification.request.content.userInfo["deepLink"] as? String,
           !deepLink.isEmpty {
            DispatchQueue.main.async {
                IosNativeBridge.shared.handleIncomingUrl(url: deepLink)
            }
        }
        completionHandler()
    }

    func queryLocalNotificationPermission(reqId: Int64) {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            let status: String
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                status = "granted"
            case .denied:
                status = "denied"
            case .notDetermined:
                status = "not_determined"
            @unknown default:
                status = "not_determined"
            }
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeLocalNotificationPermission(reqId: reqId, status: status)
            }
        }
    }

    func requestLocalNotificationPermission(reqId: Int64) {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { granted, _ in
            let status = granted ? "granted" : "denied"
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeLocalNotificationPermission(reqId: reqId, status: status)
            }
        }
    }

    func deliverLocalNotification(
        id: String,
        title: String,
        subtitle: String,
        body: String,
        deepLink: String,
        urgent: Bool,
        reqId: Int64
    ) {
        let content = UNMutableNotificationContent()
        content.title = title.isEmpty ? "Lework" : title
        if !subtitle.isEmpty {
            content.subtitle = subtitle
        }
        content.body = body
        content.sound = .default
        if !deepLink.isEmpty {
            content.userInfo = ["deepLink": deepLink]
        }
        if #available(iOS 15.0, *) {
            content.interruptionLevel = urgent ? .timeSensitive : .active
        }
        let identifier = id.isEmpty ? UUID().uuidString : id
        let request = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { error in
            DispatchQueue.main.async {
                IosNativeBridge.shared.completeLocalNotificationDelivery(
                    reqId: reqId,
                    delivered: error == nil,
                    error: error?.localizedDescription
                )
            }
        }
    }

    func presentQrScanner(reqId: Int64) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if let prev = self.activeQrReqId {
                IosNativeBridge.shared.completeQrScan(reqId: prev, scannedText: nil)
            }
            self.activeQrReqId = reqId
            self.isShowingScanner = true
        }
    }

    func finishQrScan(_ result: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.isShowingScanner = false
            if let reqId = self.activeQrReqId {
                self.activeQrReqId = nil
                IosNativeBridge.shared.completeQrScan(reqId: reqId, scannedText: result)
            }
        }
    }

    func presentImagePicker(reqId: Int64, useCamera: Bool, maxCount: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if let prev = self.activeImageReqId {
                IosNativeBridge.shared.completeMultiImagePick(reqId: prev, payloadsJson: nil)
            }
            self.activeImageReqId = reqId
            let clamped = max(1, min(4, Int(maxCount)))
            self.photoSelectionLimit = clamped

            if useCamera && UIImagePickerController.isSourceTypeAvailable(.camera) {
                let auth = AVCaptureDevice.authorizationStatus(for: .video)
                switch auth {
                case .authorized:
                    self.isShowingCameraCapture = true
                case .notDetermined:
                    AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                        DispatchQueue.main.async {
                            guard let self else { return }
                            if granted {
                                self.isShowingCameraCapture = true
                            } else {
                                self.finishMultiImagePick(nil)
                            }
                        }
                    }
                default:
                    self.finishMultiImagePick(nil)
                }
            } else {
                self.isShowingPhotoPicker = true
            }
        }
    }

    func finishMultiImagePick(_ payloadsJson: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.isShowingPhotoPicker = false
            self.isShowingCameraCapture = false
            if let reqId = self.activeImageReqId {
                self.activeImageReqId = nil
                IosNativeBridge.shared.completeMultiImagePick(reqId: reqId, payloadsJson: payloadsJson)
            }
        }
    }

    func presentFilePicker(reqId: Int64, maxCount: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if let prev = self.activeFileReqId {
                IosNativeBridge.shared.completeFilePick(reqId: prev, payloadJson: nil)
            }
            self.activeFileReqId = reqId
            self.fileSelectionLimit = max(1, min(4, Int(maxCount)))
            self.isShowingDocumentPicker = true
        }
    }

    func finishFilePick(_ payloadJson: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.isShowingDocumentPicker = false
            if let reqId = self.activeFileReqId {
                self.activeFileReqId = nil
                IosNativeBridge.shared.completeFilePick(reqId: reqId, payloadJson: payloadJson)
            }
        }
    }

    private struct ReadyPortalProxy {
        let port: Int
        let username: String
        let password: String
    }

    private func configurePortalProxyOnQueue(
        rulesJson: String,
        embeddedOnly: Bool,
        forceRestart: Bool
    ) -> Result<ReadyPortalProxy, Error> {
        let trimmedRules = rulesJson.trimmingCharacters(in: .whitespacesAndNewlines)
        let rulesArrayLiteral = trimmedRules.isEmpty ? "[]" : trimmedRules
        let configPayload = "{\"rules\":\(rulesArrayLiteral),\"allowPublicPassthrough\":\(!embeddedOnly),\"forceRestart\":\(forceRestart)}"
        let cConfig = strdup(configPayload)
        defer { free(cConfig) }
        let rawJson = consumeGoCString(LeworkTsnetConfigurePortalProxy(cConfig))
        guard let data = rawJson.data(using: .utf8),
              let info = try? JSONDecoder().decode(IosPortalProxyInfo.self, from: data),
              info.running,
              info.port > 0,
              let username = info.username, !username.isEmpty,
              let password = info.password, !password.isEmpty
        else {
            let parsedErr = rawJson.data(using: .utf8)
                .flatMap { try? JSONDecoder().decode(IosPortalProxyInfo.self, from: $0) }?
                .error
            let msg = (parsedErr?.isEmpty == false ? parsedErr! : nil)
                ?? "本地内网代理未就绪，请先确认内嵌 Tailscale 已连接"
            return .failure(NSError(domain: "dev.lework.portal", code: 1, userInfo: [NSLocalizedDescriptionKey: msg]))
        }
        return .success(ReadyPortalProxy(port: info.port, username: username, password: password))
    }

    func recoverActivePortalProxy(
        presentationId: UUID,
        completion: @escaping (String?) -> Void
    ) {
        DispatchQueue.main.async { [weak self] in
            guard let self, let cur = self.activePortalPresentation, cur.id == presentationId else {
                completion(nil)
                return
            }
            guard cur.useTailnetProxy else {
                completion(nil)
                return
            }
            let rulesJson = cur.proxyRulesJson
            let embeddedOnly = cur.embeddedOnly
            self.tsnetQueue.async { [weak self] in
                guard let self else {
                    completion("内网代理不可用")
                    return
                }
                self.needsForegroundTsnetWake = false
                _ = self.consumeGoCString(LeworkTsnetNotifyLinkChange())
                let result = self.configurePortalProxyOnQueue(
                    rulesJson: rulesJson,
                    embeddedOnly: embeddedOnly,
                    forceRestart: true
                )
                switch result {
                case let .success(ready):
                    DispatchQueue.main.async { [weak self] in
                        guard let self, let latest = self.activePortalPresentation, latest.id == presentationId else {
                            completion(nil)
                            return
                        }
                        self.activePortalPresentation = latest.withRefreshedProxy(
                            port: ready.port,
                            username: ready.username,
                            password: ready.password
                        )
                        completion(nil)
                    }
                case let .failure(err):
                    completion(err.localizedDescription)
                }
            }
        }
    }

    func presentPortalWebView(
        portalId: String,
        title: String,
        url: String,
        useTailnetProxy: Bool,
        embeddedOnly: Bool,
        proxyRulesJson: String,
        healthArchiveJson: String?,
        reqId: Int64
    ) {
        let healthArchive: HealthArchiveConfig? = healthArchiveJson
            .flatMap { $0.data(using: .utf8) }
            .flatMap { try? JSONDecoder().decode(HealthArchiveConfig.self, from: $0) }
        guard !useTailnetProxy else {
            if #unavailable(iOS 17.0) {
                IosNativeBridge.shared.reportPortalError(
                    reqId: reqId,
                    message: "应用内免 VPN 访问内网网页需要 iOS 17 及以上系统，请升级系统或使用系统 Tailscale 打开"
                )
                return
            }
            tsnetQueue.async { [weak self] in
                guard let self else { return }
                if self.needsForegroundTsnetWake {
                    self.needsForegroundTsnetWake = false
                    _ = self.consumeGoCString(LeworkTsnetNotifyLinkChange())
                }
                let configured = self.configurePortalProxyOnQueue(
                    rulesJson: proxyRulesJson,
                    embeddedOnly: embeddedOnly,
                    forceRestart: false
                )
                switch configured {
                case let .failure(err):
                    IosNativeBridge.shared.reportPortalError(reqId: reqId, message: err.localizedDescription)
                    return
                case let .success(ready):
                    let presentation = PortalBrowserPresentation(
                        portalId: portalId,
                        title: title,
                        url: url,
                        useTailnetProxy: true,
                        embeddedOnly: embeddedOnly,
                        proxyRulesJson: proxyRulesJson,
                        proxyPort: ready.port,
                        proxyUsername: ready.username,
                        proxyPassword: ready.password,
                        healthArchive: healthArchive
                    )
                    DispatchQueue.main.async {
                        IosNativeBridge.shared.clearPortalErrorCallback(reqId: reqId)
                        self.activePortalPresentation = presentation
                    }
                }
            }
            return
        }

        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            IosNativeBridge.shared.clearPortalErrorCallback(reqId: reqId)
            self.activePortalPresentation = PortalBrowserPresentation(
                portalId: portalId,
                title: title,
                url: url,
                useTailnetProxy: false,
                embeddedOnly: embeddedOnly,
                proxyRulesJson: proxyRulesJson,
                proxyPort: nil,
                proxyUsername: nil,
                proxyPassword: nil,
                healthArchive: healthArchive
            )
        }
    }

    func dismissPortalBrowser() {
        DispatchQueue.main.async { [weak self] in
            self?.activePortalPresentation = nil
        }
    }
}

private struct IosTsnetSnapshotSummary: Decodable {
    struct Peer: Decodable {
        let localProxyUrl: String?
    }
    let backendState: String?
    let peers: [Peer]?
}

private struct IosPortalProxyInfo: Decodable {
    let available: Bool?
    let running: Bool
    let host: String?
    let port: Int
    let username: String?
    let password: String?
    let error: String?
}

private enum IosImageEncoder {
    struct EncodedItem: Codable {
        let fileName: String
        let mimeType: String
        let dataBase64: String
        let thumbnailBase64: String?
    }

    static func encodeBatchToJson(_ items: [(UIImage, String)]) -> String? {
        var encoded: [EncodedItem] = []
        for (idx, pair) in items.enumerated() {
            if let item = encodeSingle(image: pair.0, rawName: pair.1, index: idx + 1) {
                encoded.append(item)
            }
        }
        guard !encoded.isEmpty,
              let data = try? JSONEncoder().encode(encoded),
              let json = String(data: data, encoding: .utf8)
        else {
            return nil
        }
        return json
    }

    static func encodeSingle(image: UIImage, rawName: String, index: Int) -> EncodedItem? {
        let normalized = normalizeAndScale(image: image, maxDimension: 1280)
        var mainB64 = ""
        let attempts: [(CGFloat, CGFloat)] = [
            (1280, 0.78),
            (1280, 0.62),
            (1024, 0.52),
            (800, 0.44),
        ]
        for (dim, quality) in attempts {
            let candidate = dim < 1280 ? normalizeAndScale(image: normalized, maxDimension: dim) : normalized
            if let jpeg = candidate.jpegData(compressionQuality: quality) {
                let b64 = jpeg.base64EncodedString()
                mainB64 = b64
                if b64.count <= 900_000 {
                    break
                }
            }
        }
        guard !mainB64.isEmpty, mainB64.count <= 980_000 else { return nil }

        let thumbImg = normalizeAndScale(image: normalized, maxDimension: 520)
        let thumbB64 = thumbImg.jpegData(compressionQuality: 0.68)?.base64EncodedString()
        let cleanThumb = (thumbB64 != nil && thumbB64!.count <= 240_000) ? thumbB64 : nil

        let trimmed = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
        let base = trimmed.isEmpty ? "photo_\(index)" : trimmed
        let finalName = base.lowercased().hasSuffix(".jpg") || base.lowercased().hasSuffix(".jpeg")
            ? base
            : "\(base).jpg"

        return EncodedItem(
            fileName: String(finalName.prefix(100)),
            mimeType: "image/jpeg",
            dataBase64: mainB64,
            thumbnailBase64: cleanThumb
        )
    }

    private static func normalizeAndScale(image: UIImage, maxDimension: CGFloat) -> UIImage {
        let size = image.size
        let longest = max(size.width, size.height)
        guard longest > 0 else { return image }
        let ratio = longest > maxDimension ? (maxDimension / longest) : 1.0
        if ratio == 1.0 && image.imageOrientation == .up {
            return image
        }
        let newSize = CGSize(
            width: max(1, floor(size.width * ratio)),
            height: max(1, floor(size.height * ratio))
        )
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1.0
        format.opaque = true
        return UIGraphicsImageRenderer(size: newSize, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: newSize))
        }
    }
}

struct PhotoPickerSheet: UIViewControllerRepresentable {
    let selectionLimit: Int
    let onComplete: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onComplete: onComplete)
    }

    func makeUIViewController(context: Context) -> PHPickerViewController {
        var config = PHPickerConfiguration()
        config.filter = .images
        config.selectionLimit = max(1, min(4, selectionLimit))
        if #available(iOS 15.0, *) {
            config.selection = .ordered
        }
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: PHPickerViewController, context: Context) {}

    final class Coordinator: NSObject, PHPickerViewControllerDelegate {
        let onComplete: (String?) -> Void
        private var didFinish = false

        init(onComplete: @escaping (String?) -> Void) {
            self.onComplete = onComplete
        }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            guard !didFinish else { return }
            didFinish = true
            let valid = results.filter { $0.itemProvider.canLoadObject(ofClass: UIImage.self) }
            guard !valid.isEmpty else {
                onComplete(nil)
                return
            }

            let group = DispatchGroup()
            let lock = NSLock()
            var loadedByIdx: [Int: (UIImage, String)] = [:]

            for (idx, item) in valid.prefix(4).enumerated() {
                let suggested = item.itemProvider.suggestedName ?? "photo_\(idx + 1)"
                group.enter()
                item.itemProvider.loadObject(ofClass: UIImage.self) { obj, _ in
                    if let img = obj as? UIImage {
                        lock.lock()
                        loadedByIdx[idx] = (img, suggested)
                        lock.unlock()
                    }
                    group.leave()
                }
            }

            group.notify(queue: DispatchQueue.global(qos: .userInitiated)) { [onComplete] in
                let ordered = (0..<valid.count).compactMap { loadedByIdx[$0] }
                let json = IosImageEncoder.encodeBatchToJson(ordered)
                DispatchQueue.main.async {
                    onComplete(json)
                }
            }
        }
    }
}

struct CameraPhotoCaptureSheet: UIViewControllerRepresentable {
    let onComplete: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onComplete: onComplete)
    }

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.cameraCaptureMode = .photo
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: UIImagePickerController, context: Context) {}

    final class Coordinator: NSObject, UINavigationControllerDelegate, UIImagePickerControllerDelegate {
        let onComplete: (String?) -> Void
        private var didFinish = false

        init(onComplete: @escaping (String?) -> Void) {
            self.onComplete = onComplete
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
            guard !didFinish else { return }
            didFinish = true
            onComplete(nil)
        }

        func imagePickerController(
            _ picker: UIImagePickerController,
            didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]
        ) {
            guard !didFinish else { return }
            didFinish = true
            guard let uiImage = (info[.editedImage] ?? info[.originalImage]) as? UIImage else {
                onComplete(nil)
                return
            }
            let ts = Int(Date().timeIntervalSince1970)
            DispatchQueue.global(qos: .userInitiated).async { [onComplete] in
                let json = IosImageEncoder.encodeBatchToJson([(uiImage, "camera_\(ts)")])
                DispatchQueue.main.async {
                    onComplete(json)
                }
            }
        }
    }
}

private enum IosFileEncoder {
    private static let maxFileBytes = 5 * 1024 * 1024

    struct EncodedFileItem: Codable {
        let fileName: String
        let mimeType: String
        let dataBase64: String
        let sizeBytes: Int64
        let thumbnailBase64: String?
        let isImage: Bool
    }

    struct EncodedOutcome: Codable {
        let files: [EncodedFileItem]
        let skippedOversizedCount: Int
        let skippedUnreadableCount: Int
    }

    static func encodeDocumentsToJson(_ urls: [URL], limit: Int) -> String? {
        var encoded: [EncodedFileItem] = []
        var skippedOversized = 0
        var skippedUnreadable = 0

        for (idx, url) in urls.prefix(max(1, min(4, limit))).enumerated() {
            let scoped = url.startAccessingSecurityScopedResource()
            defer {
                if scoped {
                    url.stopAccessingSecurityScopedResource()
                }
                // `asCopy: true` delivers temporary inbox copies owned by this app; remove once encoded
                try? FileManager.default.removeItem(at: url)
            }

            let rawName = url.lastPathComponent.trimmingCharacters(in: .whitespacesAndNewlines)
            let fileName = rawName.isEmpty ? "file_\(idx + 1)" : String(rawName.prefix(180))
            let utType = UTType(filenameExtension: url.pathExtension)
            let mimeType = utType?.preferredMIMEType ?? "application/octet-stream"
            let isRasterImage = (utType?.conforms(to: .image) == true) && (utType != .svg)

            if isRasterImage, let uiImg = UIImage(contentsOfFile: url.path),
               let imgItem = IosImageEncoder.encodeSingle(image: uiImg, rawName: fileName, index: idx + 1)
            {
                let approxBytes = Int64((imgItem.dataBase64.count * 3) / 4)
                encoded.append(
                    EncodedFileItem(
                        fileName: imgItem.fileName,
                        mimeType: imgItem.mimeType,
                        dataBase64: imgItem.dataBase64,
                        sizeBytes: approxBytes,
                        thumbnailBase64: imgItem.thumbnailBase64,
                        isImage: true
                    )
                )
                continue
            }

            if let values = try? url.resourceValues(forKeys: [.fileSizeKey]),
               let reportedSize = values.fileSize,
               reportedSize > maxFileBytes
            {
                skippedOversized += 1
                continue
            }

            guard let data = try? Data(contentsOf: url) else {
                skippedUnreadable += 1
                continue
            }
            if data.count > maxFileBytes {
                skippedOversized += 1
                continue
            }

            encoded.append(
                EncodedFileItem(
                    fileName: fileName,
                    mimeType: String(mimeType.prefix(120)),
                    dataBase64: data.base64EncodedString(),
                    sizeBytes: Int64(data.count),
                    thumbnailBase64: nil,
                    isImage: false
                )
            )
        }

        let outcome = EncodedOutcome(
            files: encoded,
            skippedOversizedCount: skippedOversized,
            skippedUnreadableCount: skippedUnreadable
        )
        guard let data = try? JSONEncoder().encode(outcome),
              let json = String(data: data, encoding: .utf8)
        else {
            return nil
        }
        return json
    }
}

struct DocumentPickerSheet: UIViewControllerRepresentable {
    let selectionLimit: Int
    let onComplete: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(selectionLimit: selectionLimit, onComplete: onComplete)
    }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
        picker.allowsMultipleSelection = selectionLimit > 1
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let selectionLimit: Int
        let onComplete: (String?) -> Void
        private var didFinish = false

        init(selectionLimit: Int, onComplete: @escaping (String?) -> Void) {
            self.selectionLimit = selectionLimit
            self.onComplete = onComplete
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            guard !didFinish else { return }
            didFinish = true
            onComplete(nil)
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            guard !didFinish else { return }
            didFinish = true
            guard !urls.isEmpty else {
                onComplete(nil)
                return
            }
            let limit = selectionLimit
            DispatchQueue.global(qos: .userInitiated).async { [onComplete] in
                let json = IosFileEncoder.encodeDocumentsToJson(urls, limit: limit)
                DispatchQueue.main.async {
                    onComplete(json)
                }
            }
        }
    }
}

struct QrScannerSheet: View {
    let onComplete: (String?) -> Void
    @State private var statusMessage: String = "对准电脑终端 lework pair 生成的二维码"

    var body: some View {
        ZStack {
            Color(red: 0.14, green: 0.16, blue: 0.18)
                .ignoresSafeArea()

            QrCameraPreview(
                onScanned: { code in
                    UINotificationFeedbackGenerator().notificationOccurred(.success)
                    onComplete(code)
                },
                onUnavailable: { reason in
                    statusMessage = reason
                }
            )
            .ignoresSafeArea()

            VStack {
                HStack {
                    Text("扫码配对主机")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundColor(Color(red: 0.83, green: 0.78, blue: 0.67))
                    Spacer()
                    Button(action: { onComplete(nil) }) {
                        Text("取消")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundColor(Color(red: 0.90, green: 0.76, blue: 0.52))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(Color.black.opacity(0.45))
                            .clipShape(Capsule())
                    }
                }
                .padding(.horizontal, 20)
                .padding(.top, 18)

                Spacer()

                RoundedRectangle(cornerRadius: 20)
                    .stroke(Color(red: 0.51, green: 0.79, blue: 0.58), lineWidth: 2.5)
                    .frame(width: 248, height: 248)
                    .background(Color.clear)

                Spacer()

                Text(statusMessage)
                    .font(.system(size: 13))
                    .foregroundColor(Color(red: 0.83, green: 0.78, blue: 0.67))
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                    .padding(.vertical, 12)
                    .background(Color.black.opacity(0.55))
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .padding(.bottom, 36)
            }
        }
    }
}

private struct QrCameraPreview: UIViewControllerRepresentable {
    let onScanned: (String) -> Void
    let onUnavailable: (String) -> Void

    func makeUIViewController(context: Context) -> QrScannerViewController {
        let vc = QrScannerViewController()
        vc.onScanned = onScanned
        vc.onUnavailable = onUnavailable
        return vc
    }

    func updateUIViewController(_ uiViewController: QrScannerViewController, context: Context) {}
}

private final class QrScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onScanned: ((String) -> Void)?
    var onUnavailable: ((String) -> Void)?

    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var didFinish = false
    private let sessionQueue = DispatchQueue(label: "dev.lework.qr-camera")

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
        checkPermissionAndConfigure()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        sessionQueue.async { [weak self] in
            if self?.session.isRunning == true {
                self?.session.stopRunning()
            }
        }
    }

    private func checkPermissionAndConfigure() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            setupCaptureSession()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    if granted {
                        self?.setupCaptureSession()
                    } else {
                        self?.onUnavailable?("未授予相机权限，请在系统设置中开启相机访问，或粘贴配对链接")
                    }
                }
            }
        default:
            onUnavailable?("相机权限受限，请在系统设置中开启相机访问，或粘贴配对链接")
        }
    }

    private func setupCaptureSession() {
        guard let videoDevice = AVCaptureDevice.default(for: .video),
              let videoInput = try? AVCaptureDeviceInput(device: videoDevice),
              session.canAddInput(videoInput)
        else {
            onUnavailable?("当前设备无可用摄像头，请在登录页手动粘贴 lework://pair 配对链接")
            return
        }
        session.addInput(videoInput)

        let metadataOutput = AVCaptureMetadataOutput()
        guard session.canAddOutput(metadataOutput) else {
            onUnavailable?("无法初始化二维码识别器")
            return
        }
        session.addOutput(metadataOutput)
        metadataOutput.setMetadataObjectsDelegate(self, queue: DispatchQueue.main)
        if metadataOutput.availableMetadataObjectTypes.contains(.qr) {
            metadataOutput.metadataObjectTypes = [.qr]
        }

        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.insertSublayer(layer, at: 0)
        previewLayer = layer

        sessionQueue.async { [weak self] in
            self?.session.startRunning()
        }
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !didFinish else { return }
        for obj in metadataObjects {
            if let readable = obj as? AVMetadataMachineReadableCodeObject,
               let text = readable.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines),
               !text.isEmpty
            {
                didFinish = true
                sessionQueue.async { [weak self] in
                    self?.session.stopRunning()
                }
                onScanned?(text)
                break
            }
        }
    }
}
