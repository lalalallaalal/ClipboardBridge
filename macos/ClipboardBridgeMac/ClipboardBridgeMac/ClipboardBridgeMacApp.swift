//
//  ClipboardBridgeMacApp.swift
//  ClipboardBridgeMac
//
//  Created by lala on 10/30/26.
//

import SwiftUI
import AppKit

@MainActor
final class BridgeAppDelegate: NSObject, NSApplicationDelegate {
    let model = BridgeAppModel()
    func applicationDidFinishLaunching(_ notification: Notification) {
        model.start()
        NSApp.servicesProvider = self
        if !model.ble.autoConnectionEnabled || !model.ble.hasPairing { model.showSettings() }
    }
    /// The Finder menu item "Galaxy로 보내기", declared in Info.plist.
    @objc func sendToGalaxy(_ pasteboard: NSPasteboard, userData: String, error: AutoreleasingUnsafeMutablePointer<NSString>) {
        let files = pasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        if !files.isEmpty { model.sendFiles(files) }
    }
    func applicationWillTerminate(_ notification: Notification) { model.shutdown() }
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        model.showSettings()
        return false
    }
}

@main
struct ClipboardBridgeMacApp: App {
    @NSApplicationDelegateAdaptor(BridgeAppDelegate.self) private var delegate
    var body: some Scene {
        MenuBarExtra("ClipboardBridge", systemImage: "doc.on.clipboard") {
            BridgeMenu(model: delegate.model, ble: delegate.model.ble)
        }
    }
}

private struct BridgeMenu: View {
    @ObservedObject var model: BridgeAppModel
    @ObservedObject var ble: BLECentralManager
    var body: some View {
        Text(ble.lanReady ? "고속 연결됨" : ble.status)
        Divider()
        Toggle("Galaxy와 자동으로 연결", isOn: Binding(get: { ble.autoConnectionEnabled }, set: ble.setAutoConnection))
        Toggle("복사하면 자동으로 보내기", isOn: Binding(get: { ble.autoForwardEnabled }, set: ble.setAutoForward))
        Button("지금 다시 연결", action: ble.retryNow)
        Button("연결 끄기") { ble.stop() }
        Divider()
        Button("ClipboardBridge 열기", action: model.showSettings)
        Button("파일 보내기…", action: model.pickFiles).disabled(!ble.lanReady)
        Button("받은 파일 폴더 열기", action: model.openReceivedFolder)
        Toggle("Mac을 켜면 자동으로 실행", isOn: Binding(get: { model.launchAtLogin }, set: model.setLaunchAtLogin))
            .disabled(model.loginBusy)
        if model.loginNeedsApproval { Button("시스템 설정에서 허용하기", action: model.openLoginSettings) }
        Divider()
        Button("종료") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }
}
