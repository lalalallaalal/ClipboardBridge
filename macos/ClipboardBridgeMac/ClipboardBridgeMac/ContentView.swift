import SwiftUI
import AppKit

struct ContentView: View {
    @ObservedObject var model: BridgeAppModel
    @ObservedObject var ble: BLECentralManager
    @State private var code = ""
    @State private var editPairing = false
    @State private var confirmForget = false
    @AppStorage("ClipboardBridge.peerAlias") private var peerAlias = "Galaxy S23"

    var body: some View {
        TabView {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text("ClipboardBridge").font(.largeTitle)
                    Text("Mac ↔ S23 · 암호화된 클립보드 공유").foregroundStyle(.secondary)
                    HStack {
                        Toggle("로그인 시 실행", isOn: Binding(get: { model.launchAtLogin }, set: model.setLaunchAtLogin)).disabled(model.loginBusy)
                        Toggle("자동 연결·재연결", isOn: Binding(get: { ble.autoConnectionEnabled }, set: ble.setAutoConnection))
                        Button("로그인 항목 설정", action: model.openLoginSettings)
                    }
                    Text(model.loginStatus).font(.caption).foregroundStyle(.secondary)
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
                    Text(ble.lanReady ? "고속 연결됨 — 텍스트·이미지 공유 가능" : ble.status).font(.headline).textSelection(.enabled)
                    HStack {
                        Button(ble.autoConnectionEnabled ? "지금 다시 연결" : "검색 시작", action: ble.startScan)
                            .disabled((ble.active && !ble.autoConnectionEnabled) || !ble.hasPairing)
                        Button(ble.waiting ? "전송 취소·일시 중지" : "연결 일시 중지") { ble.stop() }.disabled(!ble.active)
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
                            Toggle("Mac 자동 보내기", isOn: Binding(get: { ble.autoForwardEnabled }, set: ble.setAutoForward))
                            Toggle("받은 내용 자동 복사", isOn: Binding(get: { ble.automaticReceive }, set: ble.setAutomaticReceive))
                            Text(ble.autoForwardStatus).font(.caption).foregroundStyle(.secondary)
                            Text("자동 보내기를 켜면 연결 후 새로 복사한 텍스트·이미지를 S23에 보냅니다. S23에서도 ‘받은 내용 자동 복사’를 켜세요.")
                            HStack {
                                Button("클립보드 보내기", action: ble.sendClipboard).disabled(!ble.canShare || ble.waiting)
                                Button("받은 내용 복사", action: ble.copyReceived).disabled(!ble.canShare || !ble.hasReceivedItem)
                            }
                            if ble.waiting { ProgressView(value: ble.progress) }
                            Text("보냄 \(ble.sent) · 전달 확인 \(ble.delivered) · 수신 \(ble.received)")
                            Text("받은 내용: \(ble.receivedBytes)바이트")
                            Text(ble.delivery).textSelection(.enabled)
                            Text("이미지 한 장 · LAN 최대 8 MiB / 16MP · 제한을 넘으면 축소됩니다.").font(.caption)
                            Text(ble.lanStatus).font(.caption)
                            HStack {
                                Button("LAN 다시 연결", action: ble.retryLAN).disabled(!ble.active || !ble.hasPairing)
                                Button("연결 속도 테스트", action: ble.runLANBenchmark).disabled(!ble.lanReady || ble.waiting)
                            }
                            if !ble.benchmarkResult.isEmpty { Text(ble.benchmarkResult).font(.caption).textSelection(.enabled) }
                            DisclosureGroup("캡처 단축키 안내") {
                                Text("익숙한 ⌘⇧4로 공유하려면 시스템 설정 → 키보드 → 키보드 단축키 → 스크린샷에서 ‘선택한 영역을 클립보드에 복사’를 ⌘⇧4로 바꾸세요. 기존 파일 저장 단축키는 다른 키로 옮겨 중복을 해제하세요. 캡처가 파일 대신 클립보드에 들어갑니다.")
                                Text("설정 없이 사용하려면 ⌃⇧⌘4로 영역을 캡처하거나, 미리보기 등에서 이미지를 복사하세요.")
                            }.font(.caption)
                        }.padding(6)
                    }
                    Text("창을 닫아도 메뉴 막대에서 계속 실행됩니다. 잠자기 후 자동 연결을 복구하며, 다시 연결한 뒤 새로 복사한 텍스트·이미지부터 보냅니다. S23에서는 백그라운드 수신을 켜 두세요.")
                        .font(.caption).foregroundStyle(.secondary)
                    DisclosureGroup("연결 진단") {
                        Text(ble.transportStatus).font(.caption)
                        Text("Bluetooth: \(ble.status)").font(.caption)
                        Text(ble.lanDiagnostic).font(.caption)
                        if !ble.lastConnectionFailure.isEmpty { Text("최근 연결 오류: \(ble.lastConnectionFailure)").font(.caption) }
                    }
                }
                .padding(24)
            }.tabItem { Text("공유") }
            HistoryView(ble: ble, history: ble.history).tabItem { Text("공유 기록") }
        }
        .frame(minWidth: 640, minHeight: 600)
        .task { ble.loadPairing(); model.refreshLoginStatus() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in model.refreshLoginStatus() }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { note in
            if (note.object as? NSWindow)?.identifier?.rawValue == "ClipboardBridge.settings" { code = ""; editPairing = false }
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

#Preview { let model = BridgeAppModel(); ContentView(model: model, ble: model.ble) }
