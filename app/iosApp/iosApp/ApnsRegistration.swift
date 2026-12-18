import OSLog
import Shared
import UIKit
import UserNotifications

/// Kotlin requests registration only after a capable, paired owner Hub has connected.
/// Never asks for permission just because the app launched, and never persists or logs a token.
@MainActor
final class ApnsRegistration: NSObject, UIApplicationDelegate {
    #if LEWORK_APNS_development
    private static let environment = "sandbox"
    #elseif LEWORK_APNS_production
    private static let environment = "production"
    #else
    #error("Configure LEWORK_APNS_ENVIRONMENT for this signing configuration")
    #endif
    private static let logger = Logger(subsystem: "dev.lework", category: "APNs")
    private static var requested = false
    private static var checkingPermission = false

    static func requestAuthorizationIfNeeded() {
        requested = true
        refreshIfRequested()
    }

    static func refreshIfRequested() {
        guard requested, !checkingPermission else { return }
        checkingPermission = true
        Task {
            defer { checkingPermission = false }
            let center = UNUserNotificationCenter.current()
            let settings = await center.notificationSettings()
            switch settings.authorizationStatus {
            case .authorized, .provisional, .ephemeral:
                break
            case .notDetermined, .denied:
                update(nil)
                return
            @unknown default:
                return
            }
            UIApplication.shared.registerForRemoteNotifications()
        }
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        guard !deviceToken.isEmpty else { return }
        Self.update(deviceToken.map { String(format: "%02x", $0) }.joined())
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        // Network and APNs outages can cause transient failures; don't revoke a previously valid token.
        Self.logger.error("APNs registration failed; check connectivity and signed push entitlements")
    }

    private static func update(_ token: String?) {
        IosNativeBridge.shared.updateApnsRegistration(deviceToken: token, environment: environment)
    }
}
