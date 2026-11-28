import SwiftUI
import WebKit

/// Native shell: shows the same control panel as the web version (Web/index.html),
/// but Bluetooth goes through iOS CoreBluetooth (see BLE.swift), so no Bluefy is needed
/// and the sticks keep running their built-in effect when the app is in the background.
@main
struct SvitloDuetApp: App {
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            ZStack {
                Color(red: 6 / 255, green: 6 / 255, blue: 11 / 255).ignoresSafeArea()
                PanelView()
            }
            .preferredColorScheme(.dark)
        }
        .onChange(of: phase) { newPhase in
            BLE.shared.appPhaseChanged(newPhase)
        }
    }
}

struct PanelView: UIViewRepresentable {
    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        let controller = WKUserContentController()

        // navigator.bluetooth shim, injected before the page's own scripts run
        if let url = Bundle.main.url(forResource: "ble-polyfill", withExtension: "js", subdirectory: "Web"),
           let js = try? String(contentsOf: url, encoding: .utf8) {
            controller.addUserScript(WKUserScript(source: js, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        }
        controller.add(BLE.shared, name: "ble")
        config.userContentController = controller
        config.allowsInlineMediaPlayback = true
        config.websiteDataStore = .default()

        let web = WKWebView(frame: .zero, configuration: config)
        web.isOpaque = false
        web.backgroundColor = UIColor(red: 6 / 255, green: 6 / 255, blue: 11 / 255, alpha: 1)
        web.scrollView.backgroundColor = web.backgroundColor
        web.scrollView.contentInsetAdjustmentBehavior = .never
        web.allowsBackForwardNavigationGestures = false
        BLE.shared.webView = web

        if let page = Bundle.main.url(forResource: "index", withExtension: "html", subdirectory: "Web") {
            web.loadFileURL(page, allowingReadAccessTo: page.deletingLastPathComponent())
        }
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
