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
    @Published private(set) var loginStatus = "자동 실행 설정을 확인하고 있어요."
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
        ble.history.removeSharedFiles()
    }
    func refreshLoginStatus() {
        let status = SMAppService.mainApp.status
        launchAtLogin = status == .enabled
        loginNeedsApproval = status == .requiresApproval
        switch status {
        case .enabled: loginStatus = "Mac을 켜면 ClipboardBridge도 함께 켜져요."
        case .requiresApproval: loginStatus = "시스템 설정의 로그인 항목에서 ClipboardBridge를 허용해 주세요."
        case .notRegistered: loginStatus = "Mac을 켠 뒤 ClipboardBridge를 직접 열어야 해요."
        case .notFound: loginStatus = "자동 실행을 설정하려면 앱을 응용 프로그램 폴더로 옮긴 뒤 다시 열어 주세요."
        @unknown default: loginStatus = "자동 실행 설정을 확인하지 못했어요."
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
                if !loginNeedsApproval { loginStatus = "자동 실행을 설정하지 못했어요. 시스템 설정의 로그인 항목을 확인해 주세요." }
            }
            loginBusy = false
        }
    }
    /// Makes the standard folder if no file has arrived yet, so there is always something to show.
    func openReceivedFolder() {
        let folder = ble.receivedFolder; folder.refresh()
        if folder.picked == nil { try? FileManager.default.createDirectory(at: folder.standard, withIntermediateDirectories: true) }
        NSWorkspace.shared.open(folder.url)
    }
    func openLoginSettings() { SMAppService.openSystemSettingsLoginItems() }
}
