// ClipboardReplayGuardTests.swift
// Compiles ClipboardReplayGuard.swift directly, so the tests run without launching the app.

import XCTest

nonisolated final class ClipboardReplayGuardTests: XCTestCase {
    private let suiteName = "ClipboardReplayGuardTests"
    private var defaults: UserDefaults!
    private let start = Date(timeIntervalSince1970: 1_800_000_000)

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: suiteName)
        defaults.removePersistentDomain(forName: suiteName)
    }

    override func tearDown() {
        defaults.removePersistentDomain(forName: suiteName)
        super.tearDown()
    }

    /// A new guard on the same defaults behaves like the app after a restart.
    private func makeGuard() -> ClipboardReplayGuard {
        ClipboardReplayGuard(defaults: defaults)
    }

    private func time(_ seconds: TimeInterval) -> Date {
        start.addingTimeInterval(seconds)
    }

    func testHandledItemIsNotAppliedAgain() {
        let replayGuard = makeGuard()
        XCTAssertTrue(replayGuard.shouldApply(content: "phone", timestamp: time(0), now: time(1)))
        replayGuard.markHandled(timestamp: time(0))

        XCTAssertFalse(replayGuard.shouldApply(content: "phone", timestamp: time(0), now: time(60)))
        XCTAssertFalse(makeGuard().shouldApply(content: "phone", timestamp: time(0), now: time(60)))
        XCTAssertTrue(replayGuard.shouldApply(content: "newer", timestamp: time(61), now: time(62)))
    }

    func testAcceptedItemSurvivesExitBeforeClipboardWrite() {
        XCTAssertTrue(makeGuard().shouldApply(content: "phone", timestamp: time(0), now: time(1)))
        // The app exits here, before markHandled.
        XCTAssertTrue(makeGuard().shouldApply(content: "phone", timestamp: time(0), now: time(5)))
    }

    func testItemOlderThanMacCopyIsRejected() {
        let replayGuard = makeGuard()
        replayGuard.noteMacCopy(at: time(10))
        XCTAssertFalse(replayGuard.shouldApply(content: "phone", timestamp: time(0), now: time(11)))
        XCTAssertTrue(replayGuard.shouldApply(content: "newer", timestamp: time(20), now: time(21)))
    }

    func testMacCopyIsRememberedAfterRestart() {
        makeGuard().noteMacCopy(at: time(10))
        XCTAssertFalse(makeGuard().shouldApply(content: "phone", timestamp: time(0), now: time(11)))
    }

    func testMacCopyTimeInTheFutureIsIgnored() {
        makeGuard().noteMacCopy(at: time(3600))
        XCTAssertTrue(makeGuard().shouldApply(content: "phone", timestamp: time(0), now: time(1)))
    }

    func testEchoStaysRejectedAfterEchoWindow() {
        let replayGuard = makeGuard()
        replayGuard.noteMacCopy(at: time(0))
        replayGuard.noteMacText("mac", at: time(0))
        XCTAssertFalse(replayGuard.shouldApply(content: "mac", timestamp: time(5), now: time(6)))

        let later = time(5 + ClipboardReplayGuard.echoWindow * 2)
        XCTAssertFalse(replayGuard.shouldApply(content: "mac", timestamp: time(5), now: later))
    }

    func testMarkingAnOlderItemDoesNotReviveANewerOne() {
        let replayGuard = makeGuard()
        replayGuard.markHandled(timestamp: time(10))
        replayGuard.markHandled(timestamp: time(5))
        XCTAssertFalse(replayGuard.shouldApply(content: "phone", timestamp: time(10), now: time(11)))
    }

    func testSameDocIdIsRejectedEvenWithoutTimestamp() {
        let replayGuard = makeGuard()
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-1", content: "otp", timestamp: nil, now: time(1)))
        replayGuard.markHandled(docId: "doc-1", timestamp: nil)

        XCTAssertFalse(replayGuard.shouldApply(docId: "doc-1", content: "otp", timestamp: nil, now: time(60)))
        XCTAssertFalse(makeGuard().shouldApply(docId: "doc-1", content: "otp", timestamp: nil, now: time(60)))
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-2", content: "new-otp", timestamp: nil, now: time(61)))
    }

    func testSmallClockSkewAheadDoesNotDropBrandNewPhoneCopy() {
        let replayGuard = makeGuard()
        replayGuard.noteMacCopy(at: time(10))
        // Server timestamp is 2s behind the Mac's local clock (within the 5s tolerance).
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-fresh", content: "fresh", timestamp: time(8), now: time(12)))
    }

    func testRecentMacTextCapDropsOldestEntries() {
        let replayGuard = makeGuard()
        // Record 70 entries; cap is 64 so the oldest ("item-0") should be evicted.
        for i in 0..<70 {
            replayGuard.noteMacText("item-\(i)", at: time(0))
        }
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-evicted", content: "item-0", timestamp: time(1), now: time(2)))
        XCTAssertFalse(replayGuard.shouldApply(docId: "doc-recent", content: "item-69", timestamp: time(1), now: time(2)))
    }

    func testExpiredEchoDoesNotBlockNewCopyWithSameText() {
        let replayGuard = makeGuard()
        replayGuard.noteMacText("same", at: time(0))
        let afterWindow = time(ClipboardReplayGuard.echoWindow + 10)
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-later", content: "same", timestamp: afterWindow, now: afterWindow.addingTimeInterval(1)))
    }

    func testIdenticalReCopyWithNewDocIdAndNewerTimestampIsApplied() {
        let replayGuard = makeGuard()
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-1", content: "hello", timestamp: time(10), now: time(11)))
        replayGuard.markHandled(docId: "doc-1", timestamp: time(10))

        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-2", content: "hello", timestamp: time(20), now: time(21)))
    }

    func testUnicodeAndWhitespaceContentEchoDetection() {
        let replayGuard = makeGuard()
        let unicode = "🔐 ClipSync — 日本語 тест"
        replayGuard.noteMacText(unicode, at: time(0))
        XCTAssertFalse(replayGuard.shouldApply(docId: "doc-uni", content: unicode, timestamp: time(5), now: time(6)))
        XCTAssertTrue(replayGuard.shouldApply(docId: "doc-other", content: unicode + "!", timestamp: time(7), now: time(8)))
    }
}
