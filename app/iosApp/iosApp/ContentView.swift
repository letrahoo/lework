import Shared
import SwiftUI

struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct ContentView: View {
    @StateObject private var bridge = NativeBridgeCoordinator()
    private let everforestBg0 = Color(red: 45.0 / 255.0, green: 53.0 / 255.0, blue: 59.0 / 255.0)

    var body: some View {
        ZStack {
            everforestBg0.ignoresSafeArea(.all)
            ComposeView()
                .ignoresSafeArea(.all)
        }
        .preferredColorScheme(.dark)
        .sheet(
            item: $bridge.activeSheet,
            onDismiss: {
                bridge.handleActiveSheetDismissed()
            },
            content: { sheet in
                switch sheet {
                case let .qrScanner(reqId):
                    QrScannerSheet { scanned in
                        bridge.finishQrScan(reqId: reqId, result: scanned)
                    }
                case let .photoPicker(reqId, selectionLimit):
                    PhotoPickerSheet(
                        selectionLimit: selectionLimit,
                        onPickStarted: {
                            bridge.markImagePickProcessing(reqId: reqId)
                        },
                        onComplete: { payloadsJson in
                            bridge.finishMultiImagePick(reqId: reqId, payloadsJson: payloadsJson)
                        }
                    )
                }
            }
        )
        .fullScreenCover(
            item: $bridge.activeFullScreenCover,
            onDismiss: {
                bridge.handleActiveFullScreenCoverDismissed()
            },
            content: { cover in
                switch cover {
                case let .cameraCapture(reqId):
                    CameraPhotoCaptureSheet(
                        onPickStarted: {
                            bridge.markImagePickProcessing(reqId: reqId)
                        },
                        onComplete: { payloadsJson in
                            bridge.finishMultiImagePick(reqId: reqId, payloadsJson: payloadsJson)
                        }
                    )
                    .ignoresSafeArea()
                case let .portal(presentation):
                    ActivePortalCoverView(bridge: bridge, initialPresentation: presentation)
                }
            }
        )
        .onOpenURL { url in
            IosNativeBridge.shared.handleIncomingUrl(url: url.absoluteString)
        }
    }
}

private struct ActivePortalCoverView: View {
    @ObservedObject var bridge: NativeBridgeCoordinator
    let initialPresentation: PortalBrowserPresentation

    var body: some View {
        let livePresentation = (bridge.activePortalPresentation?.id == initialPresentation.id)
            ? (bridge.activePortalPresentation ?? initialPresentation)
            : initialPresentation
        PortalWebViewSheet(
            presentation: livePresentation,
            onRecoverProxy: { completion in
                bridge.recoverActivePortalProxy(
                    presentationId: livePresentation.id,
                    completion: completion
                )
            },
            onDismiss: {
                bridge.dismissPortalBrowser()
            }
        )
    }
}
