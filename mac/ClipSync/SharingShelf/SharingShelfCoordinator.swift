// SharingShelfCoordinator.swift
// Central state machine and lifecycle coordinator for the ClipSync V3 Sharing Shelf.
// Bridges SharingShelfDragMonitor, SharingShelfPanel, SharingShelfPromiseReceiver,
// permission readiness preflight, and ClipSyncServer.

import AppKit
import Combine
import CoreBluetooth
import Foundation
import SwiftUI

enum SharingShelfNotice: Equatable {
    case bluetoothDenied
    case bluetoothOff
    case androidOffline
    case warning(String)

    var message: String {
        switch self {
        case .bluetoothDenied:
            return "Bluetooth permission required to send."
        case .bluetoothOff:
            return "Turn on Bluetooth to reach Android."
        case .androidOffline:
            return "Open ClipSync on Android to send."
        case .warning(let text):
            return text
        }
    }

    var showsBluetoothSettingsAction: Bool {
        self == .bluetoothDenied
    }
}

enum ShelfPresentationState: Equatable {
    case hidden
    case visible
    case dismissing(duration: Double)

    var isDisplayed: Bool {
        self == .visible
    }
}

final class SharingShelfCoordinator: ObservableObject {
    static let shared = SharingShelfCoordinator()

    @Published private(set) var stagedItems: [SharingShelfItem] = []
    @Published private(set) var isPinned = false
    @Published private(set) var isDropTargeted = false
    @Published private(set) var isReceivingPromises = false
    @Published private(set) var statusNotice: SharingShelfNotice?
    @Published private(set) var presentationState: ShelfPresentationState = .hidden
    @Published private(set) var placementAnchor: ShelfPlacementAnchor = .belowCursor

    private enum PendingDismissClear {
        case none
        case removeOnly
        case removeAndCleanupPromises
    }

    private let dragMonitor = SharingShelfDragMonitor()
    private let promiseReceiver = SharingShelfPromiseReceiver()
    private var panel: SharingShelfPanel?
    private var isPointerInside = false

    private let autoHideDelay: TimeInterval = 5.0
    private let defaultExitDuration: TimeInterval = 0.14
    private let autoHideExitDuration: TimeInterval = 0.18
    private var autoHideTimer: Timer?
    private var dismissCompletionWorkItem: DispatchWorkItem?
    private var presentationToken: UInt64 = 0
    private var pendingClearAction: PendingDismissClear = .none

    private var cancellables = Set<AnyCancellable>()
    var onBeforeSummon: (() -> Void)?

    private var isShelfEnabled: Bool {
        if UserDefaults.standard.object(forKey: "sharingShelfEnabled") == nil {
            return true
        }
        return UserDefaults.standard.bool(forKey: "sharingShelfEnabled")
    }

    private init() {
        SharingShelfPromiseReceiver.sweepOrphanedTempFiles()
        SharingShelfFolderArchiver.sweepOrphanedArchives()

        dragMonitor.onSummon = { [weak self] cursor in
            DispatchQueue.main.async {
                self?.summon(at: cursor)
            }
        }
        dragMonitor.onDragEnded = { [weak self] in
            DispatchQueue.main.async {
                self?.scheduleAutoHideIfNeeded()
            }
        }

        // Observe preference toggle changes
        NotificationCenter.default.publisher(for: UserDefaults.didChangeNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.syncMonitoringState()
            }
            .store(in: &cancellables)
    }

    // MARK: - Lifecycle

    func syncMonitoringState() {
        let shouldMonitor = PairingManager.shared.isPaired && isShelfEnabled
        if shouldMonitor {
            dragMonitor.start()
        } else {
            dragMonitor.stop()
            dismiss(clearItems: false, animated: false)
        }
    }

    func shutdown() {
        dragMonitor.stop()
        dismiss(clearItems: true, animated: false)
    }

    // MARK: - Presentation

    var isInteractionLockedForExit: Bool {
        if case .dismissing = presentationState, pendingClearAction != .none {
            return true
        }
        return presentationState == .hidden
    }

