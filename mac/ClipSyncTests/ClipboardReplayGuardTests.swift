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
}
