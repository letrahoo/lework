import AVFoundation
import Darwin
import Network
import PhotosUI
import Shared
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import UserNotifications

enum ActiveNativeSheet: Identifiable, Equatable {
    case qrScanner(reqId: Int64)
    case photoPicker(reqId: Int64, selectionLimit: Int)

    var id: String {
        switch self {
        case let .qrScanner(reqId):
            return "qr-\(reqId)"
        case let .photoPicker(reqId, _):
            return "photo-\(reqId)"
        }
    }
}

enum ActiveNativeFullScreenCover: Identifiable, Equatable {
    case cameraCapture(reqId: Int64)
    case portal(PortalBrowserPresentation)

    var id: String {
        switch self {
        case let .cameraCapture(reqId):
            return "camera-\(reqId)"
        case let .portal(presentation):
            return "portal-\(presentation.id.uuidString)"
        }
    }
}

final class NativeBridgeCoordinator: NSObject, ObservableObject, IosNativeDelegate, UNUserNotificationCenterDelegate {
    @Published var activeSheet: ActiveNativeSheet? {
        didSet {
            if let oldValue, activeSheet?.id != oldValue.id {
                pendingDismissedSheet = oldValue
            }
        }
    }
    @Published var activeFullScreenCover: ActiveNativeFullScreenCover? {
        didSet {
            if let oldValue, activeFullScreenCover?.id != oldValue.id {
                pendingDismissedCover = oldValue
            }
        }
    }

    private var pendingDismissedSheet: ActiveNativeSheet?
    private var pendingDismissedCover: ActiveNativeFullScreenCover?

    var activePortalPresentation: PortalBrowserPresentation? {
        get {
            if case let .portal(presentation) = activeFullScreenCover {
                return presentation
            }
            return nil
        }
        set {
            if let newValue {
                activeFullScreenCover = .portal(newValue)
            } else if case .portal = activeFullScreenCover {
                activeFullScreenCover = nil
            }
        }
    }

    private var qrTracker = PickerRequestTracker()
    private var imagePickerTracker = PickerRequestTracker()
    private var filePickerTracker = PickerRequestTracker()
    private var activeDocumentPickerSession: DocumentPickerSession?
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

    private func deliverQrIfNeeded(_ delivery: PickerRequestTracker.Delivery) {
        if case let .deliver(reqId, payload) = delivery {
            IosNativeBridge.shared.completeQrScan(reqId: reqId, scannedText: payload)
        }
    }

    private func deliverImagePickIfNeeded(_ delivery: PickerRequestTracker.Delivery) {
        if case let .deliver(reqId, payload) = delivery {
            IosNativeBridge.shared.completeMultiImagePick(reqId: reqId, payloadsJson: payload)
        }
    }

    private func deliverFilePickIfNeeded(_ delivery: PickerRequestTracker.Delivery) {
        if case let .deliver(reqId, payload) = delivery {
            IosNativeBridge.shared.completeFilePick(reqId: reqId, payloadJson: payload)
        }
    }