    func summon(at cursor: CGPoint) {
        guard PairingManager.shared.isPaired, isShelfEnabled else { return }
        onBeforeSummon?()

        let shelfPanel = ensurePanel()
        let token = advancePresentationToken()
        cancelAutoHideAndDismissCompletion()
        flushPendingClearIfNeeded()

        let wasOnScreen = shelfPanel.isVisible && presentationState != .hidden
        if !wasOnScreen {
            placementAnchor = shelfPanel.positionNear(cursor: cursor)
            presentationState = .hidden
            shelfPanel.alphaValue = 1.0
            shelfPanel.orderFrontRegardless()
            DispatchQueue.main.async { [weak self] in
                guard let self, self.presentationToken == token else { return }
                self.presentationState = .visible
                self.updatePointerInsideFromMouse()
                self.scheduleAutoHideIfNeeded()
            }
        } else {
            shelfPanel.alphaValue = 1.0
            shelfPanel.orderFrontRegardless()
            presentationState = .visible
            updatePointerInsideFromMouse()
            scheduleAutoHideIfNeeded()
        }
    }

    func dismiss(
        clearItems: Bool = false,
        animated: Bool = true,
        exitDuration: TimeInterval? = nil
    ) {
        let clearAction: PendingDismissClear = clearItems ? .removeAndCleanupPromises : .none
        performDismiss(
            clearAction: clearAction,
            animated: animated,
            exitDuration: exitDuration ?? defaultExitDuration
        )
    }

    func togglePin() {
        isPinned.toggle()
        if isPinned {
            restoreIfAutoHiding()
            cancelAutoHideTimer()
        } else {
            scheduleAutoHideIfNeeded()
        }
    }

    func setPointerInside(_ inside: Bool) {
        isPointerInside = inside
        if inside {
            restoreIfAutoHiding()
            cancelAutoHideTimer()
        } else {
            scheduleAutoHideIfNeeded()
        }
    }

    // MARK: - Staging Operations

    func removeItem(_ id: UUID) {
        guard let idx = stagedItems.firstIndex(where: { $0.id == id }) else { return }
        let removed = stagedItems.remove(at: idx)
        if removed.isTemporaryPromise {
            SharingShelfPromiseReceiver.cleanupPromisedFile(at: removed.url)
        }
        if stagedItems.isEmpty {
            statusNotice = nil
        }
        scheduleAutoHideIfNeeded()
    }

    func clearStagedItems() {
        let itemsToClean = stagedItems
        stagedItems.removeAll()
        statusNotice = nil
        for item in itemsToClean where item.isTemporaryPromise {
            SharingShelfPromiseReceiver.cleanupPromisedFile(at: item.url)
        }
        scheduleAutoHideIfNeeded()
    }

    /// Commits staged files/folders to the existing ClipSyncServer pipeline,
    /// dismisses the shelf immediately, and lets the menu bar transfer UI handle progress.
    func shareStagedItems() {
        guard !stagedItems.isEmpty, !isReceivingPromises, !isInteractionLockedForExit else { return }

        // Check Bluetooth authorization before dismissing so user sees recovery action if denied.
        if CBManager.authorization == .denied || CBManager.authorization == .restricted {
            statusNotice = .bluetoothDenied
            return
        }
        if WakeupReceiver.shared.bluetoothState == .poweredOff {
            statusNotice = .bluetoothOff
            return
        }
        let canOfferCloudFallback = PairingManager.shared.isPaired
        if !WakeupReceiver.shared.hasAndroidSubscriber && !canOfferCloudFallback {
            statusNotice = .androidOffline
            return
        }

        let itemsToSend = stagedItems
        // Hand off immediately to existing ClipSyncServer pipeline so transfer runs
        // independently of the shelf's exit animation.
        ClipSyncServer.shared.sendShelfItems(itemsToSend)
        performDismiss(
            clearAction: .removeOnly,
            animated: true,
            exitDuration: defaultExitDuration
        )
    }

    func openBluetoothSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth") {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: - Drop Handling

