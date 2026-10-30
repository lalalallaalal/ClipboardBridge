import SwiftUI
import AppKit

struct ContentView: View {
    @StateObject private var ble = BLECentralManager()
    @State private var code = ""
    @State private var editPairing = false
    @State private var confirmForget = false
    @State private var windowID: ObjectIdentifier?
    @AppStorage("ClipboardBridge.peerAlias") private var peerAlias = "Galaxy S23"

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("ClipboardBridge").font(.largeTitle)
            Text("Mac ↔ S23 · 암호화된 텍스트 공유").foregroundStyle(.secondary)
            if !ble.hasPairing || editPairing {
                GroupBox("처음 한 번 연결 코드 등록") {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("S23에서 ‘새 연결 코드 만들기 → 코드 보기’를 누르고 32자리 코드를 입력하세요.")
                        SecureField("32자리 연결 코드 (하이픈·공백 허용)", text: $code)
                            .textFieldStyle(.roundedBorder)
                            .onSubmit(savePairing)
                        Button("연결 코드 저장", action: savePairing).disabled(code.isEmpty || ble.active)
                    }.padding(6)
                }
            }
            HStack {
                Text("상대 기기")
                TextField("기기 별명", text: $peerAlias).textFieldStyle(.roundedBorder).frame(maxWidth: 220)
                    .onChange(of: peerAlias) { _, value in if value.count > 40 { peerAlias = String(value.prefix(40)) } }
                Spacer()
                if ble.hasPairing {
                    Button("코드 변경") { editPairing.toggle(); code = "" }.disabled(ble.active)
                    Button("연결 코드 삭제") { confirmForget = true }.disabled(ble.active)
                }
            }
            Text(ble.status).font(.headline).textSelection(.enabled)
            HStack {
                Button("검색 시작", action: ble.startScan).disabled(ble.active || !ble.hasPairing)
                Button(ble.waiting ? "전송 취소·연결 중지" : "연결 중지") { ble.stop() }.disabled(!ble.active)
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
            }.frame(minHeight: 80, maxHeight: 140)
            GroupBox("클립보드 공유 · \(peerAlias)") {
                VStack(alignment: .leading, spacing: 12) {
                    Text("Mac에서 텍스트를 복사한 뒤 보내세요. 수신한 내용은 ‘복사’를 눌러야 클립보드에 들어갑니다.")
                    HStack {
                        Button("클립보드 보내기", action: ble.sendClipboard).disabled(!ble.authenticated || ble.waiting)
                        Button("받은 내용 복사", action: ble.copyReceived).disabled(!ble.authenticated || ble.receivedText == nil)
                    }
                    if ble.waiting { ProgressView(value: ble.progress) }
                    Text("보냄 \(ble.sent) · 전달 확인 \(ble.delivered) · 수신 \(ble.received)")
                    Text("받은 텍스트: \(ble.receivedBytes)바이트")
                    Text(ble.delivery).textSelection(.enabled)
                }.padding(6)
            }
            Text("일반 텍스트 최대 64 KiB. Mac의 다른 창으로 전환해도 연결을 유지합니다. S23 앱은 화면에 열어 두세요.")
                .font(.caption).foregroundStyle(.secondary)
            DisclosureGroup("연결 진단") { Text(ble.transportStatus).font(.caption) }
        }
        .padding(24)
        .frame(minWidth: 640, minHeight: 600)
        .background(WindowReader { windowID = ObjectIdentifier($0) })
        .task { ble.loadPairing() }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { note in
            if let window = note.object as? NSWindow, ObjectIdentifier(window) == windowID { ble.stop() }
        }
        .alert("Mac의 연결 코드를 삭제할까요?", isPresented: $confirmForget) {
            Button("취소", role: .cancel) { }
            Button("삭제", role: .destructive) { ble.forgetPairing(); code = "" }
        } message: { Text("다시 연결하려면 S23의 코드를 등록해야 합니다.") }
    }
    private func savePairing() {
        if ble.savePairing(code) { code = ""; editPairing = false }
    }
}

/// Observe this window's close, without treating focus loss or minimization as disconnects.
private struct WindowReader: NSViewRepresentable {
    let onWindow: (NSWindow) -> Void
    func makeNSView(context: Context) -> NSView { ReportingView(onWindow: onWindow) }
    func updateNSView(_ nsView: NSView, context: Context) { }
    private final class ReportingView: NSView {
        let onWindow: (NSWindow) -> Void
        init(onWindow: @escaping (NSWindow) -> Void) { self.onWindow = onWindow; super.init(frame: .zero) }
        required init?(coder: NSCoder) { fatalError("Unsupported initializer") }
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let window { DispatchQueue.main.async { self.onWindow(window) } }
        }
    }
}

#Preview { ContentView() }
