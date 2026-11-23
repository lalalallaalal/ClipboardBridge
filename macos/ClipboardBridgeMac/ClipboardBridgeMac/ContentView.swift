import SwiftUI
import AppKit

enum BridgeStyle {
    static let ink = Color(red: 0.14, green: 0.21, blue: 0.24)
    static let mint = Color(red: 0.08, green: 0.44, blue: 0.39)
    static let canvas = Color(red: 0.97, green: 0.98, blue: 0.96)
    static let wash = Color(red: 0.88, green: 0.96, blue: 0.92)
}

struct BridgeCard<Content: View>: View {
    private let content: Content
    init(@ViewBuilder content: () -> Content) { self.content = content() }
    var body: some View {
        VStack(alignment: .leading, spacing: 16) { content }
            .padding(22).frame(maxWidth: .infinity, alignment: .leading)
            .background(.white, in: RoundedRectangle(cornerRadius: 22))
            .overlay(RoundedRectangle(cornerRadius: 22).strokeBorder(BridgeStyle.mint.opacity(0.08)))
    }
}

struct ContentView: View {
    @ObservedObject var model: BridgeAppModel
    @ObservedObject var ble: BLECentralManager
    @State private var page = 0
    @State private var code = ""
    @State private var revealCode = false
    @State private var editPairing = false
    @State private var saveFailed = false
    @State private var confirmForget = false
    @AppStorage("ClipboardBridge.peerAlias") private var peerAlias = "Galaxy S23"
    private var input: PairingCodeInput { PairingCodeInput(code) }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Image(systemName: "doc.on.clipboard.fill").font(.title2)
                    .foregroundStyle(BridgeStyle.mint).frame(width: 48, height: 48)
                    .background(BridgeStyle.wash, in: RoundedRectangle(cornerRadius: 15))
                VStack(alignment: .leading, spacing: 3) {
                    Text("ClipboardBridge").font(.title2.bold())
                    Text("Mac과 Galaxy를 잇는 클립보드").font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
            }.padding(.horizontal, 28).padding(.top, 24).padding(.bottom, 20)
            Picker("화면", selection: $page) {
                Text("공유").tag(0); Text("기록").tag(1); Text("설정").tag(2)
            }.pickerStyle(.segmented).labelsHidden().padding(.horizontal, 28).padding(.bottom, 8)
            if page == 1 { HistoryView(ble: ble, history: ble.history, imageWindow: model.historyImages) }
            else {
                ScrollView {
                    VStack(alignment: .leading, spacing: 18) {
                        if page == 0 { sharingPage } else { settingsPage }
                    }.padding(28).frame(maxWidth: 800).frame(maxWidth: .infinity)
                }
            }
        }
        .frame(minWidth: 600, minHeight: 640)
        .background(BridgeStyle.canvas).foregroundStyle(BridgeStyle.ink)
        .tint(BridgeStyle.mint).preferredColorScheme(.light)
        .task { ble.loadPairing(); model.refreshLoginStatus() }
        .onChange(of: page) { _, _ in revealCode = false }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in model.refreshLoginStatus() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in revealCode = false }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResignKeyNotification)) { note in
            if (note.object as? NSWindow)?.identifier?.rawValue == "ClipboardBridge.settings" { revealCode = false }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { note in
            if (note.object as? NSWindow)?.identifier?.rawValue == "ClipboardBridge.settings" {
                code = ""; revealCode = false; editPairing = false; saveFailed = false
            }
        }
        .alert("Mac의 연결 코드를 삭제할까요?", isPresented: $confirmForget) {
            Button("취소", role: .cancel) { }
            Button("삭제", role: .destructive) { ble.forgetPairing(); code = ""; revealCode = false }
        } message: { Text("다시 연결하려면 S23의 코드를 등록해야 합니다.") }
    }

    @ViewBuilder private var sharingPage: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label(ble.lanReady ? "고속 연결됨" : (ble.canShare ? "텍스트 연결됨" : "연결 대기"),
                      systemImage: ble.canShare ? "checkmark.shield.fill" : "antenna.radiowaves.left.and.right")
                    .font(.caption.bold()).foregroundStyle(BridgeStyle.mint)
                Spacer()
                Text(peerAlias).font(.caption).foregroundStyle(.secondary)
            }
            Text(ble.canShare ? "복사하고, 바로 붙여넣으세요." : "기기를 가까이 두세요.")
                .font(.system(size: 27, weight: .bold)).fixedSize(horizontal: false, vertical: true)
            Text(ble.canShare ? (ble.autoForwardEnabled ? "새로 복사한 내용을 Galaxy에 자동으로 보냅니다." : "자동 보내기를 켜거나 아래 버튼으로 공유하세요.") : ble.status)
                .font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
            if ble.hasPairing && !ble.active {
                Button("기기 연결하기", action: ble.startScan).buttonStyle(.borderedProminent).controlSize(.large)
            }
        }.padding(24).frame(maxWidth: .infinity, alignment: .leading)
            .background(LinearGradient(colors: [BridgeStyle.wash, Color(red: 0.94, green: 0.92, blue: 0.99)],
                                       startPoint: .topLeading, endPoint: .bottomTrailing),
                        in: RoundedRectangle(cornerRadius: 24))
        if !ble.hasPairing { pairingEditor }
        if !ble.canShare && !ble.devices.isEmpty {
            BridgeCard {
                Text("근처 휴대폰").font(.headline)
                ForEach(ble.devices) { device in
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(device.name).lineLimit(1)
                            Text("연결 후 코드로 기기를 확인합니다.").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("연결") { ble.connect(to: device.id) }.disabled(!ble.canSelectDevice)
                    }
                }
            }
        }
        BridgeCard {
            HStack {
                Text("클립보드 공유").font(.headline)
                Spacer()
                Text("텍스트 · 이미지").font(.caption).foregroundStyle(.secondary)
            }
            Toggle("Mac 자동 보내기", isOn: Binding(get: { ble.autoForwardEnabled }, set: ble.setAutoForward)).toggleStyle(.switch)
            HStack(spacing: 12) {
                Button(action: ble.sendClipboard) { Label("클립보드 보내기", systemImage: "arrow.up.right") }
                    .buttonStyle(.borderedProminent).disabled(!ble.canShare || ble.waiting)
                Button("받은 내용 복사", action: ble.copyReceived).disabled(!ble.canShare || !ble.hasReceivedItem)
            }.controlSize(.large)
            if ble.waiting { ProgressView(value: ble.progress) }
            HStack {
                Label("보냄 \(ble.delivered)", systemImage: "arrow.up.circle")
                Spacer()
                Label("받음 \(ble.received)", systemImage: "arrow.down.circle")
            }.font(.callout).foregroundStyle(.secondary)
            if ble.delivery != "—" { Text(ble.delivery).font(.caption).foregroundStyle(.secondary).textSelection(.enabled) }
        }
        Text("창을 닫아도 공유는 계속됩니다. Galaxy에서는 상시 수신을 켜 두세요.")
            .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 4)
    }

    @ViewBuilder private var settingsPage: some View {
        BridgeCard {
            Text("자동으로, 편하게").font(.headline)
            Toggle("로그인 시 실행", isOn: Binding(get: { model.launchAtLogin }, set: model.setLaunchAtLogin)).disabled(model.loginBusy)
            Toggle("자동 연결·재연결", isOn: Binding(get: { ble.autoConnectionEnabled }, set: ble.setAutoConnection))
            Toggle("받은 내용 자동 복사", isOn: Binding(get: { ble.automaticReceive }, set: ble.setAutomaticReceive))
            Text(model.loginStatus).font(.caption).foregroundStyle(.secondary)
            if model.loginNeedsApproval { Button("로그인 항목 설정", action: model.openLoginSettings) }
        }.toggleStyle(.switch)
        BridgeCard {
            Text("연결된 기기").font(.headline)
            TextField("기기 별명", text: $peerAlias).textFieldStyle(.roundedBorder)
                .onChange(of: peerAlias) { _, value in if value.count > 40 { peerAlias = String(value.prefix(40)) } }
            Text(ble.lanReady ? "고속 연결됨 — 텍스트·이미지 공유 가능" : ble.status).font(.callout).textSelection(.enabled)
            HStack {
                Button("다시 연결", action: ble.retryNow).disabled(!ble.hasPairing)
                Button("연결 일시 중지") { ble.stop() }.disabled(!ble.active)
            }
        }
        if !ble.hasPairing || editPairing { pairingEditor }
        else {
            BridgeCard {
                Label("연결 코드가 안전하게 저장돼 있어요.", systemImage: "lock.shield").font(.headline)
                Text("코드를 바꾸려면 연결을 잠시 중지해야 합니다.").font(.caption).foregroundStyle(.secondary)
                HStack {
                    Button(ble.active ? "중지하고 코드 변경" : "코드 변경") {
                        if ble.active { ble.stop() }
                        code = ""; revealCode = false; saveFailed = false; editPairing = true
                    }
                    Button("연결 코드 삭제", role: .destructive) { confirmForget = true }.disabled(ble.active)
                }
            }
        }
        BridgeCard {
            DisclosureGroup("캡처와 이미지 공유") {
                Text("영역을 클립보드에 캡처하는 기본 단축키는 ⌃⇧⌘4입니다. 익숙한 ⌘⇧4로 바꾸려면 시스템 설정 → 키보드 → 키보드 단축키 → 스크린샷에서 지정하고, 기존 파일 저장 단축키의 중복을 해제하세요.").font(.callout).padding(.top, 8)
                Text("이미지는 같은 네트워크에서 한 장씩, 최대 8 MiB / 16MP로 공유합니다.").font(.caption).foregroundStyle(.secondary)
            }
            DisclosureGroup("연결 진단") {
                VStack(alignment: .leading, spacing: 8) {
                    Text(ble.status); Text(ble.lanStatus); Text(ble.autoForwardStatus)
                    Text(ble.transportStatus); Text(ble.lanDiagnostic)
                    Text("보냄 \(ble.sent) · 전달 확인 \(ble.delivered) · 수신 \(ble.received)")
                    if !ble.lastConnectionFailure.isEmpty { Text(ble.lastConnectionFailure) }
                    HStack {
                        Button("LAN 다시 연결", action: ble.retryLAN).disabled(!ble.active || !ble.hasPairing)
                        Button("연결 속도 테스트", action: ble.runLANBenchmark).disabled(!ble.lanReady || ble.waiting)
                    }
                    if !ble.benchmarkResult.isEmpty { Text(ble.benchmarkResult) }
                }.font(.caption).padding(.top, 8).textSelection(.enabled)
            }
        }
    }

    private var pairingEditor: some View {
        BridgeCard {
            Label(ble.hasPairing ? "연결 코드 변경" : "처음 한 번, 연결 코드 등록", systemImage: "key.horizontal").font(.headline)
            Text("S23의 설정에서 ‘코드 보기’를 눌러 표시된 32자리 코드를 입력하세요.").font(.callout).foregroundStyle(.secondary)
            HStack {
                Group {
                    if revealCode { TextField("32자리 연결 코드", text: $code) }
                    else { SecureField("32자리 연결 코드", text: $code) }
                }.textFieldStyle(.roundedBorder).font(.system(.body, design: .monospaced))
                    .onSubmit(savePairing).disabled(ble.active)
                Button { revealCode.toggle() } label: { Image(systemName: revealCode ? "eye.slash" : "eye") }
                    .accessibilityLabel(revealCode ? "코드 숨기기" : "코드 보기").help(revealCode ? "코드 숨기기" : "코드 보기")
            }
            HStack(alignment: .top) {
                Text(input.message).foregroundStyle(input.invalidPosition != nil || input.count > 32 ? Color.red : Color.secondary)
                Spacer()
                Text("\(input.count)/32").monospacedDigit()
            }.font(.caption)
            HStack {
                Button("연결 코드 저장", action: savePairing).buttonStyle(.borderedProminent).disabled(!input.isValid || ble.active)
                if ble.hasPairing { Button("취소") { editPairing = false; code = ""; revealCode = false; saveFailed = false } }
            }
            if saveFailed { Text(ble.status).font(.caption).foregroundStyle(.red).textSelection(.enabled) }
        }
    }
    private func savePairing() {
        guard input.isValid, !ble.active else { return }
        if ble.savePairing(code) { code = ""; revealCode = false; editPairing = false; saveFailed = false; page = 0 }
        else { saveFailed = true }
    }
}

#Preview { let model = BridgeAppModel(); ContentView(model: model, ble: model.ble) }
