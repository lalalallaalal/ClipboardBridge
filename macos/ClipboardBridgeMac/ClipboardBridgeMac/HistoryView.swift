import SwiftUI
import AppKit
import UniformTypeIdentifiers

struct HistoryView: View {
    @ObservedObject var ble: BLECentralManager
    @ObservedObject var history: HistoryStore
    let imageWindow: HistoryImageWindow
    @State private var confirmClear = false
    private var days: [Date] {
        Set(history.entries.map { Calendar.current.startOfDay(for: $0.date) }).sorted(by: >)
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("공유 기록").font(.title2)
                Spacer()
                Button("새로고침", action: history.refresh)
                Button("전체 삭제", role: .destructive) { confirmClear = true }
            }
            DisclosureGroup("기록 설정") {
                Toggle("공유 기록 보관", isOn: Binding(get: { history.enabled }, set: history.setEnabled))
                Text("최근 7일, 100개까지(전체 128MB) 보관해요. 이 앱으로 주고받은 내용만 이 Mac에 암호화해서 저장해요.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Text(history.status).font(.caption).foregroundStyle(.secondary)
            Text(ble.delivery).font(.caption).foregroundStyle(.secondary)
            if history.entries.isEmpty {
                Spacer()
                VStack(spacing: 12) {
                    Image(systemName: "clock.arrow.circlepath").font(.system(size: 36)).foregroundStyle(BridgeStyle.mint)
                    Text("아직 기록이 없어요.").font(.headline)
                    Text("Galaxy와 주고받은 텍스트와 이미지가 여기에 쌓여요.").foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        ForEach(days, id: \.self) { day in
                            Text(dayLabel(day)).font(.headline).padding(.top, 8)
                            ForEach(history.entries.filter { Calendar.current.isDate($0.date, inSameDayAs: day) }) { row in
                                BridgeCard {
                                    VStack(alignment: .leading, spacing: 8) {
                                        HStack {
                                            Text(row.date, style: .time).monospacedDigit()
                                            Text(row.direction == .toPhone ? "Mac → Galaxy" : "Galaxy → Mac")
                                            Spacer()
                                            Text(row.kind == .image ? "이미지 · \(sizeText(row.bytes))" : "텍스트 · \(sizeText(row.bytes))")
                                        }.font(.caption).foregroundStyle(.secondary)
                                        if row.kind == .image {
                                            if let data = row.thumbnail, let image = HistoryThumbnails.image(for: row.id, data: data) {
                                                Button { imageWindow.show(row.id, from: history) } label: {
                                                    Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: 192, maxHeight: 140)
                                                }
                                                .buttonStyle(.plain)
                                                .help("이미지 크게 보기")
                                                .accessibilityLabel("이미지 크게 보기")
                                            } else {
                                                Button("이미지 크게 보기") { imageWindow.show(row.id, from: history) }
                                            }
                                        } else {
                                            Text(row.preview).lineLimit(3).textSelection(.enabled)
                                        }
                                        HStack {
                                            Button("복사") { ble.copyHistory(row.id) }
                                            if row.kind == .image {
                                                Button("저장") { HistoryImageExport.run(row.id, from: history) }
                                                    .help("이미지를 파일로 저장")
                                            }
                                            Button("다시 보내기") { ble.resendHistory(row.id) }
                                                .disabled(ble.waiting || (row.kind == .image ? !ble.lanReady : !ble.canShare))
                                            Spacer()
                                            Button("삭제", role: .destructive) { history.delete(row.id) }
                                        }
                                    }.frame(maxWidth: .infinity, alignment: .leading)
                                }
                            }
                        }
                    }
                }
            }
        }.padding(24)
        .onAppear { history.start(); history.refresh() }
        .alert("이 Mac의 공유 기록을 모두 삭제할까요?", isPresented: $confirmClear) {
            Button("취소", role: .cancel) { }
            Button("전체 삭제", role: .destructive, action: history.clear)
        } message: { Text("삭제하면 되돌릴 수 없어요. Galaxy에 있는 기록은 그대로 남아요.") }
    }
    private func dayLabel(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return "오늘" }
        if Calendar.current.isDateInYesterday(day) { return "어제" }
        return day.formatted(date: .abbreviated, time: .omitted)
    }
}

/// Decoded thumbnails by record. The list is redrawn whenever sharing state changes; a record's thumbnail never does.
@MainActor
enum HistoryThumbnails {
    private static let cache: NSCache<NSUUID, NSImage> = {
        let cache = NSCache<NSUUID, NSImage>()
        cache.countLimit = 128 // History keeps at most 100 records.
        return cache
    }()
    static func image(for id: UUID, data: Data) -> NSImage? {
        if let cached = cache.object(forKey: id as NSUUID) { return cached }
        guard let image = NSImage(data: data) else { return nil }
        cache.setObject(image, forKey: id as NSUUID)
        return image
    }
}

