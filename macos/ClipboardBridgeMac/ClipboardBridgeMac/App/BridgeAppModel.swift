import AppKit
import Combine
import ServiceManagement
import SwiftUI

/// Takes files anywhere in the window. The app's own pictures are left out: they came from the phone or went there already.
private final class FileDropWindow: NSWindow, NSDraggingDestination {
    var targeted: (Bool) -> Void = { _ in }
    var dropped: ([URL]) -> Void = { _ in }
    private func urls(_ drag: NSDraggingInfo) -> [URL] {
        guard drag.draggingSource == nil, attachedSheet == nil else { return [] }
        return drag.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }
    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        let accepted = !urls(sender).isEmpty
        targeted(accepted)
        return accepted ? .copy : []
    }
    func draggingExited(_ sender: NSDraggingInfo?) { targeted(false) }
    func draggingEnded(_ sender: NSDraggingInfo) { targeted(false) }
    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        let files = urls(sender)
        guard !files.isEmpty else { return false }
        // Finder waits for the answer, so the window comes up afterwards.
        DispatchQueue.main.async { [dropped] in dropped(files) }
        return true
    }
}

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
    @Published private(set) var dropTargeted = false
    /// Changes when the page that shows the files on their way should come up.
    @Published private(set) var fileRequests = 0

    func showSettings() {
        if settingsWindow == nil {
            let window = FileDropWindow(contentRect: NSRect(x: 0, y: 0, width: 720, height: 760),
                styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
            window.registerForDraggedTypes([.fileURL])
            window.targeted = { [weak self] in self?.dropTargeted = $0 }
            window.dropped = { [weak self] in self?.sendFiles($0) }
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
    /// Only for files the user has dropped, picked or sent from the Finder menu. Copying a file never sends it.
    func sendFiles(_ urls: [URL]) {
        showSettings(); fileRequests += 1
        ble.fileSender.send(urls)
    }
    func pickFiles() {
        showSettings()
        let panel = NSOpenPanel()
        panel.canChooseFiles = true; panel.canChooseDirectories = false; panel.allowsMultipleSelection = true
        panel.message = "Galaxy로 보낼 파일을 골라 주세요. 하나에 1GB까지, 한 번에 100개까지 보낼 수 있어요."
        panel.prompt = "보내기"
        if panel.runModal() == .OK { sendFiles(panel.urls) }
    }
    /// Makes the standard folder if no file has arrived yet, so there is always something to show.
    func openReceivedFolder() {
        let folder = ble.receivedFolder; folder.refresh()
        if folder.picked == nil { try? FileManager.default.createDirectory(at: folder.standard, withIntermediateDirectories: true) }
        NSWorkspace.shared.open(folder.url)
    }
    func openLoginSettings() { SMAppService.openSystemSettingsLoginItems() }
}
