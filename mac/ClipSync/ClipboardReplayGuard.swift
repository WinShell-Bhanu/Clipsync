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
    private static let lastMacCopyKey = "last_mac_copy_timestamp"

    private let defaults: UserDefaults
    private let lock = NSLock()
    private var recentMacTexts: [(text: String, date: Date)] = []

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    /// Records any clipboard change made on the Mac, whatever its type. Saved to defaults so
    /// an older phone item is still recognised as stale after a restart.
    func noteMacCopy(at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        defaults.set(date.timeIntervalSince1970, forKey: Self.lastMacCopyKey)
    }

    /// Records text copied on the Mac, so the phone sending it back can be recognised.
    func noteMacText(_ text: String, at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        recentMacTexts.removeAll { date.timeIntervalSince($0.date) > Self.echoWindow }
        recentMacTexts.append((text, date))
    }

    /// Returns true if the item is new and should be applied. Rejected items are remembered as
    /// handled. Accepted items stay eligible until `markHandled` is called, so an item isn't
    /// lost if the app exits before writing it to the clipboard.
    func shouldApply(content: String, timestamp: Date?, now: Date = Date()) -> Bool {
        lock.lock()
        defer { lock.unlock() }

        if let timestamp {
            // Already handled, or older than something already handled.
            let seconds = timestamp.timeIntervalSince1970
            guard seconds > defaults.double(forKey: Self.watermarkKey) else { return false }

            // The user has copied something on the Mac since this item was uploaded. A copy
            // time in the future means the Mac's clock was set back, so it can't be trusted.
            let lastMacCopy = defaults.double(forKey: Self.lastMacCopyKey)
            if seconds < lastMacCopy, lastMacCopy <= now.timeIntervalSince1970 {
                saveWatermark(timestamp)
                return false
            }
        }

        // The phone is sending back something that was just copied on the Mac.
        let isEcho = recentMacTexts.contains {
            $0.text == content && now.timeIntervalSince($0.date) <= Self.echoWindow
        }
        if isEcho { saveWatermark(timestamp) }
        return !isEcho
    }

    /// Records that an accepted item needs no further work, so it is never applied again.
    /// Call this after the clipboard has been written.
    func markHandled(timestamp: Date?) {
        lock.lock()
        defer { lock.unlock() }
        saveWatermark(timestamp)
    }

    /// Moves the watermark forward, never back. The caller must hold `lock`.
    private func saveWatermark(_ timestamp: Date?) {
        guard let seconds = timestamp?.timeIntervalSince1970,
              seconds > defaults.double(forKey: Self.watermarkKey) else { return }
        defaults.set(seconds, forKey: Self.watermarkKey)
    }
}
