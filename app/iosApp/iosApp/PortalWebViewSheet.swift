import HealthKit
import Network
import SwiftUI
import UIKit
import WebKit
import Shared

struct PortalBrowserPresentation: Identifiable, Equatable {
    let id: UUID
    let portalId: String
    let title: String
    let url: String
    let useTailnetProxy: Bool
    let embeddedOnly: Bool
    let proxyRulesJson: String
    let proxyPort: Int?
    let proxyUsername: String?
    let proxyPassword: String?
    let healthArchive: HealthArchiveConfig?
    let proxyEpoch: Int

    init(
        id: UUID = UUID(),
        portalId: String,
        title: String,
        url: String,
        useTailnetProxy: Bool,
        embeddedOnly: Bool,
        proxyRulesJson: String = "[]",
        proxyPort: Int?,
        proxyUsername: String?,
        proxyPassword: String?,
        healthArchive: HealthArchiveConfig?,
        proxyEpoch: Int = 0
    ) {
        self.id = id
        self.portalId = portalId
        self.title = title
        self.url = url
        self.useTailnetProxy = useTailnetProxy
        self.embeddedOnly = embeddedOnly
        self.proxyRulesJson = proxyRulesJson
        self.proxyPort = proxyPort
        self.proxyUsername = proxyUsername
        self.proxyPassword = proxyPassword
        self.healthArchive = healthArchive
        self.proxyEpoch = proxyEpoch
    }

    var webViewIdentity: String {
        "\(id.uuidString)-\(proxyEpoch)-\(proxyPort ?? 0)"
    }

    func withRefreshedProxy(port: Int, username: String, password: String) -> PortalBrowserPresentation {
        PortalBrowserPresentation(
            id: id,
            portalId: portalId,
            title: title,
            url: url,
            useTailnetProxy: useTailnetProxy,
            embeddedOnly: embeddedOnly,
            proxyRulesJson: proxyRulesJson,
            proxyPort: port,
            proxyUsername: username,
            proxyPassword: password,
            healthArchive: healthArchive,
            proxyEpoch: proxyEpoch + 1
        )
    }
}

final class PortalWebViewModel: ObservableObject {
    @Published var pageTitle: String
    @Published var currentUrl: String
    @Published var canGoBack: Bool = false
    @Published var canGoForward: Bool = false
    @Published var estimatedProgress: Double = 0
    @Published var isLoading: Bool = true
    @Published var isRecoveringProxy: Bool = false
    @Published var errorMessage: String?

    weak var webView: WKWebView?

    init(title: String, url: String) {
        self.pageTitle = title
        self.currentUrl = url
    }

    func goBack() {
        webView?.goBack()
    }

    func goForward() {
        webView?.goForward()
    }

    func reload() {
        errorMessage = nil
        if let webView {
            if webView.url != nil {
                webView.reload()
            } else if let target = URL(string: currentUrl) {
                webView.load(URLRequest(url: target))
            }
        }
    }

    func openInSystemBrowser() {
        guard let target = URL(string: currentUrl) else { return }
        UIApplication.shared.open(target, options: [:], completionHandler: nil)
    }
}

struct PortalWebViewSheet: View {
    let presentation: PortalBrowserPresentation
    let onRecoverProxy: ((@escaping (String?) -> Void) -> Void)?
    let onDismiss: () -> Void

    @State private var showHealth = false
    @StateObject private var model: PortalWebViewModel

    private let bgDim = Color(red: 30.0 / 255.0, green: 35.0 / 255.0, blue: 38.0 / 255.0)
    private let bg1 = Color(red: 39.0 / 255.0, green: 46.0 / 255.0, blue: 51.0 / 255.0)
    private let bg2 = Color(red: 46.0 / 255.0, green: 56.0 / 255.0, blue: 60.0 / 255.0)
    private let border = Color(red: 65.0 / 255.0, green: 75.0 / 255.0, blue: 80.0 / 255.0)
    private let fg = Color(red: 211.0 / 255.0, green: 198.0 / 255.0, blue: 170.0 / 255.0)
    private let muted = Color(red: 157.0 / 255.0, green: 169.0 / 255.0, blue: 160.0 / 255.0)
    private let aqua = Color(red: 131.0 / 255.0, green: 192.0 / 255.0, blue: 146.0 / 255.0)
    private let green = Color(red: 167.0 / 255.0, green: 192.0 / 255.0, blue: 128.0 / 255.0)
    private let red = Color(red: 230.0 / 255.0, green: 126.0 / 255.0, blue: 128.0 / 255.0)

