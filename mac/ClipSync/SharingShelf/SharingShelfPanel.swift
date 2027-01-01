// SharingShelfPanel.swift
// Borderless, non-activating floating NSPanel that hosts the Sharing Shelf UI
// and accepts external file, folder, and file-promise drops via NSDraggingDestination.

import AppKit
import SwiftUI

enum ShelfPlacementAnchor: Equatable {
    case belowCursor
    case aboveCursor
}

final class SharingShelfPanel: NSPanel, NSDraggingDestination {
    var onDropHoverChanged: ((Bool) -> Void)?
    var onDropPasteboard: ((NSPasteboard) -> Bool)?

    override var canBecomeKey: Bool { true }
    override func accessibilitySubrole() -> NSAccessibility.Subrole? { .unknown }

    init() {
        super.init(
            contentRect: NSRect(x: 0, y: 0, width: 300, height: 258),
            styleMask: [.borderless, .nonactivatingPanel],
            backing: .buffered,
            defer: false
        )

        level = .floating
        isOpaque = false
        backgroundColor = .clear
        hasShadow = false
        hidesOnDeactivate = false
        isReleasedWhenClosed = false
        becomesKeyOnlyIfNeeded = true
        collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .ignoresCycle]
        registerForDraggedTypes(SharingShelfDragMonitor.acceptedPasteboardTypes)
    }

    @discardableResult
    func positionNear(cursor: CGPoint) -> ShelfPlacementAnchor {
        let size = frame.size
        let screen = NSScreen.screens.first(where: { $0.frame.contains(cursor) }) ?? NSScreen.main
        let visible = screen?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)

        var x = cursor.x - size.width / 2.0
        var y = cursor.y - size.height - 16.0
        var anchor: ShelfPlacementAnchor = .belowCursor

        // If placing below cursor would clip off bottom, place above cursor.
        if y < visible.minY + 12 {
            y = cursor.y + 16.0
            anchor = .aboveCursor
        }

        x = min(max(visible.minX + 12, x), visible.maxX - size.width - 12)
        y = min(max(visible.minY + 12, y), visible.maxY - size.height - 12)

        setFrameOrigin(NSPoint(x: x.rounded(), y: y.rounded()))
        return anchor
    }

    // MARK: - NSDraggingDestination

    func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        let valid = canAccept(pasteboard: sender.draggingPasteboard)
        onDropHoverChanged?(valid)
        return valid ? .copy : []
    }

    func draggingUpdated(_ sender: NSDraggingInfo) -> NSDragOperation {
        let valid = canAccept(pasteboard: sender.draggingPasteboard)
        onDropHoverChanged?(valid)
        return valid ? .copy : []
    }

    func draggingExited(_ sender: NSDraggingInfo?) {
        onDropHoverChanged?(false)
    }

    func prepareForDragOperation(_ sender: NSDraggingInfo) -> Bool {
        canAccept(pasteboard: sender.draggingPasteboard)
    }

    func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        defer { onDropHoverChanged?(false) }
        return onDropPasteboard?(sender.draggingPasteboard) ?? false
    }

    func concludeDragOperation(_ sender: NSDraggingInfo?) {
        onDropHoverChanged?(false)
    }

    private func canAccept(pasteboard: NSPasteboard) -> Bool {
        if pasteboard.canReadObject(forClasses: [NSFilePromiseReceiver.self], options: nil) {
            return true
        }
        let options: [NSPasteboard.ReadingOptionKey: Any] = [.urlReadingFileURLsOnly: true]
        if let urls = pasteboard.readObjects(forClasses: [NSURL.self], options: options) as? [NSURL],
           !urls.isEmpty {
            return true
        }
        if let paths = pasteboard.propertyList(forType: NSPasteboard.PasteboardType("NSFilenamesPboardType")) as? [String],
           !paths.isEmpty {
            return true
        }
        return false
    }
}

/// Transparent AppKit view placed over the shelf header so users can reposition
/// the floating panel by dragging its title bar without activating the app.
struct ShelfWindowDragHandle: NSViewRepresentable {
    func makeNSView(context: Context) -> NSView {
        ShelfDragHandleView()
    }

    func updateNSView(_ nsView: NSView, context: Context) {}

    private final class ShelfDragHandleView: NSView {
        override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }

        override func mouseDown(with event: NSEvent) {
            window?.performDrag(with: event)
        }
    }
}