    private func handleDrop(pasteboard: NSPasteboard) -> Bool {
        var acceptedAny = false
        var directURLs: [URL] = []

        // 1. Direct file & folder URLs (Finder, Desktop, Downloads, Dock, standard apps)
        let options: [NSPasteboard.ReadingOptionKey: Any] = [.urlReadingFileURLsOnly: true]
        if let urls = pasteboard.readObjects(forClasses: [NSURL.self], options: options) as? [NSURL],
           !urls.isEmpty {
            directURLs = urls.map { $0 as URL }.filter(\.isFileURL)
        } else if let paths = pasteboard.propertyList(forType: NSPasteboard.PasteboardType("NSFilenamesPboardType")) as? [String],
                  !paths.isEmpty {
            directURLs = paths.map { URL(fileURLWithPath: $0) }
        }

        if !directURLs.isEmpty {
            appendItems(from: directURLs, isTemporaryPromise: false)
            acceptedAny = true
        }

        // 2. Promised files (Apple Photos, Mail, compatible browsers)
        if let receivers = pasteboard.readObjects(forClasses: [NSFilePromiseReceiver.self], options: nil) as? [NSFilePromiseReceiver],
           !receivers.isEmpty {
            isReceivingPromises = true
            let promisedLabel = receivers.first?.fileNames.first ?? "Promised file"
            ClipSyncServer.shared.beginFileProcessing(fileName: promisedLabel, totalBytes: 0, indeterminate: true)
            restoreIfAutoHiding()
            cancelAutoHideTimer()
            promiseReceiver.receive(receivers) { [weak self] urls, failedCount in
                guard let self else {
                    urls.forEach { SharingShelfPromiseReceiver.cleanupPromisedFile(at: $0) }
                    return
                }
                self.isReceivingPromises = false
                let wasCancelled = ClipSyncServer.shared.isProcessingCancelled()
                ClipSyncServer.shared.endFileProcessing()
                if wasCancelled {
                    urls.forEach { SharingShelfPromiseReceiver.cleanupPromisedFile(at: $0) }
                    self.scheduleAutoHideIfNeeded()
                    return
                }
                if !urls.isEmpty {
                    self.appendItems(from: urls, isTemporaryPromise: true)
                }
                if failedCount > 0 {
                    self.statusNotice = .warning("Some promised files could not be read.")
                }
                self.scheduleAutoHideIfNeeded()
            }
            acceptedAny = true
        }

        if acceptedAny {
            restoreIfAutoHiding()
            cancelAutoHideTimer()
        }
        return acceptedAny
    }

    private func appendItems(from urls: [URL], isTemporaryPromise: Bool) {
        var existingPaths = Set(stagedItems.map(\.standardizedPath))
        var unreadableCount = 0

        for url in urls {
            let path = url.standardizedFileURL.path
            guard !existingPaths.contains(path) else { continue }

            let accessing = url.startAccessingSecurityScopedResource()
            defer {
                if accessing {
                    url.stopAccessingSecurityScopedResource()
                }
            }
            guard FileManager.default.isReadableFile(atPath: path),
                  let item = SharingShelfItem.make(from: url, isTemporaryPromise: isTemporaryPromise) else {
                unreadableCount += 1
                continue
            }
            existingPaths.insert(item.standardizedPath)
            stagedItems.append(item)
        }

        if unreadableCount > 0 {
            statusNotice = .warning("\(unreadableCount) item(s) could not be read.")
        }
    }

    /// Passive readiness preflight executed after a successful drop.
    /// Never manufactures permission dialogs or interrupts an active drag.
    private func runPostDropReadinessPreflight() {
        let auth = CBManager.authorization
        if auth == .denied || auth == .restricted {
            statusNotice = .bluetoothDenied
        } else if WakeupReceiver.shared.bluetoothState == .poweredOff {
            statusNotice = .bluetoothOff
        } else if !WakeupReceiver.shared.hasAndroidSubscriber {
            statusNotice = .androidOffline
        } else if case .bluetoothDenied = statusNotice {
            statusNotice = nil
        } else if case .bluetoothOff = statusNotice {
            statusNotice = nil
        } else if case .androidOffline = statusNotice {
            statusNotice = nil
        }
    }

    // MARK: - Panel & Auto-Hide

