// ClipboardReplayGuard.swift
// Decides whether a cloud clipboard item from Android may replace the Mac clipboard.
//
// The Firestore query always returns the newest document whenever the listener is
// attached, and the listener is re-attached regularly. Without this guard the last
// phone item is written over anything copied on the Mac since.

import Foundation
import CryptoKit

nonisolated final class ClipboardReplayGuard: @unchecked Sendable {
    /// How long text copied on the Mac is recognised as an echo when the phone uploads it back.
    static let echoWindow: TimeInterval = 120
    /// Tolerance for minor drift between the Mac's wall clock and Firestore server timestamps.
    static let defaultClockSkewTolerance: TimeInterval = 5
    /// Upper bound on stored echo digests to keep memory bounded during heavy copy bursts.
    private static let maxRecentEntries = 64

    private static let watermarkKey = "last_applied_cloud_timestamp"
    private static let lastDocIdKey = "last_applied_cloud_doc_id"
    private static let lastMacCopyKey = "last_mac_copy_timestamp"

    private let defaults: UserDefaults
    private let clockSkewTolerance: TimeInterval
    private let lock = NSLock()
    private var recentMacDigests: [(digest: Data, date: Date)] = []

    init(
        defaults: UserDefaults = .standard,
        clockSkewTolerance: TimeInterval = ClipboardReplayGuard.defaultClockSkewTolerance
    ) {
        self.defaults = defaults
        self.clockSkewTolerance = max(0, clockSkewTolerance)
    }

    /// Records any clipboard change made on the Mac, whatever its type. Saved to defaults so
    /// an older phone item is still recognised as stale after a restart.
    func noteMacCopy(at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        defaults.set(date.timeIntervalSince1970, forKey: Self.lastMacCopyKey)
    }

    /// Records text copied on the Mac, so the phone sending it back can be recognised.
    /// Stores a SHA-256 digest instead of the raw string to keep memory usage bounded.
    func noteMacText(_ text: String, at date: Date = Date()) {
        let digest = Self.digest(for: text)
        lock.lock()
        defer { lock.unlock() }
        pruneExpired(relativeTo: date)
        recentMacDigests.append((digest, date))
        if recentMacDigests.count > Self.maxRecentEntries {
            recentMacDigests.removeFirst(recentMacDigests.count - Self.maxRecentEntries)
        }
    }

    /// Returns true if the item is new and should be applied. Rejected items are remembered as
    /// handled. Accepted items stay eligible until `markHandled` is called, so an item isn't
    /// lost if the app exits before writing it to the clipboard.
    func shouldApply(
        docId: String? = nil,
        content: String,
        timestamp: Date?,
        now: Date = Date()
    ) -> Bool {
        let contentDigest = Self.digest(for: content)
        lock.lock()
        defer { lock.unlock() }

        pruneExpired(relativeTo: now)

        if let docId, !docId.isEmpty, docId == defaults.string(forKey: Self.lastDocIdKey) {
            return false
        }

        if let timestamp {
            // Already handled, or older than something already handled.
            let seconds = timestamp.timeIntervalSince1970
            guard seconds > defaults.double(forKey: Self.watermarkKey) else { return false }

            // The user has copied something on the Mac since this item was uploaded. A copy
            // time in the future means the Mac's clock was set back, so it can't be trusted.
            // A small skew tolerance avoids dropping brand-new phone copies when the Mac's
            // clock runs slightly ahead of Firestore server time.
            let lastMacCopy = defaults.double(forKey: Self.lastMacCopyKey)
            if seconds + clockSkewTolerance < lastMacCopy, lastMacCopy <= now.timeIntervalSince1970 {
                saveHandled(docId: docId, timestamp: timestamp)
                return false
            }
        }

        // The phone is sending back something that was just copied on the Mac.
        let isEcho = recentMacDigests.contains {
            $0.digest == contentDigest && now.timeIntervalSince($0.date) <= Self.echoWindow
        }
        if isEcho { saveHandled(docId: docId, timestamp: timestamp) }
        return !isEcho
    }

    /// Records that an accepted item needs no further work, so it is never applied again.
    /// Call this after the clipboard has been written.
    func markHandled(docId: String? = nil, timestamp: Date?) {
        lock.lock()
        defer { lock.unlock() }
        saveHandled(docId: docId, timestamp: timestamp)
    }

    /// Removes echo digests older than `echoWindow`. Caller must hold `lock`.
    private func pruneExpired(relativeTo referenceDate: Date) {
        recentMacDigests.removeAll { referenceDate.timeIntervalSince($0.date) > Self.echoWindow }
    }

    /// Moves the watermark forward, never back, and records the handled document ID.
    /// The caller must hold `lock`.
    private func saveHandled(docId: String?, timestamp: Date?) {
        if let docId, !docId.isEmpty {
            defaults.set(docId, forKey: Self.lastDocIdKey)
        }
        guard let seconds = timestamp?.timeIntervalSince1970,
              seconds > defaults.double(forKey: Self.watermarkKey) else { return }
        defaults.set(seconds, forKey: Self.watermarkKey)
    }

    private static func digest(for text: String) -> Data {
        Data(SHA256.hash(data: Data(text.utf8)))
    }
}
