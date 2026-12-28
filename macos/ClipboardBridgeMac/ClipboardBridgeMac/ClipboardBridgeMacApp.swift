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
        if !model.ble.autoConnectionEnabled || !model.ble.hasPairing { model.showSettings() }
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
        Button("받은 파일 폴더 열기", action: model.openReceivedFolder)
        Toggle("Mac을 켜면 자동으로 실행", isOn: Binding(get: { model.launchAtLogin }, set: model.setLaunchAtLogin))
            .disabled(model.loginBusy)
        if model.loginNeedsApproval { Button("시스템 설정에서 허용하기", action: model.openLoginSettings) }
        Divider()
        Button("종료") { NSApp.terminate(nil) }.keyboardShortcut("q")
    }
}