    private func ensurePanel() -> SharingShelfPanel {
        if let panel { return panel }

        let newPanel = SharingShelfPanel()
        newPanel.onDropHoverChanged = { [weak self] targeted in
            guard let self else { return }
            self.isDropTargeted = targeted
            if targeted {
                self.restoreIfAutoHiding()
                self.cancelAutoHideTimer()
            } else {
                self.scheduleAutoHideIfNeeded()
            }
        }
        newPanel.onDropPasteboard = { [weak self] pasteboard in
            self?.handleDrop(pasteboard: pasteboard) ?? false
        }

        let hostingController = NSHostingController(
            rootView: SharingShelfView(coordinator: self)
        )
        hostingController.view.wantsLayer = true
        hostingController.view.layer?.backgroundColor = NSColor.clear.cgColor
        newPanel.contentViewController = hostingController

        self.panel = newPanel
        return newPanel
    }

    private var shouldHoldOpen: Bool {
        isPinned || !stagedItems.isEmpty || isPointerInside || isDropTargeted || isReceivingPromises
    }

    private func scheduleAutoHideIfNeeded() {
        cancelAutoHideTimer()
        guard panel?.isVisible == true, presentationState == .visible, !shouldHoldOpen else { return }

        let timer = Timer.scheduledTimer(withTimeInterval: autoHideDelay, repeats: false) { [weak self] _ in
            self?.beginAutoHideIfStillIdle()
        }
        timer.tolerance = 0.25
        autoHideTimer = timer
    }

    private func beginAutoHideIfStillIdle() {
        cancelAutoHideTimer()
        updatePointerInsideFromMouse()
        guard panel?.isVisible == true, presentationState == .visible, !shouldHoldOpen else {
            scheduleAutoHideIfNeeded()
            return
        }

        performDismiss(
            clearAction: .none,
            animated: true,
            exitDuration: autoHideExitDuration
        )
    }

    private func performDismiss(
        clearAction: PendingDismissClear,
        animated: Bool,
        exitDuration: TimeInterval
    ) {
        let token = advancePresentationToken()
        cancelAutoHideAndDismissCompletion()
        isPinned = false
        isDropTargeted = false
        isPointerInside = false
        statusNotice = nil

        if clearAction != .none {
            pendingClearAction = clearAction
        }

        guard animated, panel?.isVisible == true, presentationState != .hidden else {
            presentationState = .hidden
            panel?.orderOut(nil)
            flushPendingClearIfNeeded()
            return
        }

        presentationState = .dismissing(duration: exitDuration)

        let workItem = DispatchWorkItem { [weak self] in
            guard let self, self.presentationToken == token else { return }
            self.dismissCompletionWorkItem = nil
            self.presentationState = .hidden
            self.panel?.orderOut(nil)
            self.flushPendingClearIfNeeded()
        }
        dismissCompletionWorkItem = workItem
        DispatchQueue.main.asyncAfter(deadline: .now() + exitDuration + 0.02, execute: workItem)
    }

    private func restoreIfAutoHiding() {
        guard case .dismissing = presentationState, pendingClearAction == .none else { return }
        _ = advancePresentationToken()
        cancelAutoHideAndDismissCompletion()
        panel?.alphaValue = 1.0
        presentationState = .visible
    }

    private func flushPendingClearIfNeeded() {
        switch pendingClearAction {
        case .none:
            return
        case .removeOnly:
            pendingClearAction = .none
            stagedItems.removeAll()
        case .removeAndCleanupPromises:
            pendingClearAction = .none
            let itemsToClean = stagedItems
            stagedItems.removeAll()
            for item in itemsToClean where item.isTemporaryPromise {
                SharingShelfPromiseReceiver.cleanupPromisedFile(at: item.url)
            }
        }
    }

    private func advancePresentationToken() -> UInt64 {
        presentationToken &+= 1
        return presentationToken
    }

    private func cancelAutoHideTimer() {
        autoHideTimer?.invalidate()
        autoHideTimer = nil
    }

    private func cancelAutoHideAndDismissCompletion() {
        cancelAutoHideTimer()
        dismissCompletionWorkItem?.cancel()
        dismissCompletionWorkItem = nil
    }

    private func updatePointerInsideFromMouse() {
        guard let panel, panel.isVisible else {
            isPointerInside = false
            return
        }
        isPointerInside = panel.frame.contains(NSEvent.mouseLocation)
    }
}
