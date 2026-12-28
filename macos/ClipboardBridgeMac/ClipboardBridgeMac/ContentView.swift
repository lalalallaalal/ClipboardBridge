import SwiftUI
import AppKit
import CoreImage.CIFilterBuiltins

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

/// Drawn in memory only. Black on white with a quiet zone, whatever the window looks like.
struct PairingQRImage: View {
    let payload: String
    var body: some View {
        Group {
            if let image = Self.render(payload) { Image(decorative: image, scale: 1).interpolation(.none).resizable().scaledToFit() }
        }
        .padding(14).background(.white, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).strokeBorder(BridgeStyle.mint.opacity(0.15)))
        .accessibilityLabel("Galaxy 연결용 QR 코드")
    }
    private static func render(_ payload: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8); filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        return CIContext().createCGImage(output, from: output.extent)
    }
}

/// Files from the phone go here. Photos go to the album instead.
private struct ReceivedFolderCard: View {
    @ObservedObject var folder: ReceivedFolder
    let open: () -> Void
    @State private var problem = ""
    var body: some View {
        BridgeCard {
            Text("받은 파일 폴더").font(.headline)
            Label(folder.label, systemImage: "folder").font(.callout).textSelection(.enabled).help(folder.url.path)
            if folder.missing {
                Text("고른 폴더를 찾을 수 없어서 지금은 기본 폴더에 저장해요. 폴더가 다시 보이면 그곳에 저장해요.").font(.caption).foregroundStyle(.red)
            }
            if !problem.isEmpty { Text(problem).font(.caption).foregroundStyle(.red) }
            Text("Galaxy에서 보낸 동영상, 문서 같은 파일을 여기에 원본 그대로 저장해요. 사진은 기록의 앨범에 있어요. 폴더를 바꿔도 이미 받은 파일은 옮기지 않아요.")
                .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            HStack {
                Button("폴더 열기", action: open)
                Button("다른 폴더 고르기", action: choose)
                if folder.picked != nil || folder.missing { Button("기본 폴더로 되돌리기") { problem = ""; folder.reset() } }
            }
        }.onAppear { folder.refresh() }
    }
    private func choose() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false; panel.canChooseDirectories = true; panel.canCreateDirectories = true
        panel.directoryURL = folder.url.deletingLastPathComponent()
        panel.message = "Galaxy에서 받은 파일을 저장할 폴더를 골라 주세요. 새 폴더를 만들어도 돼요."
        panel.prompt = "이 폴더에 저장"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        problem = folder.pick(url) ? "" : "이 폴더에는 저장할 수 없어요. 다른 폴더를 골라 주세요."
    }
}