/// Saves one archived image where the user chooses. Only that explicit choice becomes writable in the sandbox.
@MainActor
enum HistoryImageExport {
    static func run(_ id: UUID, from history: HistoryStore, done: @escaping (Bool) -> Void = { _ in }) {
        let panel = NSSavePanel()
        panel.title = "이미지 저장"
        let entry = history.entries.first(where: { $0.id == id })
        let format = entry?.imageFormat ?? .png // Saved exactly as shared.
        panel.allowedContentTypes = [format == .jpeg ? .jpeg : .png]
        panel.canCreateDirectories = true
        panel.nameFieldStringValue = HistorySummary.exportFileName(for: entry?.date ?? Date(), format: format)
        func finish(_ response: NSApplication.ModalResponse) {
            guard response == .OK, let url = panel.url else { return }
            Task { done(await history.exportImage(id, to: url)) }
        }
        if let window = NSApp.keyWindow { panel.beginSheetModal(for: window) { finish($0) } }
        else { panel.begin { finish($0) } }
    }
}

@MainActor
final class HistoryImageWindow: NSObject, NSWindowDelegate {
    private var window: NSWindow?
    private var displayedID: UUID?

    func show(_ id: UUID, from history: HistoryStore) {
        let viewer: NSWindow
        if let window {
            viewer = window
        } else {
            let available = NSApp.keyWindow?.screen?.visibleFrame.size ?? CGSize(width: 900, height: 700)
            let size = CGSize(width: min(760, available.width * 0.9), height: min(540, available.height * 0.9))
            viewer = NSWindow(contentRect: CGRect(origin: .zero, size: size),
                              styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
            viewer.title = "공유 이미지"
            viewer.identifier = NSUserInterfaceItemIdentifier("ClipboardBridge.historyImage")
            viewer.isReleasedWhenClosed = false
            viewer.collectionBehavior.insert(.fullScreenPrimary)
            viewer.delegate = self
            viewer.center()
            window = viewer
        }
        if displayedID != id {
            displayedID = id
            viewer.contentViewController = NSHostingController(rootView: HistoryImagePreview(
                history: history, id: id,
                close: { [weak viewer] in viewer?.performClose(nil) }
            ))
        }
        viewer.makeKeyAndOrderFront(nil)
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
        displayedID = nil
    }
}

private struct HistoryImagePreview: View {
    let history: HistoryStore
    let id: UUID
    let close: () -> Void
    @State private var image: CGImage?
    @State private var failed = false
    @State private var zoom = 1.0
    @State private var quarterTurns = 0
    @State private var saveNote: String?
    // Relative to the image size, so the focused area survives window resizing.
    @State private var pan = CGSize.zero
    @GestureState private var drag = CGSize.zero

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                if image != nil {
                    Slider(value: $zoom, in: 1...4) { Text("확대 배율") }
                        .labelsHidden()
                        .frame(maxWidth: 160)
                    Text("\(zoom.formatted(.number.precision(.fractionLength(1))))×")
                        .monospacedDigit()
                        .accessibilityHidden(true)
                    Button("90도 회전", systemImage: "rotate.right") {
                        quarterTurns = (quarterTurns + 1) % 4
                        pan = CGSize(width: -pan.height, height: pan.width)
                    }
                    Button("저장", systemImage: "square.and.arrow.down") {
                        HistoryImageExport.run(id, from: history) { saved in
                            saveNote = saved ? "저장했어요." : "저장하지 못했어요."
                        }
                    }
                    .help("이미지를 파일로 저장")
                    if let saveNote { Text(saveNote).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer()
                Button("닫기", action: close).keyboardShortcut(.cancelAction)
            }
            .padding(12)
            GeometryReader { geometry in
                if let image {
                    photo(image, in: geometry.size)
                } else {
                    Group {
                        if failed { Text("이미지를 열 수 없어요. 보관 기간이 지났거나 삭제됐을 수 있어요.") }
                        else { ProgressView("이미지를 여는 중…") }
                    }
                    .foregroundStyle(.white)
                    .padding()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .background(.black)
        }
        .frame(minWidth: 480, minHeight: 320)
        .onChange(of: zoom) { _, value in
            if value == 1 { pan = .zero }
        }
        .task(id: id) {
            do {
                let loaded = try await history.previewImage(id)
                if !Task.isCancelled { image = loaded }
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
    }

    private func photo(_ image: CGImage, in viewport: CGSize) -> some View {
        let sideways = !quarterTurns.isMultiple(of: 2)
        let pixels = CGSize(width: sideways ? image.height : image.width, height: sideways ? image.width : image.height)
        let fit = min(viewport.width / pixels.width, viewport.height / pixels.height)
        let fitted = CGSize(width: pixels.width * fit, height: pixels.height * fit)
        let size = CGSize(width: fitted.width * zoom, height: fitted.height * zoom)
        let center = currentOffset(image: size, viewport: viewport)
        let position = boundedOffset(CGSize(width: center.width + drag.width, height: center.height + drag.height),
                                     image: size, viewport: viewport)
        return Image(image, scale: 1, label: Text("공유 이미지"))
            .resizable()
            .frame(width: sideways ? size.height : size.width, height: sideways ? size.width : size.height)
            .rotationEffect(.degrees(Double(quarterTurns) * 90))
            .offset(position)
            .frame(width: viewport.width, height: viewport.height)
            .clipped()
            .background(PhotoZoomInput { factor, anchor in
                zoom(by: factor, around: anchor, fitted: fitted, viewport: viewport)
            })
            .contentShape(Rectangle())
            .gesture(DragGesture()
                .updating($drag) { value, translation, _ in translation = value.translation }
                .onEnded { value in
                    setOffset(CGSize(width: center.width + value.translation.width,
                                     height: center.height + value.translation.height),
                              image: size, viewport: viewport)
                }, isEnabled: zoom > 1)
    }

    private func zoom(by factor: CGFloat, around anchor: CGPoint, fitted: CGSize, viewport: CGSize) {
        let next = min(max(zoom * factor, 1), 4)
        guard next != zoom else { return }
        let current = CGSize(width: fitted.width * zoom, height: fitted.height * zoom)
        let center = currentOffset(image: current, viewport: viewport)
        let ratio = next / zoom
        // Preserve the point in the photo under the pointer until it reaches a viewport edge.
        let target = CGSize(width: center.width * ratio + (anchor.x - viewport.width / 2) * (1 - ratio),
                            height: center.height * ratio + (anchor.y - viewport.height / 2) * (1 - ratio))
        zoom = next
        setOffset(target, image: CGSize(width: fitted.width * next, height: fitted.height * next), viewport: viewport)
    }

    private func currentOffset(image: CGSize, viewport: CGSize) -> CGSize {
        boundedOffset(CGSize(width: pan.width * image.width, height: pan.height * image.height),
                      image: image, viewport: viewport)
    }

    private func setOffset(_ offset: CGSize, image: CGSize, viewport: CGSize) {
        guard image.width > 0, image.height > 0 else { return }
        let bounded = boundedOffset(offset, image: image, viewport: viewport)
        pan = CGSize(width: bounded.width / image.width, height: bounded.height / image.height)
    }

    private func boundedOffset(_ offset: CGSize, image: CGSize, viewport: CGSize) -> CGSize {
        let maxX = max(0, (image.width - viewport.width) / 2)
        let maxY = max(0, (image.height - viewport.height) / 2)
        return CGSize(width: min(max(offset.width, -maxX), maxX),
                      height: min(max(offset.height, -maxY), maxY))
    }
}

/// Passes native pinch and wheel events to the canvas without taking mouse drags away from SwiftUI.
private struct PhotoZoomInput: NSViewRepresentable {
    let onZoom: (CGFloat, CGPoint) -> Void

    func makeNSView(context: Context) -> InputView { InputView() }
    func updateNSView(_ view: InputView, context: Context) { view.onZoom = onZoom }
    static func dismantleNSView(_ view: InputView, coordinator: ()) { view.stopMonitoring() }

    final class InputView: NSView {
        var onZoom: ((CGFloat, CGPoint) -> Void)?
        private var monitor: Any?
        override var isFlipped: Bool { true }
        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            stopMonitoring()
            guard window != nil else { return }
            monitor = NSEvent.addLocalMonitorForEvents(matching: [.scrollWheel, .magnify]) { [weak self] event in
                self?.handleZoom(event) == true ? nil : event
            }
        }

        func stopMonitoring() {
            if let monitor { NSEvent.removeMonitor(monitor) }
            monitor = nil
        }

        private func handleZoom(_ event: NSEvent) -> Bool {
            guard let window, window.isKeyWindow, event.window === window, let onZoom else { return false }
            let location = convert(event.locationInWindow, from: nil)
            guard bounds.contains(location) else { return false }
            if event.type == .magnify {
                if event.magnification != 0 { onZoom(max(0.1, 1 + event.magnification), location) }
            } else if event.scrollingDeltaY != 0 && event.momentumPhase.isEmpty {
                let sensitivity = event.hasPreciseScrollingDeltas ? 0.012 : 0.15
                let delta = min(max(event.scrollingDeltaY * sensitivity, -1), 1)
                onZoom(exp(delta), location)
            }
            return true
        }
    }
}
