// SharingShelfDragMonitor.swift
// Clean-room passive global mouse monitor that detects genuine file/folder drags
// and horizontal mouse wiggle gestures to summon the Sharing Shelf without
// requiring Accessibility or Input Monitoring permissions.

import AppKit
import CoreGraphics
import Foundation
import UniformTypeIdentifiers

final class SharingShelfDragMonitor {
    private struct MotionSample {
        let timestamp: TimeInterval
        let x: CGFloat
    }

    // Gesture tuning constants
    private let sampleWindowSeconds: TimeInterval = 0.5
    private let minimumSamples = 5
    private let reversalStepThreshold: CGFloat = 6.0
    private let minimumReversals = 3
    private let minimumTravelPoints: CGFloat = 220.0
    private let summonCooldownSeconds: TimeInterval = 1.0
    private let watchdogInterval: TimeInterval = 0.15

    var onSummon: ((CGPoint) -> Void)?
    var onDragEnded: (() -> Void)?

    private var globalMonitor: Any?
    private var watchdogTimer: Timer?
    private var isTrackingGesture = false
    private var beganInDock = false
    private var baselineChangeCount = 0
    private var restingChangeCount = 0
    private var lastSummonTimestamp: TimeInterval = 0
    private var motionSamples: [MotionSample] = []

    static let acceptedPasteboardTypes: [NSPasteboard.PasteboardType] = {
        var types: [NSPasteboard.PasteboardType] = [
            .fileURL,
            NSPasteboard.PasteboardType("NSFilenamesPboardType"),
            NSPasteboard.PasteboardType(UTType.fileURL.identifier),
            NSPasteboard.PasteboardType("Apple files promise pasteboard type"),
            NSPasteboard.PasteboardType("com.apple.pasteboard.promised-file-url"),
            NSPasteboard.PasteboardType("com.apple.pasteboard.promised-file-content-type")
        ]
        types.append(contentsOf: NSFilePromiseReceiver.readableDraggedTypes.map {
            NSPasteboard.PasteboardType($0)
        })
        return types
    }()

    private static let droppableTypeSet: Set<String> = Set(acceptedPasteboardTypes.map(\.rawValue))

    func start() {
        guard globalMonitor == nil else { return }
        resetGestureState()

        globalMonitor = NSEvent.addGlobalMonitorForEvents(
            matching: [.leftMouseDown, .leftMouseDragged, .leftMouseUp]
        ) { [weak self] event in
            self?.handleGlobalMouseEvent(event)
        }
    }

    func stop() {
        if let monitor = globalMonitor {
            NSEvent.removeMonitor(monitor)
            globalMonitor = nil
        }
        stopWatchdog()
        isTrackingGesture = false
        beganInDock = false
        motionSamples.removeAll()
    }

    deinit {
        stop()
    }

    // MARK: - Event Handling

    private func handleGlobalMouseEvent(_ event: NSEvent) {
        switch event.type {
        case .leftMouseDown:
            beginGesture(with: event)
        case .leftMouseDragged:
            // macOS window-server moves can swallow .leftMouseDown; re-baseline on first drag event
            // so a stale drag pasteboard from an earlier drag never triggers on window moves.
            if !isTrackingGesture {
                beginGesture(with: event)
            }
            if !beganInDock && isDockEvent(event) {
                beganInDock = true
            }
            evaluateHorizontalWiggle(at: event.timestamp)
            startWatchdogIfNeeded()
        case .leftMouseUp:
            endGesture()
        default:
            break
        }
    }

    private func beginGesture(with event: NSEvent) {
        isTrackingGesture = true
        baselineChangeCount = NSPasteboard(name: .drag).changeCount
        beganInDock = isDockEvent(event)
        motionSamples.removeAll()
    }

    private func endGesture() {
        let wasTracking = isTrackingGesture
        resetGestureState()
        stopWatchdog()
        if wasTracking {
            onDragEnded?()
        }
    }

