import SwiftUI
import AppKit

struct ContentView: View {
    @StateObject private var ble = BLECentralManager()

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("ClipboardBridge").font(.largeTitle)
            Text("macOS · BLE Central / GATT Client").foregroundStyle(.secondary)
            Text("S23에서 서버를 시작한 뒤 검색하고 기기를 선택하세요.")
            Text(ble.status).font(.headline).textSelection(.enabled)
            HStack {
                Button("검색 시작", action: ble.startScan).disabled(ble.active)
                Button("중지") { ble.stop() }.disabled(!ble.active)
                Button("Hello 보내기", action: ble.sendHello).disabled(!ble.ready || ble.waiting)
            }
            List(ble.devices) { device in
                HStack {
                    VStack(alignment: .leading) {
                        Text(device.name).lineLimit(1)
                        Text("RSSI \(device.rssi) dBm").font(.caption).foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("연결") { ble.connect(to: device.id) }.disabled(!ble.canSelectDevice)
                }
            }
            .frame(minHeight: 100)
            Text("보냄 \(ble.sent) · ACK 완료 \(ble.delivered) · 수신 \(ble.received)")
            Text("최근 수신: \(ble.lastReceived)")
            Text("송신 결과: \(ble.delivery)")
            Text(ble.transportStatus).font(.caption).foregroundStyle(.secondary)
            Text("고정 Hello만 전송합니다. 앱이 비활성화되면 연결이 중지됩니다.")
                .font(.caption).foregroundStyle(.secondary)
        }
        .padding(24)
        .frame(minWidth: 580, minHeight: 460)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in
            if ble.active { ble.stop(reason: "앱이 비활성화되어 중지되었습니다. 다시 검색해 주세요.") }
        }
        .onDisappear { ble.stop() }
    }
}

#Preview { ContentView() }
