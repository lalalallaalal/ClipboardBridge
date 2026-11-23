import AppKit
import Combine
import ServiceManagement
import SwiftUI

@MainActor
final class BridgeAppModel: ObservableObject {
    let ble = BLECentralManager()
    let historyImages = HistoryImageWindow()
    @Published private(set) var launchAtLogin = false
    @Published private(set) var loginNeedsApproval = false
    @Published private(set) var loginBusy = false
    @Published private(set) var loginStatus = "로그인 실행 상태 확인 중"
    private var observers: [NSObjectProtocol] = []
    private var started = false
    private var settingsWindow: NSWindow?

    func showSettings() {
        if settingsWindow == nil {
            let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 720, height: 760),
                styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
            window.title = "ClipboardBridge"
            window.appearance = NSAppearance(named: .aqua)
            window.identifier = NSUserInterfaceItemIdentifier("ClipboardBridge.settings")
            window.contentViewController = NSHostingController(rootView: ContentView(model: self, ble: ble))
            window.isReleasedWhenClosed = false
            window.setFrameAutosaveName("ClipboardBridge.settings")
            window.center()
            settingsWindow = window
        }
        settingsWindow?.makeKeyAndOrderFront(nil)
        NSApp.activate()
    }

    func start() {
        guard !started else { return }
        started = true
        refreshLoginStatus()
        let workspace = NSWorkspace.shared.notificationCenter
        observers.append(workspace.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.ble.systemWillSleep() }
        })
        observers.append(workspace.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.ble.systemDidWake() }
        })
        ble.startBackground()
    }
    func shutdown() {
        observers.forEach(NSWorkspace.shared.notificationCenter.removeObserver)
        observers.removeAll()
        ble.shutdown()
    }
    func refreshLoginStatus() {
        let status = SMAppService.mainApp.status
        launchAtLogin = status == .enabled
        loginNeedsApproval = status == .requiresApproval
        switch status {
        case .enabled: loginStatus = "로그인 시 자동 실행 켜짐"
        case .requiresApproval: loginStatus = "로그인 항목 설정에서 ClipboardBridge 실행을 허용해 주세요."
        case .notRegistered: loginStatus = "로그인 시 자동 실행 꺼짐"
        case .notFound: loginStatus = "설치된 앱의 로그인 항목을 찾지 못했습니다."
        @unknown default: loginStatus = "로그인 항목 상태를 확인할 수 없습니다."
        }
    }
    func setLaunchAtLogin(_ enabled: Bool) {
        guard !loginBusy else { return }
        loginBusy = true
        Task { @MainActor in
            do {
                if enabled {
                    if SMAppService.mainApp.status != .enabled { try SMAppService.mainApp.register() }
                } else { try await SMAppService.mainApp.unregister() }
                refreshLoginStatus()
            } catch {
                refreshLoginStatus()
                if !loginNeedsApproval { loginStatus = "로그인 자동 실행을 설정하지 못했습니다. 로그인 항목 설정을 확인해 주세요." }
            }
            loginBusy = false
        }
    }
    func openLoginSettings() { SMAppService.openSystemSettingsLoginItems() }
}
