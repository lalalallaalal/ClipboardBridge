import SwiftUI
import AppKit
import Combine
import UniformTypeIdentifiers

struct HistoryView: View {
    @ObservedObject var ble: BLECentralManager
    @ObservedObject var history: HistoryStore
    let imageWindow: HistoryImageWindow
    @State private var confirmClear = false
    @State private var selection: Set<UUID> = []
    @State private var deleting: [UUID] = []
    @AppStorage("ClipboardBridge.historyAlbum") private var showsAlbum = false
    private var images: [HistorySummary] { history.entries.filter { $0.kind == .image } }
    private var days: [Date] {
        Set(history.entries.map { Calendar.current.startOfDay(for: $0.date) }).sorted(by: >)
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("공유 기록").font(.title2)
                Picker("보기", selection: $showsAlbum) {
                    Text("목록").tag(false); Text("앨범").tag(true)
                }.pickerStyle(.segmented).labelsHidden().fixedSize()
                Spacer()
                Button("새로고침", action: history.refresh)
                Button("전체 삭제", role: .destructive) { confirmClear = true }
            }
            DisclosureGroup("기록 설정") {
                Toggle("공유 기록 보관", isOn: Binding(get: { history.enabled }, set: history.setEnabled))
                Text("최근 7일, 100개까지(전체 128MB) 보관해요. 이 앱으로 주고받은 내용만 이 Mac에 암호화해서 저장해요. 파일은 이름과 크기만 남기고, 받은 파일은 설정에서 정한 폴더에 있어요.")
                    .font(.caption).foregroundStyle(.secondary)
            }
            Text(history.status).font(.caption).foregroundStyle(.secondary)
            Text(ble.delivery).font(.caption).foregroundStyle(.secondary)
            if history.entries.isEmpty {
                Spacer()
                VStack(spacing: 12) {
                    Image(systemName: "clock.arrow.circlepath").font(.system(size: 36)).foregroundStyle(BridgeStyle.mint)
                    Text("아직 기록이 없어요.").font(.headline)
                    Text("Galaxy와 주고받은 내용이 여기에 쌓여요.").foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity)
                Spacer()
            } else if showsAlbum {
                album
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 12) {
                        ForEach(days, id: \.self) { day in
                            Text(HistoryAlbum.dayLabel(day)).font(.headline).padding(.top, 8)
                            ForEach(history.entries.filter { Calendar.current.isDate($0.date, inSameDayAs: day) }) { row in
                                BridgeCard {
                                    VStack(alignment: .leading, spacing: 8) {
                                        HStack {
                                            Text(row.date, style: .time).monospacedDigit()
                                            Text(row.direction == .toPhone ? "Mac → Galaxy" : "Galaxy → Mac")
                                            Spacer()
                                            Text((row.kind == .image ? "이미지" : row.kind == .file ? "파일" : "텍스트") + " · \(sizeText(row.bytes))")
                                        }.font(.caption).foregroundStyle(.secondary)
                                        if row.kind == .image {
                                            if let data = row.thumbnail, let image = HistoryThumbnails.image(for: row.id, data: data) {
                                                Button { view(images.map(\.id), startingAt: row.id) } label: {
                                                    Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: 192, maxHeight: 140)
                                                }
                                                .buttonStyle(.plain)
                                                .overlay(PhotoDragSource(image: image, file: { history.files(for: [row.id]).first },
                                                                         ended: { history.dragEnded([row.id], dropped: $0) },
                                                                         clicked: { view(images.map(\.id), startingAt: row.id) }))
                                                .help("누르면 크게 보고, 끌어다 놓으면 다른 앱에 넣거나 저장해요")
                                                .accessibilityLabel("이미지 크게 보기")
                                            } else {
                                                Button("이미지 크게 보기") { view(images.map(\.id), startingAt: row.id) }
                                            }
                                        } else {
                                            Text(row.preview).lineLimit(3).textSelection(.enabled)
                                        }
                                        HStack {
                                            // Of a file sent from this Mac only the name is known, not where it was.
                                            let sentFile = row.kind == .file && row.direction == .toPhone
                                            if !sentFile { Button("복사") { ble.copyHistory(row.id) } }
                                            if row.kind == .image {
                                                Button("저장") { HistoryImageExport.run(row.id, from: history) }
                                                    .help("이미지를 파일로 저장")
                                            }
                                            if sentFile {
                                                Text("Galaxy의 다운로드 › ClipboardBridge에 있어요.").font(.caption).foregroundStyle(.secondary)
                                            } else if row.kind == .file {
                                                Button("Finder에서 보기") { ble.revealHistoryFile(row) }
                                            } else {
                                                Button("다시 보내기") { ble.resendHistory(row.id) }
                                                    .disabled(ble.waiting || (row.kind == .image ? !ble.lanReady : !ble.canShare))
                                            }
                                            Spacer()
                                            Button("삭제", role: .destructive) { history.delete(row.id) }
                                                .help(row.kind == .file ? "기록만 지워요. 파일은 그대로 있어요" : "")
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
    @ViewBuilder private var album: some View {
        if images.isEmpty {
            Text("아직 주고받은 이미지가 없어요.").foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            // Records can expire or be deleted while selected.
            let chosen = images.map(\.id).filter(selection.contains)
            HStack {
                Text(chosen.isEmpty ? "빈 곳에서 드래그하면 여러 장을 선택할 수 있어요." : "\(chosen.count)장 선택함 · 다른 앱이나 폴더로 끌어다 놓으세요.")
                    .font(.caption).foregroundStyle(.secondary)
                Spacer()
                Group {
                    Button("크게 보기") { view(chosen.count > 1 ? chosen : images.map(\.id), startingAt: chosen[0]) }
                    Button("복사") { ble.copyHistoryImages(chosen) }.help("⌘C로도 복사할 수 있어요")
                    Button("저장") { HistoryImageExport.run(chosen, from: history) }.help("선택한 이미지를 파일로 저장")
                    Button("삭제", role: .destructive) { delete(chosen) }.help("선택한 이미지만 이 Mac의 기록에서 삭제 (⌘⌫)")
                }.disabled(chosen.isEmpty)
            }
            .alert("선택한 이미지 \(deleting.count)장을 삭제할까요?", isPresented: Binding(get: { !deleting.isEmpty }, set: { if !$0 { deleting = [] } }), presenting: deleting) { ids in
                Button("취소", role: .cancel) { }
                Button("\(ids.count)장 삭제", role: .destructive) { history.delete(ids) }
            } message: { _ in Text("삭제하면 되돌릴 수 없어요. Galaxy에 있는 사진과 기록은 그대로 남아요.") }
            HistoryAlbum(history: history, images: images, selection: $selection,
                         open: { view($0, startingAt: $1) }, copy: ble.copyHistoryImages, delete: delete)
                .background(.white, in: RoundedRectangle(cornerRadius: 16))
                .clipShape(RoundedRectangle(cornerRadius: 16))
        }
    }
    /// One image goes at once, as in the list. Several are easy to select by accident, so they are confirmed first.
    private func delete(_ ids: [UUID]) {
        if ids.count > 1 { deleting = ids } else { history.delete(ids) }
    }
    private func view(_ ids: [UUID], startingAt id: UUID) {
        imageWindow.show(id, among: ids, from: history, copy: ble.copyHistory)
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

    /// Album pictures, decoded from the original because the stored thumbnail is too small for the grid.
    private static let sharpCache: NSCache<NSUUID, NSImage> = {
        let cache = NSCache<NSUUID, NSImage>()
        cache.countLimit = 128
        return cache
    }()
    static func sharp(_ id: UUID) -> NSImage? { sharpCache.object(forKey: id as NSUUID) }
    static func any(_ id: UUID) -> NSImage? { sharp(id) ?? cache.object(forKey: id as NSUUID) }
    static func loadSharp(_ id: UUID, from history: HistoryStore) async -> NSImage? {
        guard let decoded = try? await history.albumImage(id, maxEdge: 400) else { return nil }
        let image = NSImage(cgImage: decoded, size: NSSize(width: decoded.width, height: decoded.height))
        sharpCache.setObject(image, forKey: id as NSUUID)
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
    /// Several images go into one folder the user chooses.
    static func run(_ ids: [UUID], from history: HistoryStore) {
        guard ids.count > 1 else { if let id = ids.first { run(id, from: history) }; return }
        let panel = NSOpenPanel()
        panel.message = "이미지 \(ids.count)장을 저장할 폴더를 고르세요."
        panel.prompt = "여기에 저장"
        panel.canChooseFiles = false; panel.canChooseDirectories = true; panel.canCreateDirectories = true
        func finish(_ response: NSApplication.ModalResponse) {
            guard response == .OK, let folder = panel.url else { return }
            Task { await history.exportImages(ids, into: folder) }
        }
        if let window = NSApp.keyWindow { panel.beginSheetModal(for: window) { finish($0) } }
        else { panel.begin { finish($0) } }
    }
}

/// The images being browsed in the viewer window and the one on screen.
@MainActor
final class HistoryImageBrowser: ObservableObject {
    @Published private(set) var ids: [UUID] = []
    @Published private(set) var index = 0
    var current: UUID? { ids.indices.contains(index) ? ids[index] : nil }
    func open(_ id: UUID, among ids: [UUID]) {
        self.ids = ids.contains(id) ? ids : [id]
        index = self.ids.firstIndex(of: id) ?? 0
    }
    func canMove(_ step: Int) -> Bool { ids.indices.contains(index + step) }
    func move(_ step: Int) { if canMove(step) { index += step } }
}

@MainActor
final class HistoryImageWindow: NSObject, NSWindowDelegate {
    private var window: NSWindow?
    private let browser = HistoryImageBrowser()

    func show(_ id: UUID, among ids: [UUID], from history: HistoryStore, copy: @escaping (UUID) -> Void) {
        browser.open(id, among: ids)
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
            viewer.contentViewController = NSHostingController(rootView: HistoryImagePreview(
                history: history, browser: browser, copy: copy,
                close: { [weak viewer] in viewer?.performClose(nil) }
            ))
            viewer.setContentSize(size)
            viewer.center()
            window = viewer
        }
        viewer.makeKeyAndOrderFront(nil)
    }

    func windowWillClose(_ notification: Notification) {
        window = nil
    }
}

private struct HistoryImagePreview: View {
    let history: HistoryStore
    @ObservedObject var browser: HistoryImageBrowser
    let copy: (UUID) -> Void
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
                if browser.ids.count > 1 {
                    Button("이전 이미지", systemImage: "chevron.left") { browser.move(-1) }
                        .keyboardShortcut(.leftArrow, modifiers: []).disabled(!browser.canMove(-1)).labelStyle(.iconOnly).help("이전 이미지 (←)")
                    Text("\(browser.index + 1) / \(browser.ids.count)").monospacedDigit()
                        .accessibilityLabel("\(browser.ids.count)장 중 \(browser.index + 1)번째")
                    Button("다음 이미지", systemImage: "chevron.right") { browser.move(1) }
                        .keyboardShortcut(.rightArrow, modifiers: []).disabled(!browser.canMove(1)).labelStyle(.iconOnly).help("다음 이미지 (→)")
                    Divider().frame(height: 16)
                }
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
                    .labelStyle(.iconOnly).help("90도 회전")
                    Button("복사", systemImage: "doc.on.doc") {
                        // Read when pressed: SwiftUI may run a shortcut with the closure of an earlier picture.
                        if let id = browser.current { copy(id); saveNote = "복사했어요." }
                    }
                        .keyboardShortcut("c").help("이미지 복사 (⌘C)")
                    Button("저장", systemImage: "square.and.arrow.down") {
                        guard let id = browser.current else { return }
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
        .frame(minWidth: 620, minHeight: 320)
        .onChange(of: zoom) { _, value in
            if value == 1 { pan = .zero }
        }
        .task(id: browser.current) {
            guard let id = browser.current else { return }
            zoom = 1; quarterTurns = 0; pan = .zero; saveNote = nil
            // The previous picture stays until the next one is ready, so browsing does not flash.
            do {
                let loaded = try await history.previewImage(id)
                if !Task.isCancelled { image = loaded; failed = false }
            } catch {
                if !Task.isCancelled { image = nil; failed = true }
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
            .background(PhotoZoomInput(onZoom: { factor, anchor in
                zoom(by: factor, around: anchor, fitted: fitted, viewport: viewport)
            }, onSwipe: zoom > 1 ? nil : { browser.move($0) }))
            .contentShape(Rectangle())
            .gesture(DragGesture()
                .updating($drag) { value, translation, _ in translation = value.translation }
                .onEnded { value in
                    setOffset(CGSize(width: center.width + value.translation.width,
                                     height: center.height + value.translation.height),
                              image: size, viewport: viewport)
                }, isEnabled: zoom > 1)
            .overlay {
                // Zoomed in, dragging moves the picture instead.
                if zoom == 1 {
                    PhotoDragSource(image: browser.current.flatMap(HistoryThumbnails.any), file: { browser.current.flatMap { history.files(for: [$0]).first } },
                                    ended: { dropped in browser.current.map { history.dragEnded([$0], dropped: dropped) } })
                        .frame(width: fitted.width, height: fitted.height)
                        .accessibilityHidden(true)
                }
            }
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
    /// Called once per sideways two-finger swipe with -1 (previous) or 1 (next). Nil while zoomed in.
    let onSwipe: ((Int) -> Void)?

    func makeNSView(context: Context) -> InputView { InputView() }
    func updateNSView(_ view: InputView, context: Context) { view.onZoom = onZoom; view.onSwipe = onSwipe }
    static func dismantleNSView(_ view: InputView, coordinator: ()) { view.stopMonitoring() }

    final class InputView: NSView {
        var onZoom: ((CGFloat, CGPoint) -> Void)?
        var onSwipe: ((Int) -> Void)?
        private enum Gesture { case undecided, vertical, sideways, finished }
        private var gesture = Gesture.undecided
        private var travel: CGFloat = 0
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
            } else if isSideways(event) {
                travel += event.scrollingDeltaX
                if gesture == .sideways, abs(travel) > 40, let onSwipe { gesture = .finished; onSwipe(travel < 0 ? 1 : -1) }
            } else if event.scrollingDeltaY != 0 && event.momentumPhase.isEmpty {
                let sensitivity = event.hasPreciseScrollingDeltas ? 0.012 : 0.15
                let delta = min(max(event.scrollingDeltaY * sensitivity, -1), 1)
                onZoom(exp(delta), location)
            }
            return true
        }

        /// A trackpad gesture keeps the direction it started in, so a slanted swipe never also zooms.
        private func isSideways(_ event: NSEvent) -> Bool {
            guard event.hasPreciseScrollingDeltas, !(event.phase.isEmpty && event.momentumPhase.isEmpty) else { return false }
            if event.phase.contains(.began) || event.phase.contains(.mayBegin) { gesture = .undecided; travel = 0 }
            if gesture == .undecided, event.scrollingDeltaX != 0 || event.scrollingDeltaY != 0 {
                gesture = abs(event.scrollingDeltaX) > abs(event.scrollingDeltaY) ? .sideways : .vertical
            }
            return gesture == .sideways || gesture == .finished
        }
    }
}