    init(
        presentation: PortalBrowserPresentation,
        onRecoverProxy: ((@escaping (String?) -> Void) -> Void)? = nil,
        onDismiss: @escaping () -> Void
    ) {
        self.presentation = presentation
        self.onRecoverProxy = onRecoverProxy
        self.onDismiss = onDismiss
        _model = StateObject(wrappedValue: PortalWebViewModel(title: presentation.title, url: presentation.url))
    }

    private func triggerRetryWithProxyRecovery() {
        guard presentation.useTailnetProxy, let onRecoverProxy else {
            model.reload()
            return
        }
        guard !model.isRecoveringProxy else { return }
        model.isRecoveringProxy = true
        model.errorMessage = nil
        model.isLoading = true
        onRecoverProxy { err in
            DispatchQueue.main.async {
                model.isRecoveringProxy = false
                if let err, !err.isEmpty {
                    model.isLoading = false
                    model.errorMessage = err
                }
            }
        }
    }

    private var currentHost: String {
        URL(string: model.currentUrl)?.host ?? ""
    }

    var body: some View {
        VStack(spacing: 0) {
            VStack(spacing: 0) {
                HStack(spacing: 6) {
                    Button(action: onDismiss) {
                        Image(systemName: "xmark")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(fg)
                            .frame(width: 34, height: 34)
                    }
                    Button(action: model.goBack) {
                        Image(systemName: "chevron.left")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(model.canGoBack ? fg : muted.opacity(0.35))
                            .frame(width: 32, height: 34)
                    }
                    .disabled(!model.canGoBack)

                    Button(action: model.goForward) {
                        Image(systemName: "chevron.right")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(model.canGoForward ? fg : muted.opacity(0.35))
                            .frame(width: 32, height: 34)
                    }
                    .disabled(!model.canGoForward)

                    VStack(alignment: .leading, spacing: 1) {
                        HStack(spacing: 5) {
                            Text(model.pageTitle.isEmpty ? presentation.title : model.pageTitle)
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(fg)
                                .lineLimit(1)
                            if presentation.useTailnetProxy {
                                Text("内网直连")
                                    .font(.system(size: 10, weight: .medium))
                                    .foregroundColor(aqua)
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(bg2)
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 4)
                                            .stroke(aqua.opacity(0.5), lineWidth: 0.75)
                                    )
                                    .cornerRadius(4)
                            }
                        }
                        if !currentHost.isEmpty {
                            Text(currentHost)
                                .font(.system(size: 11))
                                .foregroundColor(muted)
                                .lineLimit(1)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)

                    Button(action: {
                        if model.errorMessage != nil && presentation.useTailnetProxy {
                            triggerRetryWithProxyRecovery()
                        } else {
                            model.reload()
                        }
                    }) {
                        Image(systemName: "arrow.clockwise")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundColor(fg)
                            .frame(width: 32, height: 34)
                    }
                    .disabled(model.isRecoveringProxy)

                    if !presentation.embeddedOnly {
                        Button(action: model.openInSystemBrowser) {
                            Image(systemName: "safari")
                                .font(.system(size: 15, weight: .medium))
                                .foregroundColor(fg)
                                .frame(width: 34, height: 34)
                        }
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 6)
                .background(bg1)

                if model.isLoading && model.estimatedProgress > 0 && model.estimatedProgress < 1 {
                    ProgressView(value: model.estimatedProgress)
                        .progressViewStyle(.linear)
                        .tint(green)
                        .background(bg2)
                }

                if let config = presentation.healthArchive,
                   let destination = ArchiveDestination(presentation),
                   HKHealthStore.isHealthDataAvailable(),
                   HealthSync.shared.canAttach(destination) {
                    Button {
                        showHealth = true
                    } label: {
                        Label(config.resolvedActionTitle, systemImage: "heart.text.square")
                            .font(.headline).foregroundColor(green)
                            .frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .onAppear { HealthSync.shared.attach(presentation) }
                    .sheet(isPresented: $showHealth, onDismiss: { model.reload() }) {
                        HealthSettings(portal: presentation, config: config, sync: HealthSync.shared)
                    }
                }
                Divider().background(border)
            }

            ZStack {
                PortalWKWebViewContainer(presentation: presentation, model: model)
                    .id(presentation.webViewIdentity)
                    .ignoresSafeArea(edges: .bottom)

                if model.isRecoveringProxy {
                    VStack(spacing: 10) {
                        ProgressView()
                            .tint(green)
                        Text("正在重新建立内网通道…")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundColor(muted)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(bgDim.opacity(0.92))
                } else if let err = model.errorMessage {
                    VStack(spacing: 12) {
                        Text("页面加载遇到问题")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundColor(red)
                        Text(err)
                            .font(.system(size: 13))
                            .foregroundColor(muted)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 24)
                        HStack(spacing: 12) {
                            Button("重试") {
                                triggerRetryWithProxyRecovery()
                            }
                            .font(.system(size: 14, weight: .semibold))
                            .padding(.horizontal, 18)
                            .padding(.vertical, 9)
                            .background(green)
                            .foregroundColor(bgDim)
                            .cornerRadius(8)

                            if !presentation.embeddedOnly {
                                Button("系统浏览器打开") {
                                    model.openInSystemBrowser()
                                }
                                .font(.system(size: 14, weight: .medium))
                                .padding(.horizontal, 14)
                                .padding(.vertical, 9)
                                .foregroundColor(fg)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 8)
                                        .stroke(border, lineWidth: 1)
                                )
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(bgDim.opacity(0.96))
                }
            }
        }
        .background(bgDim.ignoresSafeArea())
        .preferredColorScheme(.dark)
        .onChange(of: presentation.proxyEpoch) { _ in
            model.errorMessage = nil
            model.isLoading = true
            if presentation.healthArchive != nil {
                HealthSync.shared.attach(presentation)
            }
        }
    }
}

private struct PortalWKWebViewContainer: UIViewRepresentable {
    // Dedicated persistent data store UUID so internal SSO/app cookies survive across portal sessions
    // while keeping proxy configuration isolated from any other WebKit usage.
    private static let tailnetStoreId = UUID(uuidString: "9B4E2D31-6F8A-4D7C-A5E1-4F92C0E31B88")!

    let presentation: PortalBrowserPresentation
    @ObservedObject var model: PortalWebViewModel

    func makeCoordinator() -> Coordinator {
        Coordinator(model: model, protectedEntry: presentation.embeddedOnly ? presentation.url : nil)
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        if presentation.embeddedOnly { config.websiteDataStore = .nonPersistent() }
        config.allowsInlineMediaPlayback = true
        config.defaultWebpagePreferences.allowsContentJavaScript = true

        if presentation.useTailnetProxy,
           #available(iOS 17.0, *),
           let port = presentation.proxyPort,
           let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)),
           let username = presentation.proxyUsername,
           let password = presentation.proxyPassword
        {
            let endpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: nwPort)
            let proxyConfig = ProxyConfiguration(httpCONNECTProxy: endpoint)
            proxyConfig.applyCredential(username: username, password: password)
            let store = presentation.embeddedOnly ? config.websiteDataStore : WKWebsiteDataStore(forIdentifier: Self.tailnetStoreId)
            store.proxyConfigurations = [proxyConfig]
            config.websiteDataStore = store
        }

