import SwiftUI
import ComposeApp

// Shared with MainViewController.kt (same string literal must match).
let sharedFilesAvailableNotification = "com.tubetoast.tether.sharedFilesAvailable"

@main
struct iOSApp: App {
    private let notifications = IosAppContainer.companion.createReceiptNotifications()

    var body: some Scene {
        WindowGroup {
            ComposeView(notifications: notifications)
                .ignoresSafeArea()
                .onOpenURL { _ in
                    // iPad multitasking: Tether may already be foreground when the
                    // share URL arrives, so UIApplicationDidBecomeActiveNotification
                    // does not fire. Post explicitly so the Kotlin side drains.
                    NotificationCenter.default.post(
                        name: NSNotification.Name(sharedFilesAvailableNotification),
                        object: nil
                    )
                }
        }
    }
}
