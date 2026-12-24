import SwiftUI
import AppKit

/// Shared images as a grid that behaves like Finder: drag over empty space to select several, ⌘-click and ⌘A,
/// double-click to open, ⌘C to copy, ⌘⌫ to delete, and drag the selection into a folder or straight into another app.
struct HistoryAlbum: NSViewRepresentable {
    let history: HistoryStore
    /// Images only, newest first.
    let images: [HistorySummary]
    @Binding var selection: Set<UUID>
    /// The images to browse and the one to start with.
    let open: ([UUID], UUID) -> Void
    let copy: ([UUID]) -> Void
    let delete: ([UUID]) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeNSView(context: Context) -> NSScrollView { context.coordinator.makeView() }
    func updateNSView(_ view: NSScrollView, context: Context) { context.coordinator.update(self) }

    static func dayLabel(_ day: Date) -> String {
        if Calendar.current.isDateInToday(day) { return "오늘" }
        if Calendar.current.isDateInYesterday(day) { return "어제" }
        return day.formatted(date: .abbreviated, time: .omitted)
    }

    @MainActor
    final class Coordinator: NSObject, NSCollectionViewDelegate {
        private var album: HistoryAlbum
        private let grid = AlbumCollectionView()
        private var source: NSCollectionViewDiffableDataSource<Date, UUID>?
        private var rows: [UUID: HistorySummary] = [:]
        private var order: [UUID] = []
        private var dragged: [UUID] = []

        init(_ album: HistoryAlbum) { self.album = album }

        func makeView() -> NSScrollView {
            grid.collectionViewLayout = Self.layout()
            grid.isSelectable = true
            grid.allowsMultipleSelection = true
            grid.backgroundColors = [.clear]
            grid.delegate = self
            grid.setDraggingSourceOperationMask(.copy, forLocal: false)
            grid.setDraggingSourceOperationMask([], forLocal: true)
            grid.register(AlbumItem.self, forItemWithIdentifier: AlbumItem.identifier)
            grid.register(AlbumHeader.self, forSupplementaryViewOfKind: NSCollectionView.elementKindSectionHeader,
                          withIdentifier: AlbumHeader.identifier)
            grid.setAccessibilityLabel("이미지 앨범")
            grid.onOpen = { [weak self] path in self?.open(path) }
            grid.onCopy = { [weak self] in
                guard let self, !self.selected.isEmpty else { return }
                self.album.copy(self.selected)
            }
            grid.onDelete = { [weak self] in
                guard let self, !self.selected.isEmpty else { return }
                self.album.delete(self.selected)
            }
            let source = NSCollectionViewDiffableDataSource<Date, UUID>(collectionView: grid) { [weak self] view, path, id in
                let item = view.makeItem(withIdentifier: AlbumItem.identifier, for: path)
                if let self, let row = self.rows[id] { (item as? AlbumItem)?.show(row, from: self.album.history) }
                return item
            }
            source.supplementaryViewProvider = { [weak source] view, kind, path in
                let header = view.makeSupplementaryView(ofKind: kind, withIdentifier: AlbumHeader.identifier, for: path) as? AlbumHeader
                if let days = source?.snapshot().sectionIdentifiers, days.indices.contains(path.section) {
                    header?.label.stringValue = HistoryAlbum.dayLabel(days[path.section])
                }
                return header
            }
            self.source = source
            let scroll = NSScrollView()
            scroll.documentView = grid
            scroll.hasVerticalScroller = true
            scroll.drawsBackground = false
            update(album)
            return scroll
        }

        func update(_ album: HistoryAlbum) {
            self.album = album
            let ids = album.images.map(\.id)
            if ids != order {
                order = ids
                rows = Dictionary(uniqueKeysWithValues: album.images.map { ($0.id, $0) })
                var snapshot = NSDiffableDataSourceSnapshot<Date, UUID>()
                for row in album.images {
                    let day = Calendar.current.startOfDay(for: row.date)
                    if snapshot.sectionIdentifiers.last != day { snapshot.appendSections([day]) }
                    snapshot.appendItems([row.id], toSection: day)
                }
                source?.apply(snapshot, animatingDifferences: false)
            }
            // A new photo shifts every position, so the selection is kept by record and put back.
            let paths = Set(album.selection.compactMap { source?.indexPath(for: $0) })
            if paths != grid.selectionIndexPaths { grid.selectionIndexPaths = paths }
        }