        let webView = WKWebView(frame: .zero, configuration: config)
        if presentation.embeddedOnly { webView.allowsLinkPreview = false }
        webView.isOpaque = false
        webView.backgroundColor = UIColor(red: 30.0 / 255.0, green: 35.0 / 255.0, blue: 38.0 / 255.0, alpha: 1.0)
        webView.scrollView.backgroundColor = webView.backgroundColor
        webView.allowsBackForwardNavigationGestures = true
        webView.navigationDelegate = context.coordinator
        webView.uiDelegate = context.coordinator

        context.coordinator.observe(webView)
        model.webView = webView

        let initialTarget = presentation.embeddedOnly
            ? presentation.url
            : (model.currentUrl.isEmpty ? presentation.url : model.currentUrl)
        if let initialUrl = URL(string: initialTarget) {
            webView.load(URLRequest(url: initialUrl))
        }
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        coordinator.stopObserving()
        uiView.stopLoading()
        uiView.navigationDelegate = nil
        uiView.uiDelegate = nil
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        private let model: PortalWebViewModel
        private var observations: [NSKeyValueObservation] = []

        private let protectedEntry: String?

        init(model: PortalWebViewModel, protectedEntry: String?) {
            self.protectedEntry = protectedEntry
            self.model = model
        }

        func observe(_ webView: WKWebView) {
            observations = [
                webView.observe(\.estimatedProgress, options: [.new]) { [weak self] wv, _ in
                    DispatchQueue.main.async { self?.model.estimatedProgress = wv.estimatedProgress }
                },
                webView.observe(\.isLoading, options: [.new]) { [weak self] wv, _ in
                    DispatchQueue.main.async {
                        self?.model.isLoading = wv.isLoading
                        self?.model.canGoBack = wv.canGoBack
                        self?.model.canGoForward = wv.canGoForward
                    }
                },
                webView.observe(\.canGoBack, options: [.new]) { [weak self] wv, _ in
                    DispatchQueue.main.async { self?.model.canGoBack = wv.canGoBack }
                },
                webView.observe(\.canGoForward, options: [.new]) { [weak self] wv, _ in
                    DispatchQueue.main.async { self?.model.canGoForward = wv.canGoForward }
                },
                webView.observe(\.title, options: [.new]) { [weak self] wv, _ in
                    let t = wv.title?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                    if !t.isEmpty && !t.lowercased().hasPrefix("http") {
                        DispatchQueue.main.async { self?.model.pageTitle = t }
                    }
                },
                webView.observe(\.url, options: [.new]) { [weak self] wv, _ in
                    if let abs = wv.url?.absoluteString, !abs.isEmpty {
                        DispatchQueue.main.async { self?.model.currentUrl = abs }
                    }
                },
            ]
        }