/// Files go to the phone only when the user drops or picks them here.
private struct FileSendCard: View {
    @ObservedObject var sender: FileSender
    let connected: Bool
    let pick: () -> Void
    var body: some View {
        BridgeCard {
            HStack {
                Text("파일 보내기").font(.headline)
                Spacer()
                Text("하나에 1GB까지 · 한 번에 100개까지").font(.caption).foregroundStyle(.secondary)
            }
            HStack(spacing: 12) {
                switch sender.phase {
                case .idle, .sending: Button(action: pick) { Label("파일 고르기", systemImage: "doc.badge.plus") }.disabled(!connected)
                case .paused:
                    Button("이어서 보내기", action: sender.resume).buttonStyle(.borderedProminent).disabled(!connected)
                    Button("그만두기", action: sender.dismiss)
                }
                if sender.phase == .sending { Button("멈추기", action: sender.stop) }
            }.controlSize(.large)
            if sender.phase == .sending { ProgressView(value: sender.progress) }
            Text(sender.message.isEmpty ? "파일을 이 창에 끌어다 놓아도 돼요. Finder에서는 파일을 오른쪽 클릭하고 ‘Galaxy로 보내기’를 고르세요. ‘서비스’ 안에 있을 수도 있어요." : sender.message)
                .font(.caption).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true).monospacedDigit()
        }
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
    @State private var manualCode = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @AppStorage("ClipboardBridge.peerAlias") private var peerAlias = "내 Galaxy"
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
            ZStack {
                switch page {
                case 0: scrolling { sharingPage }.transition(pageTransition)
                case 1: HistoryView(ble: ble, history: ble.history, imageWindow: model.historyImages).transition(pageTransition)
                default: scrolling { settingsPage }.transition(pageTransition)
                }
            }.frame(maxWidth: .infinity, maxHeight: .infinity).clipped()
                .animation(reduceMotion ? nil : .smooth(duration: 0.28), value: page)
        }
        .frame(minWidth: 600, minHeight: 640)
        .background(BridgeStyle.canvas).foregroundStyle(BridgeStyle.ink)
        .tint(BridgeStyle.mint).preferredColorScheme(.light)
        .overlay {
            if model.dropTargeted {
                RoundedRectangle(cornerRadius: 14).strokeBorder(BridgeStyle.mint, style: StrokeStyle(lineWidth: 3, dash: [10, 6]))
                    .background(BridgeStyle.wash.opacity(0.85), in: RoundedRectangle(cornerRadius: 14))
                    .overlay { Label("여기에 놓으면 Galaxy로 보내요", systemImage: "arrow.down.doc").font(.title2.bold()).foregroundStyle(BridgeStyle.mint) }
                    .padding(10).allowsHitTesting(false)
            }
        }
        .task { ble.loadPairing(); model.refreshLoginStatus() }
        .onChange(of: model.fileRequests) { _, _ in page = 0 }
        .onChange(of: page) { _, _ in revealCode = false; ble.cancelQRPairing() }
        .onChange(of: ble.pairedByQR) { _, _ in
            code = ""; revealCode = false; editPairing = false; manualCode = false; saveFailed = false; page = 0
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in model.refreshLoginStatus() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in revealCode = false }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didResignKeyNotification)) { note in
            if (note.object as? NSWindow)?.identifier?.rawValue == "ClipboardBridge.settings" { revealCode = false }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { note in
            if (note.object as? NSWindow)?.identifier?.rawValue == "ClipboardBridge.settings" {
                code = ""; revealCode = false; editPairing = false; manualCode = false; saveFailed = false
                ble.cancelQRPairing()
            }
        }
        .alert("Mac의 연결 코드를 삭제할까요?", isPresented: $confirmForget) {
            Button("취소", role: .cancel) { }
            Button("삭제", role: .destructive) { ble.forgetPairing(); code = ""; revealCode = false }
        } message: { Text("Galaxy와 연결이 끊겨요. 다시 연결하려면 QR을 새로 스캔해야 해요.") }
    }

    /// The outgoing page only fades; the new one settles in from just below, so the two never compete.
    private var pageTransition: AnyTransition {
        .asymmetric(insertion: .opacity.combined(with: .offset(y: 10)), removal: .opacity)
    }
    private func scrolling<Page: View>(@ViewBuilder _ content: () -> Page) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) { content() }
                .padding(28).frame(maxWidth: 800).frame(maxWidth: .infinity)
        }
    }

    @ViewBuilder private var sharingPage: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label(ble.lanReady ? "고속 연결됨" : (ble.canShare ? "블루투스로 연결됨" : "연결 대기"),
                      systemImage: ble.canShare ? "checkmark.shield.fill" : "antenna.radiowaves.left.and.right")
                    .font(.caption.bold()).foregroundStyle(BridgeStyle.mint)
                Spacer()
                Text(peerAlias).font(.caption).foregroundStyle(.secondary)
            }
            Text(ble.canShare ? "복사하고, 바로 붙여넣으세요." : ble.hasPairing ? "기기를 가까이 두세요." : "QR 한 번이면 연결돼요.")
                .font(.system(size: 27, weight: .bold)).fixedSize(horizontal: false, vertical: true)
            Text(ble.lanReady ? (ble.autoForwardEnabled ? "복사하면 Galaxy로 바로 보내요." : "자동 보내기를 켜거나 ‘클립보드 보내기’를 눌러 주세요.") : ble.canShare ? "지금은 텍스트만 보낼 수 있어요. Galaxy와 같은 네트워크에 연결하면 이미지도 보낼 수 있어요." : ble.pairingQR != nil ? "QR을 스캔하면 자동으로 연결돼요." : ble.status)
                .font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
            if ble.hasPairing && !ble.active {
                Button("연결 시작", action: ble.startScan).buttonStyle(.borderedProminent).controlSize(.large)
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
                            Text("연결할 때 내 Galaxy가 맞는지 확인해요.").font(.caption).foregroundStyle(.secondary)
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
            Toggle("복사하면 자동으로 보내기", isOn: Binding(get: { ble.autoForwardEnabled }, set: ble.setAutoForward)).toggleStyle(.switch)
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
        FileSendCard(sender: ble.fileSender, connected: ble.lanReady, pick: model.pickFiles)
        Text("창을 닫아도 계속 주고받을 수 있어요. Galaxy 앱 설정에서 ‘항상 연결 유지’를 켜 두면 더 편해요.")
            .font(.caption).foregroundStyle(.secondary).padding(.horizontal, 4)
    }

    @ViewBuilder private var settingsPage: some View {
        BridgeCard {
            Text("자동으로, 편하게").font(.headline)
            Toggle("Mac을 켜면 자동으로 실행", isOn: Binding(get: { model.launchAtLogin }, set: model.setLaunchAtLogin)).disabled(model.loginBusy)
            Toggle("Galaxy와 자동으로 연결", isOn: Binding(get: { ble.autoConnectionEnabled }, set: ble.setAutoConnection))
            Toggle("받은 내용 자동 복사", isOn: Binding(get: { ble.automaticReceive }, set: ble.setAutomaticReceive))
            Text(model.loginStatus).font(.caption).foregroundStyle(.secondary)
            if model.loginNeedsApproval { Button("시스템 설정에서 허용하기", action: model.openLoginSettings) }
        }.toggleStyle(.switch)
        BridgeCard {
            Text("연결된 기기").font(.headline)
            TextField("Galaxy 이름", text: $peerAlias).textFieldStyle(.roundedBorder)
                .onChange(of: peerAlias) { _, value in if value.count > 40 { peerAlias = String(value.prefix(40)) } }
            Text(ble.lanReady ? "고속 연결됐어요. 텍스트와 이미지를 보낼 수 있어요." : ble.status).font(.callout).textSelection(.enabled)
            HStack {
                Button("다시 연결", action: ble.retryNow).disabled(!ble.hasPairing)
                Button("연결 끄기") { ble.stop() }.disabled(!ble.active)
            }
        }
        ReceivedFolderCard(folder: ble.receivedFolder, open: model.openReceivedFolder)
        if !ble.hasPairing || editPairing { pairingEditor }
        else {
            BridgeCard {
                Label("연결 정보가 이 Mac에 안전하게 저장돼 있어요.", systemImage: "lock.shield").font(.headline)
                Text("QR을 보여 주는 동안 지금 연결은 잠시 멈춰요. 취소하면 원래대로 돌아와요.").font(.caption).foregroundStyle(.secondary)
                HStack {
                    Button("다른 Galaxy와 QR로 연결") { code = ""; saveFailed = false; editPairing = true; ble.beginQRPairing() }
                    Button("연결 코드 삭제", role: .destructive) { confirmForget = true }.disabled(ble.active)
                }
            }
        }
        BridgeCard {
            DisclosureGroup("캡처와 이미지 공유") {
                Text("⌃⇧⌘4로 캡처하면 클립보드에 복사돼서 Galaxy로 바로 보낼 수 있어요. ⌘⇧4로 쓰고 싶다면 시스템 설정 → 키보드 → 키보드 단축키 → 스크린샷에서 바꿔 주세요. 원래 ⌘⇧4를 쓰던 항목은 꺼야 해요.").font(.callout).padding(.top, 8)
                Text("이미지는 Galaxy와 같은 네트워크에 있을 때 한 장씩 보낼 수 있어요. 큰 이미지는 자동으로 줄여서 보내요.").font(.caption).foregroundStyle(.secondary)
            }
            DisclosureGroup("연결 진단") {
                VStack(alignment: .leading, spacing: 8) {
                    Text(ble.status); Text(ble.lanStatus); Text(ble.autoForwardStatus)
                    Text(ble.transportStatus); Text(ble.lanDiagnostic)
                    Text("보냄 \(ble.sent) · 전달 확인 \(ble.delivered) · 받음 \(ble.received)")
                    if !ble.lastConnectionFailure.isEmpty { Text(ble.lastConnectionFailure) }
                    HStack {
                        Button("고속 연결 다시 시도", action: ble.retryLAN).disabled(!ble.active || !ble.hasPairing)
                        Button("전송 속도 재기", action: ble.runLANBenchmark).disabled(!ble.lanReady || ble.waiting)
                    }
                    if !ble.benchmarkResult.isEmpty { Text(ble.benchmarkResult) }
                }.font(.caption).padding(.top, 8).textSelection(.enabled)
            }
        }
    }

    private var pairingEditor: some View {
        BridgeCard {
            if let payload = ble.pairingQR {
                HStack(alignment: .center, spacing: 24) {
                    PairingQRImage(payload: payload).frame(width: 208, height: 208)
                    VStack(alignment: .leading, spacing: 12) {
                        Text("휴대폰으로 스캔해 주세요").font(.title3.bold())
                        Text("Galaxy에서 ClipboardBridge를 열고 ‘QR로 연결하기’를 눌러 주세요. 다른 Mac과 연결한 적이 있다면 설정의 ‘다른 Mac과 QR로 연결’을 누르면 돼요.")
                            .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                        if ble.radioNotice.isEmpty {
                            HStack(spacing: 8) { ProgressView().controlSize(.small); Text("스캔을 기다리는 중").font(.callout) }
                        } else {
                            Label(ble.radioNotice, systemImage: "exclamationmark.triangle").font(.callout).foregroundStyle(.red)
                        }
                        Text("3분 동안 쓸 수 있어요. 이 QR은 다른 사람에게 보여 주지 마세요.").font(.caption).foregroundStyle(.secondary)
                        Button("취소") { ble.cancelQRPairing(); editPairing = false }
                    }
                }.transition(.opacity)
            } else {
                Label(ble.hasPairing ? "다른 Galaxy와 연결" : "처음 한 번, Galaxy와 연결", systemImage: "qrcode").font(.headline)
                Text("휴대폰으로 QR을 스캔하면 바로 연결돼요.").font(.callout).foregroundStyle(.secondary)
                HStack {
                    Button(action: ble.beginQRPairing) { Label("QR 코드 보기", systemImage: "qrcode") }
                        .buttonStyle(.borderedProminent).controlSize(.large)
                    if ble.hasPairing { Button("취소") { editPairing = false; code = ""; revealCode = false; saveFailed = false }.controlSize(.large) }
                }
                DisclosureGroup("QR을 쓸 수 없나요?", isExpanded: $manualCode) { manualEditor.padding(.top, 10) }.font(.callout)
            }
        }.animation(reduceMotion ? nil : .smooth(duration: 0.25), value: ble.pairingQR)
    }
    private var manualEditor: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Galaxy 앱의 설정 → Mac 연결 → ‘QR을 쓸 수 없나요?’에서 코드를 만든 뒤, 표시된 32자리 코드를 여기에 입력해 주세요.").foregroundStyle(.secondary)
            HStack {
                Group {
                    if revealCode { TextField("32자리 연결 코드", text: $code) }
                    else { SecureField("32자리 연결 코드", text: $code) }
                }.textFieldStyle(.roundedBorder).font(.system(.body, design: .monospaced)).onSubmit(savePairing)
                Button { revealCode.toggle() } label: { Image(systemName: revealCode ? "eye.slash" : "eye") }
                    .accessibilityLabel(revealCode ? "코드 숨기기" : "코드 보기").help(revealCode ? "코드 숨기기" : "코드 보기")
            }
            HStack(alignment: .top) {
                Text(input.message).foregroundStyle(input.invalidPosition != nil || input.count > 32 ? Color.red : Color.secondary)
                Spacer()
                Text("\(input.count)/32").monospacedDigit()
            }.font(.caption)
            Button("연결 코드 저장", action: savePairing).disabled(!input.isValid)
            if saveFailed { Text(ble.status).font(.caption).foregroundStyle(.red).textSelection(.enabled) }
        }
    }
    private func savePairing() {
        guard input.isValid else { return }
        if ble.savePairing(code) { code = ""; revealCode = false; editPairing = false; manualCode = false; saveFailed = false; page = 0; ble.setAutoConnection(true) }
        else { saveFailed = true }
    }
}

#Preview { let model = BridgeAppModel(); ContentView(model: model, ble: model.ble) }