    func handleActiveSheetDismissed() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let dismissed = self.pendingDismissedSheet
            self.pendingDismissedSheet = nil
            switch dismissed {
            case let .qrScanner(reqId):
                self.deliverQrIfNeeded(self.qrTracker.handleDismissed(reqId: reqId))
            case let .photoPicker(reqId, _):
                self.deliverImagePickIfNeeded(self.imagePickerTracker.handleDismissed(reqId: reqId))
            case nil:
                if self.activeSheet == nil {
                    self.deliverQrIfNeeded(self.qrTracker.handleDismissed())
                    self.deliverImagePickIfNeeded(self.imagePickerTracker.handleDismissed())
                }
            }
        }
    }

    func handleActiveFullScreenCoverDismissed() {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let dismissed = self.pendingDismissedCover
            self.pendingDismissedCover = nil
            switch dismissed {
            case let .cameraCapture(reqId):
                self.deliverImagePickIfNeeded(self.imagePickerTracker.handleDismissed(reqId: reqId))
            case .portal:
                break
            case nil:
                if self.activeFullScreenCover == nil {
                    self.deliverImagePickIfNeeded(self.imagePickerTracker.handleDismissed())
                }
            }
        }
    }

    func presentQrScanner(reqId: Int64) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.deliverQrIfNeeded(self.qrTracker.begin(reqId: reqId))
            self.activeSheet = .qrScanner(reqId: reqId)
        }
    }

    func finishQrScan(reqId: Int64, result: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if case let .qrScanner(currentReqId) = self.activeSheet, currentReqId == reqId {
                self.activeSheet = nil
            }
            self.deliverQrIfNeeded(self.qrTracker.complete(reqId: reqId, payload: result))
        }
    }

    func presentImagePicker(reqId: Int64, useCamera: Bool, maxCount: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.deliverImagePickIfNeeded(self.imagePickerTracker.begin(reqId: reqId))
            let clamped = max(1, min(4, Int(maxCount)))

            if useCamera && UIImagePickerController.isSourceTypeAvailable(.camera) {
                let auth = AVCaptureDevice.authorizationStatus(for: .video)
                switch auth {
                case .authorized:
                    self.activeFullScreenCover = .cameraCapture(reqId: reqId)
                case .notDetermined:
                    AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                        DispatchQueue.main.async {
                            guard let self, self.imagePickerTracker.activeReqId == reqId else { return }
                            if granted {
                                self.activeFullScreenCover = .cameraCapture(reqId: reqId)
                            } else {
                                self.finishMultiImagePick(reqId: reqId, payloadsJson: nil)
                            }
                        }
                    }
                default:
                    self.finishMultiImagePick(reqId: reqId, payloadsJson: nil)
                }
            } else {
                self.activeSheet = .photoPicker(reqId: reqId, selectionLimit: clamped)
            }
        }
    }

    func markImagePickProcessing(reqId: Int64) {
        let apply = {
            guard self.imagePickerTracker.markProcessing(reqId: reqId) else { return }
            if case let .photoPicker(currentReqId, _) = self.activeSheet, currentReqId == reqId {
                self.activeSheet = nil
            }
            if case let .cameraCapture(currentReqId) = self.activeFullScreenCover, currentReqId == reqId {
                self.activeFullScreenCover = nil
            }
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }

    func finishMultiImagePick(reqId: Int64, payloadsJson: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if case let .photoPicker(currentReqId, _) = self.activeSheet, currentReqId == reqId {
                self.activeSheet = nil
            }
            if case let .cameraCapture(currentReqId) = self.activeFullScreenCover, currentReqId == reqId {
                self.activeFullScreenCover = nil
            }
            self.deliverImagePickIfNeeded(
                self.imagePickerTracker.complete(reqId: reqId, payload: payloadsJson)
            )
        }
    }

    func presentFilePicker(reqId: Int64, maxCount: Int32) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.deliverFilePickIfNeeded(self.filePickerTracker.begin(reqId: reqId))
            if let oldSession = self.activeDocumentPickerSession {
                self.activeDocumentPickerSession = nil
                oldSession.picker?.dismiss(animated: false)
            }
            let clamped = max(1, min(4, Int(maxCount)))
            self.presentDocumentPickerWithRetry(reqId: reqId, selectionLimit: clamped, remainingRetries: 6)
        }
    }

    private func presentDocumentPickerWithRetry(reqId: Int64, selectionLimit: Int, remainingRetries: Int) {
        guard self.filePickerTracker.activeReqId == reqId else { return }
        guard let presenter = Self.topMostViewController(),
              !presenter.isBeingDismissed,
              presenter.presentedViewController?.isBeingDismissed != true
        else {
            if remainingRetries > 0 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { [weak self] in
                    self?.presentDocumentPickerWithRetry(
                        reqId: reqId,
                        selectionLimit: selectionLimit,
                        remainingRetries: remainingRetries - 1
                    )
                }
            } else {
                self.finishFilePick(reqId: reqId, payloadJson: nil)
            }
            return
        }

        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.item], asCopy: true)
        picker.allowsMultipleSelection = selectionLimit > 1
        let session = DocumentPickerSession(
            reqId: reqId,
            selectionLimit: selectionLimit,
            onPickStarted: { [weak self] startedReqId in
                self?.markFilePickProcessing(reqId: startedReqId)
            },
            onComplete: { [weak self] completedReqId, payloadJson in
                self?.finishFilePick(reqId: completedReqId, payloadJson: payloadJson)
            },
            onInteractiveDismiss: { [weak self] dismissedReqId in
                self?.handleFilePickerInteractiveDismiss(reqId: dismissedReqId)
            }
        )
        session.picker = picker
        picker.delegate = session
        picker.presentationController?.delegate = session
        self.activeDocumentPickerSession = session
        presenter.present(picker, animated: true)
    }

    private func markFilePickProcessing(reqId: Int64) {
        if Thread.isMainThread {
            self.filePickerTracker.markProcessing(reqId: reqId)
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.filePickerTracker.markProcessing(reqId: reqId)
            }
        }
    }

    private func handleFilePickerInteractiveDismiss(reqId: Int64) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let delivery = self.filePickerTracker.handleDismissed(reqId: reqId)
            if case .deliver = delivery {
                if self.activeDocumentPickerSession?.reqId == reqId {
                    self.activeDocumentPickerSession = nil
                }
                self.deliverFilePickIfNeeded(delivery)
            }
        }
    }

    func finishFilePick(reqId: Int64, payloadJson: String?) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if self.activeDocumentPickerSession?.reqId == reqId {
                self.activeDocumentPickerSession = nil
            }
            self.deliverFilePickIfNeeded(
                self.filePickerTracker.complete(reqId: reqId, payload: payloadJson)
            )
        }
    }

    private static func topMostViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
        let activeScene = scenes.first(where: { $0.activationState == .foregroundActive }) ?? scenes.first
        let windows = activeScene?.windows ?? []
        let keyWindow = windows.first(where: \.isKeyWindow)
            ?? windows.first(where: { !$0.isHidden && $0.rootViewController != nil })
        var current = keyWindow?.rootViewController
        while let presented = current?.presentedViewController {
            if presented.isBeingDismissed {
                break
            }
            current = presented
        }
        return current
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
    let onPickStarted: () -> Void
    let onComplete: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onPickStarted: onPickStarted, onComplete: onComplete)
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
        let onPickStarted: () -> Void
        let onComplete: (String?) -> Void
        private var didFinish = false

        init(onPickStarted: @escaping () -> Void, onComplete: @escaping (String?) -> Void) {
            self.onPickStarted = onPickStarted
            self.onComplete = onComplete
        }

        func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
            guard !didFinish else { return }
            didFinish = true
            let valid = Array(results.filter { $0.itemProvider.canLoadObject(ofClass: UIImage.self) }.prefix(4))
            guard !valid.isEmpty else {
                onComplete(nil)
                return
            }

            onPickStarted()
            let group = DispatchGroup()
            let lock = NSLock()
            var loadedByIdx: [Int: (UIImage, String)] = [:]

            for (idx, item) in valid.enumerated() {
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
    let onPickStarted: () -> Void
    let onComplete: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onPickStarted: onPickStarted, onComplete: onComplete)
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
        let onPickStarted: () -> Void
        let onComplete: (String?) -> Void
        private var didFinish = false

        init(onPickStarted: @escaping () -> Void, onComplete: @escaping (String?) -> Void) {
            self.onPickStarted = onPickStarted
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
            onPickStarted()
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
    static func encodeStagedBatchToJson(_ batch: PickedFileStaging.StagedBatch) -> String? {
        PickedFileStaging.encode(batch: batch) { url, fileName, index in
            guard let uiImg = UIImage(contentsOfFile: url.path),
                  let imgItem = IosImageEncoder.encodeSingle(image: uiImg, rawName: fileName, index: index)
            else {
                return nil
            }
            let approxBytes = Int64((imgItem.dataBase64.count * 3) / 4)
            return PickedFileStaging.EncodedFileItem(
                fileName: imgItem.fileName,
                mimeType: imgItem.mimeType,
                dataBase64: imgItem.dataBase64,
                sizeBytes: approxBytes,
                thumbnailBase64: imgItem.thumbnailBase64,
                isImage: true
            )
        }
    }
}