        func stopObserving() {
            observations.forEach { $0.invalidate() }
            observations.removeAll()
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
        ) {
            guard let url = navigationAction.request.url else {
                decisionHandler(.cancel)
                return
            }
            if let entry = protectedEntry {
                guard navigationAction.targetFrame?.isMainFrame == true,
                      navigationAction.request.httpMethod == "GET" else {
                    decisionHandler(.cancel)
                    return
                }
                if url.absoluteString == entry {
                    decisionHandler(.allow)
                    return
                }
                decisionHandler(.cancel)
                if EmbeddedPortalNavigation.shared.isAuthentication(entry: entry, target: url.absoluteString) {
                    UIApplication.shared.open(url)
                }
                return
            }
            let scheme = (url.scheme ?? "").lowercased()
            if scheme == "https" || scheme == "about" {
                decisionHandler(.allow)
                return
            }
            if scheme == "http" || scheme == "mailto" || scheme == "tel" {
                UIApplication.shared.open(url, options: [:], completionHandler: nil)
            }
            decisionHandler(.cancel)
        }

        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            DispatchQueue.main.async {
                self.model.errorMessage = nil
            }
        }

        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                return
            }
            DispatchQueue.main.async {
                self.model.errorMessage = error.localizedDescription
            }
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                return
            }
            DispatchQueue.main.async {
                self.model.errorMessage = error.localizedDescription
            }
        }

        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            guard protectedEntry == nil else { return nil }
            if navigationAction.targetFrame == nil,
               let url = navigationAction.request.url,
               (url.scheme ?? "").lowercased() == "https"
            {
                webView.load(navigationAction.request)
            }
            return nil
        }

        func webView(
            _ webView: WKWebView,
            runJavaScriptAlertPanelWithMessage message: String,
            initiatedByFrame frame: WKFrameInfo,
            completionHandler: @escaping () -> Void
        ) {
            guard let presenter = Self.topViewController() else {
                completionHandler()
                return
            }
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "确定", style: .default) { _ in completionHandler() })
            presenter.present(alert, animated: true)
        }

        func webView(
            _ webView: WKWebView,
            runJavaScriptConfirmPanelWithMessage message: String,
            initiatedByFrame frame: WKFrameInfo,
            completionHandler: @escaping (Bool) -> Void
        ) {
            guard let presenter = Self.topViewController() else {
                completionHandler(false)
                return
            }
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "取消", style: .cancel) { _ in completionHandler(false) })
            alert.addAction(UIAlertAction(title: "确定", style: .default) { _ in completionHandler(true) })
            presenter.present(alert, animated: true)
        }

        private static func topViewController() -> UIViewController? {
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            let root = scenes.flatMap(\.windows).first(where: \.isKeyWindow)?.rootViewController
            var current = root
            while let presented = current?.presentedViewController {
                current = presented
            }
            return current
        }
    }
}
