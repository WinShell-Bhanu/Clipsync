// ClipboardReplayGuard.swift
// Decides whether a cloud clipboard item from Android may replace the Mac clipboard.
//
// The Firestore query always returns the newest document whenever the listener is
// attached, and the listener is re-attached regularly. Without this guard the last
// phone item is written over anything copied on the Mac since.

import Foundation

nonisolated final class ClipboardReplayGuard: @unchecked Sendable {
    /// How long text copied on the Mac is recognised as an echo when the phone uploads it back.
    static let echoWindow: TimeInterval = 120

    private static let watermarkKey = "last_applied_cloud_timestamp"

    private let defaults: UserDefaults
    private let lock = NSLock()
    private var lastMacCopy: Date?
    private var recentMacTexts: [(text: String, date: Date)] = []

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    /// Records any clipboard change made on the Mac, whatever its type.
    func noteMacCopy(at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        lastMacCopy = date
    }

    /// Records text copied on the Mac, so the phone sending it back can be recognised.
    func noteMacText(_ text: String, at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        recentMacTexts.removeAll { date.timeIntervalSince($0.date) > Self.echoWindow }
        recentMacTexts.append((text, date))
    }

    /// Returns true if the item is new and should be applied. Each item is accepted at most
    /// once, including across listener re-attaches and app restarts.
    func shouldApply(content: String, timestamp: Date?, now: Date = Date()) -> Bool {
        lock.lock()
        defer { lock.unlock() }

        if let timestamp {
            // Already handled, or older than something already handled.
            let seconds = timestamp.timeIntervalSince1970
            guard seconds > defaults.double(forKey: Self.watermarkKey) else { return false }
            defaults.set(seconds, forKey: Self.watermarkKey)

            // The user has copied something on the Mac since this item was uploaded.
            if let lastMacCopy, timestamp < lastMacCopy { return false }
        }

        // The phone is sending back something that was just copied on the Mac.
        return !recentMacTexts.contains {
            $0.text == content && now.timeIntervalSince($0.date) <= Self.echoWindow
        }
    }
}
