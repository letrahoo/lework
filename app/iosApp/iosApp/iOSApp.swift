import SwiftUI

@main
struct iOSApp: App {
    @UIApplicationDelegateAdaptor(ApnsRegistration.self) private var apns
    @Environment(\.scenePhase) private var phase
    @StateObject private var sync = HealthSync.shared

    var body: some Scene {
        WindowGroup {
            ContentView()
                .onChange(of: phase) { phase in
                    if phase == .active {
                        sync.resume()
                        ApnsRegistration.refreshIfRequested()
                    }
                }
        }
    }
}