        /// In the order shown, whatever order they were clicked in.
        private var selected: [UUID] {
            grid.selectionIndexPaths.sorted().compactMap { source?.itemIdentifier(for: $0) }
        }
        private func open(_ path: IndexPath?) {
            let chosen = selected
            guard let id = path.flatMap({ source?.itemIdentifier(for: $0) }) ?? chosen.first else { return }
            album.open(chosen.count > 1 && chosen.contains(id) ? chosen : order, id)
        }

        func collectionView(_ view: NSCollectionView, didSelectItemsAt paths: Set<IndexPath>) { publishSelection() }
        func collectionView(_ view: NSCollectionView, didDeselectItemsAt paths: Set<IndexPath>) { publishSelection() }
        private func publishSelection() {
            let now = Set(selected)
            if now != album.selection { album.selection = now }
        }

        // MARK: Dragging out, as ordinary files.

        func collectionView(_ view: NSCollectionView, canDragItemsAt paths: Set<IndexPath>, with event: NSEvent) -> Bool {
            // Prepares all of them together; the calls below then find each one ready.
            !album.history.files(for: paths.compactMap { source?.itemIdentifier(for: $0) }).isEmpty
        }
        func collectionView(_ view: NSCollectionView, pasteboardWriterForItemAt path: IndexPath) -> NSPasteboardWriting? {
            source?.itemIdentifier(for: path).flatMap { album.history.files(for: [$0]).first } as NSURL?
        }
        func collectionView(_ view: NSCollectionView, draggingSession session: NSDraggingSession, willBeginAt point: NSPoint,
                            forItemsAt paths: Set<IndexPath>) {
            dragged = paths.compactMap { source?.itemIdentifier(for: $0) }
        }
        func collectionView(_ view: NSCollectionView, draggingSession session: NSDraggingSession, endedAt point: NSPoint,
                            dragOperation operation: NSDragOperation) {
            album.history.dragEnded(dragged, dropped: !operation.isEmpty)
            dragged = []
        }

        private static func layout() -> NSCollectionViewLayout {
            NSCollectionViewCompositionalLayout { _, environment in
                let gap = 16.0, width = environment.container.effectiveContentSize.width - gap * 2
                let columns = max(2, Int((width + gap) / (140 + gap)))
                let side = (width - gap * Double(columns - 1)) / Double(columns)
                let item = NSCollectionLayoutItem(layoutSize: .init(widthDimension: .fractionalWidth(1), heightDimension: .fractionalHeight(1)))
                let group = NSCollectionLayoutGroup.horizontal(layoutSize: .init(widthDimension: .fractionalWidth(1),
                    heightDimension: .absolute(side + AlbumCell.captionHeight)), subitem: item, count: columns)
                group.interItemSpacing = .fixed(gap)
                let section = NSCollectionLayoutSection(group: group)
                section.interGroupSpacing = gap
                section.contentInsets = .init(top: 6, leading: gap, bottom: gap, trailing: gap)
                section.boundarySupplementaryItems = [.init(layoutSize: .init(widthDimension: .fractionalWidth(1), heightDimension: .absolute(28)),
                    elementKind: NSCollectionView.elementKindSectionHeader, alignment: .top)]
                return section
            }
        }
    }
}

final class AlbumCollectionView: NSCollectionView {
    var onOpen: ((IndexPath?) -> Void)?
    var onCopy: (() -> Void)?
    var onDelete: (() -> Void)?