    private func resetGestureState() {
        isTrackingGesture = false
        beganInDock = false
        let current = NSPasteboard(name: .drag).changeCount
        baselineChangeCount = current
        restingChangeCount = current
        motionSamples.removeAll()
    }

    // MARK: - Wiggle Detection

    private func evaluateHorizontalWiggle(at timestamp: TimeInterval) {
        let cursor = NSEvent.mouseLocation
        motionSamples.append(MotionSample(timestamp: timestamp, x: cursor.x))
        motionSamples.removeAll { timestamp - $0.timestamp > sampleWindowSeconds }
        guard motionSamples.count >= minimumSamples else { return }

        var reversals = 0
        var totalTravel: CGFloat = 0
        var previousDirection = 0

        for idx in 1..<motionSamples.count {
            let dx = motionSamples[idx].x - motionSamples[idx - 1].x
            totalTravel += abs(dx)
            let direction: Int
            if dx > reversalStepThreshold {
                direction = 1
            } else if dx < -reversalStepThreshold {
                direction = -1
            } else {
                direction = 0
            }

            if direction != 0 {
                if previousDirection != 0 && direction != previousDirection {
                    reversals += 1
                }
                previousDirection = direction
            }
        }

        guard reversals >= minimumReversals,
              totalTravel > minimumTravelPoints,
              timestamp - lastSummonTimestamp > summonCooldownSeconds else {
            return
        }

        guard isGenuineFileDragActive() else { return }

        lastSummonTimestamp = timestamp
        motionSamples.removeAll()
        onSummon?(cursor)
    }

    // MARK: - Drag Pasteboard Verification

    private func isGenuineFileDragActive() -> Bool {
        let dragPasteboard = NSPasteboard(name: .drag)
        let baseline = beganInDock ? restingChangeCount : baselineChangeCount
        guard dragPasteboard.changeCount != baseline else { return false }

        let types = dragPasteboard.types ?? []
        return types.contains { type in
            if Self.droppableTypeSet.contains(type.rawValue) { return true }
            if let utType = UTType(type.rawValue) {
                return utType.conforms(to: .fileURL)
            }
            return false
        }
    }

    private func isDockEvent(_ event: NSEvent) -> Bool {
        if let cgEvent = event.cgEvent {
            let pid = pid_t(cgEvent.getIntegerValueField(.eventSourceUnixProcessID))
            if pid > 0, NSRunningApplication(processIdentifier: pid)?.bundleIdentifier == "com.apple.dock" {
                return true
            }
        }
        guard event.windowNumber > 0,
              let infoList = CGWindowListCopyWindowInfo(.optionIncludingWindow, CGWindowID(event.windowNumber)) as? [[String: Any]],
              let ownerInfo = infoList.first else {
            return false
        }
        if let pidNum = ownerInfo[kCGWindowOwnerPID as String] as? NSNumber,
           NSRunningApplication(processIdentifier: pid_t(pidNum.int32Value))?.bundleIdentifier == "com.apple.dock" {
            return true
        }
        return (ownerInfo[kCGWindowOwnerName as String] as? String) == "Dock"
    }

    // MARK: - Physical Mouse Button Watchdog

    private func startWatchdogIfNeeded() {
        guard watchdogTimer == nil else { return }
        let timer = Timer.scheduledTimer(withTimeInterval: watchdogInterval, repeats: true) { [weak self] _ in
            guard let self else { return }
            guard self.isTrackingGesture else {
                self.stopWatchdog()
                return
            }
            let leftPressed = CGEventSource.buttonState(.combinedSessionState, button: .left)
            if !leftPressed {
                self.endGesture()
            }
        }
        timer.tolerance = 0.05
        watchdogTimer = timer
    }

    private func stopWatchdog() {
        watchdogTimer?.invalidate()
        watchdogTimer = nil
    }
}