/// Strongly retained by `NativeBridgeCoordinator` for the full lifetime of a direct UIKit
/// `UIDocumentPickerViewController` presentation so weak delegate deallocation or SwiftUI
/// `.sheet(onDismiss:)` teardown can never drop picked documents.
private final class DocumentPickerSession: NSObject, UIDocumentPickerDelegate, UIAdaptivePresentationControllerDelegate {
    let reqId: Int64
    let selectionLimit: Int
    weak var picker: UIDocumentPickerViewController?
    private let onPickStarted: (Int64) -> Void
    private let onComplete: (Int64, String?) -> Void
    private let onInteractiveDismiss: (Int64) -> Void
    private var didFinish = false

    init(
        reqId: Int64,
        selectionLimit: Int,
        onPickStarted: @escaping (Int64) -> Void,
        onComplete: @escaping (Int64, String?) -> Void,
        onInteractiveDismiss: @escaping (Int64) -> Void
    ) {
        self.reqId = reqId
        self.selectionLimit = selectionLimit
        self.onPickStarted = onPickStarted
        self.onComplete = onComplete
        self.onInteractiveDismiss = onInteractiveDismiss
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        guard !didFinish else { return }
        didFinish = true
        onComplete(reqId, nil)
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard !didFinish else { return }
        didFinish = true
        guard !urls.isEmpty else {
            onComplete(reqId, nil)
            return
        }
        let reqId = self.reqId
        let limit = self.selectionLimit
        onPickStarted(reqId)
        let batch = PickedFileStaging.stage(urls: urls, limit: limit)
        DispatchQueue.global(qos: .userInitiated).async { [onComplete] in
            let json = IosFileEncoder.encodeStagedBatchToJson(batch)
            DispatchQueue.main.async {
                onComplete(reqId, json)
            }
        }
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        guard !didFinish else { return }
        didFinish = true
        onInteractiveDismiss(reqId)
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