    /// The space beside a narrow photo counts as empty, so a selection rectangle can start there.
    override func indexPathForItem(at point: NSPoint) -> IndexPath? {
        guard let path = super.indexPathForItem(at: point) else { return nil }
        guard let cell = item(at: path)?.view as? AlbumCell else { return path }
        return cell.isPicture(at: cell.convert(point, from: self)) ? path : nil
    }
    override func mouseDown(with event: NSEvent) {
        super.mouseDown(with: event) // Returns after selecting or dragging has finished.
        if event.clickCount == 2, event.modifierFlags.isDisjoint(with: [.command, .shift]),
           let path = indexPathForItem(at: convert(event.locationInWindow, from: nil)) { onOpen?(path) }
    }
    override func keyDown(with event: NSEvent) {
        switch event.keyCode {
        case 36, 49, 76: onOpen?(nil) // Return, Space, Enter
        case 53: deselectAll(nil) // Escape
        default: super.keyDown(with: event)
        }
    }
    /// Key codes, so the shortcuts also work while a Korean keyboard is active.
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        guard window?.firstResponder === self,
              event.modifierFlags.intersection([.command, .shift, .option, .control]) == .command else { return super.performKeyEquivalent(with: event) }
        switch event.keyCode {
        case 8: onCopy?(); return true
        case 0: selectAll(nil); return true
        case 51: if !event.isARepeat { onDelete?() }; return true // Backspace
        default: return super.performKeyEquivalent(with: event)
        }
    }
    @objc func copy(_ sender: Any?) { onCopy?() }
}

private final class AlbumItem: NSCollectionViewItem {
    static let identifier = NSUserInterfaceItemIdentifier("AlbumItem")
    private var loading: Task<Void, Never>?
    private var cell: AlbumCell { view as! AlbumCell }

    override func loadView() { view = AlbumCell() }
    override var isSelected: Bool { didSet { refresh() } }
    override var highlightState: NSCollectionViewItem.HighlightState { didSet { refresh() } }
    private func refresh() {
        cell.marked = highlightState == .forSelection || (isSelected && highlightState != .forDeselection)
    }
    override func prepareForReuse() {
        super.prepareForReuse()
        loading?.cancel(); loading = nil
        cell.picture = nil
    }
    func show(_ row: HistorySummary, from history: HistoryStore) {
        let time = row.date.formatted(date: .omitted, time: .shortened)
        cell.caption.stringValue = time
        cell.toolTip = row.direction == .toPhone ? "Mac → Galaxy" : "Galaxy → Mac"
        cell.setAccessibilityLabel("이미지, \(time)")
        if let sharp = HistoryThumbnails.sharp(row.id) { cell.picture = sharp; return }
        cell.picture = row.thumbnail.flatMap { HistoryThumbnails.image(for: row.id, data: $0) }
        loading = Task { [weak self] in
            guard let image = await HistoryThumbnails.loadSharp(row.id, from: history), !Task.isCancelled else { return }
            self?.cell.picture = image
        }
    }
}

