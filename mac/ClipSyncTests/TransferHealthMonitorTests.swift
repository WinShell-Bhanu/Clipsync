import XCTest
@testable import ClipSync

final class TransferHealthMonitorTests: XCTestCase {
    func testGenuineResumedProgressAndSlowLinkAlert() {
        let monitor = TransferHealthMonitor()
        var now: TimeInterval = 1_000.0
        var firedProgressId: String?
        var alert: TransferHealthMonitor.LowSpeedAlert?

        monitor.clockSeconds = { now }
        monitor.onGenuineResumedProgress = { firedProgressId = $0 }
        monitor.onLowSpeedAlert = { alert = $0 }

        let twentyMiB: Int64 = 20 * 1024 * 1024
        monitor.startSession(transferId: "tx-1", fileName: "clip.mov", direction: "send", totalBytes: twentyMiB)

        monitor.recordBytesDelta(transferId: "tx-1", deltaBytes: 64 * 1024)
        XCTAssertNil(firedProgressId)
        monitor.recordBytesDelta(transferId: "tx-1", deltaBytes: 64 * 1024)
        XCTAssertEqual(firedProgressId, "tx-1")

        now += 10.0
        monitor.recordBytesDelta(transferId: "tx-1", deltaBytes: 40 * 1024)
        _ = monitor.evaluate(transferId: "tx-1")
        XCTAssertNil(alert)

        now += 13.0
        monitor.recordBytesDelta(transferId: "tx-1", deltaBytes: 300 * 1024)
        _ = monitor.evaluate(transferId: "tx-1")
        XCTAssertNotNil(alert)

        monitor.markContinueAnyway(transferId: "tx-1")
        XCTAssertTrue(monitor.hasContinueAnywayOverride(transferId: "tx-1"))
    }
}
