import UIKit
import SwiftUI
import ComposeApp

struct ComposeView: UIViewControllerRepresentable {
    let notifications: IosReceiptNotifications

    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController(notifications: notifications)
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