private final class AlbumCell: NSView {
    static let captionHeight = 24.0
    let caption = NSTextField(labelWithString: "")
    private let imageLayer = CALayer()
    var picture: NSImage? { didSet { imageLayer.contents = picture; needsLayout = true } }
    var marked = false { didSet { if marked != oldValue { needsDisplay = true } } }

    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.cornerRadius = 10
        imageLayer.contentsGravity = .resizeAspect
        imageLayer.cornerRadius = 4
        imageLayer.masksToBounds = true
        imageLayer.actions = ["contents": NSNull(), "bounds": NSNull(), "position": NSNull()]
        layer?.addSublayer(imageLayer)
        caption.font = .systemFont(ofSize: 11)
        caption.textColor = .secondaryLabelColor
        caption.alignment = .center
        addSubview(caption)
        setAccessibilityElement(true)
        setAccessibilityRole(.image)
    }
    required init?(coder: NSCoder) { nil }
    override var isFlipped: Bool { true }
    /// A photo can be picked up while another app, such as Finder, is in front.
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
    override var wantsUpdateLayer: Bool { true }
    override func updateLayer() {
        layer?.backgroundColor = marked ? NSColor(BridgeStyle.mint).withAlphaComponent(0.18).cgColor : nil
        layer?.borderColor = NSColor(BridgeStyle.mint).cgColor
        layer?.borderWidth = marked ? 2 : 0
    }
    private var pictureFrame: NSRect {
        let area = NSRect(x: 0, y: 0, width: bounds.width, height: bounds.height - Self.captionHeight).insetBy(dx: 8, dy: 8)
        guard let size = picture?.size, size.width > 0, size.height > 0, area.width > 0, area.height > 0 else { return area }
        let scale = min(area.width / size.width, area.height / size.height)
        let fitted = NSSize(width: size.width * scale, height: size.height * scale)
        return NSRect(x: area.midX - fitted.width / 2, y: area.midY - fitted.height / 2, width: fitted.width, height: fitted.height)
    }
    /// A selected cell can be grabbed anywhere, because its whole frame is highlighted.
    func isPicture(at point: NSPoint) -> Bool { marked || pictureFrame.contains(point) }
    override func layout() {
        super.layout()
        imageLayer.frame = pictureFrame
        imageLayer.contentsScale = window?.backingScaleFactor ?? 2
        caption.frame = NSRect(x: 0, y: bounds.height - Self.captionHeight + 2, width: bounds.width, height: 16)
    }
}

private final class AlbumHeader: NSView, NSCollectionViewElement {
    static let identifier = NSUserInterfaceItemIdentifier("AlbumHeader")
    let label = NSTextField(labelWithString: "")
    override init(frame: NSRect) {
        super.init(frame: frame)
        label.font = .preferredFont(forTextStyle: .headline)
        label.translatesAutoresizingMaskIntoConstraints = false
        addSubview(label)
        NSLayoutConstraint.activate([label.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 2),
                                     label.centerYAnchor.constraint(equalTo: centerYAnchor)])
    }
    required init?(coder: NSCoder) { nil }
}

/// Lies over a picture outside the album so it can be dragged into a folder or another app, too.
struct PhotoDragSource: NSViewRepresentable {
    let image: NSImage?
    let file: () -> URL?
    let ended: (_ dropped: Bool) -> Void
    var clicked: (() -> Void)?

    func makeNSView(context: Context) -> SourceView { SourceView() }
    func updateNSView(_ view: SourceView, context: Context) { view.source = self }

    final class SourceView: NSView, NSDraggingSource {
        var source: PhotoDragSource?
        private var pressed: NSEvent?
        override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
        override var mouseDownCanMoveWindow: Bool { false }
        override func mouseDown(with event: NSEvent) { pressed = event }
        override func mouseUp(with event: NSEvent) {
            if pressed != nil, bounds.contains(convert(event.locationInWindow, from: nil)) { source?.clicked?() }
            pressed = nil
        }
        override func mouseDragged(with event: NSEvent) {
            guard let start = pressed, let source,
                  hypot(event.locationInWindow.x - start.locationInWindow.x, event.locationInWindow.y - start.locationInWindow.y) > 4 else { return }
            pressed = nil
            guard let url = source.file() else { return }
            let item = NSDraggingItem(pasteboardWriter: url as NSURL), point = convert(start.locationInWindow, from: nil)
            var size = source.image?.size ?? NSSize(width: 64, height: 64)
            let scale = min(1, 160 / max(size.width, size.height, 1))
            size = NSSize(width: size.width * scale, height: size.height * scale)
            item.setDraggingFrame(NSRect(x: point.x - size.width / 2, y: point.y - size.height / 2, width: size.width, height: size.height),
                                  contents: source.image)
            beginDraggingSession(with: [item], event: start, source: self)
        }
        func draggingSession(_ session: NSDraggingSession, sourceOperationMaskFor context: NSDraggingContext) -> NSDragOperation {
            context == .outsideApplication ? .copy : []
        }
        func draggingSession(_ session: NSDraggingSession, endedAt point: NSPoint, operation: NSDragOperation) {
            source?.ended(!operation.isEmpty)
        }
    }
}
