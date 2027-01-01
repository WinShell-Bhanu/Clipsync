import XCTest
@testable import ClipSync

final class TransferReconciliationProtocolTests: XCTestCase {
    private let keyHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private let pairingId = "pair_test_1234"

    func testRoundTripOutOfOrderChunking() {
        let msg = TransferReconciliationMessage(
            op: TransferReconciliationConstants.opTransferEvent,
            rid: "req-1",
            sessionId: "sess-1",
            event: TransferReconciliationConstants.eventCancel,
            transfer: TransferReconciliationAuthState(
                transferId: "tx-1",
                direction: "send",
                state: TransferReconciliationConstants.stateCancelled,
                stateVersion: 7,
                durableOffset: 1024,
                totalSize: 4096,
                progress: 0.25,
                fileName: "demo.mp4"
            ),
            transferId: "tx-1",
            stateVersion: 7
        )

        guard let frames = TransferReconciliationCodec.encodeFrames(
            message: msg,
            keyHex: keyHex,
            pairingId: pairingId,
            maxPacketBytes: 120
        ) else {
            return XCTFail("Failed encoding reconciliation frames")
        }

        let reassembler = TransferReconciliationReassembler()
        var joined: String?
        for raw in frames.reversed() {
            guard let frame = TransferReconciliationCodec.parseOuterFrame(raw) else {
                return XCTFail("Failed parsing outer frame")
            }
            if let out = reassembler.ingest(frame) {
                joined = out
            }
        }
        guard let joined,
              let decoded = TransferReconciliationCodec.decodeMessage(
                  sealedBase64: joined,
                  keyHex: keyHex,
                  pairingId: pairingId
              ) else {
            return XCTFail("Failed decoding reassembled message")
        }

        XCTAssertEqual(decoded.rid, "req-1")
        XCTAssertEqual(decoded.transfer?.transferId, "tx-1")
        XCTAssertEqual(decoded.transfer?.stateVersion, 7)
        XCTAssertEqual(decoded.transfer?.state, TransferReconciliationConstants.stateCancelled)
    }

    func testConflictResolutionRules() {
        let activeV5 = TransferReconciliationAuthState(transferId: "tx-1", state: TransferReconciliationConstants.stateActive, stateVersion: 5)
        let pausedV4 = TransferReconciliationAuthState(transferId: "tx-1", state: TransferReconciliationConstants.statePausedUser, stateVersion: 4)
        let pausedV6 = TransferReconciliationAuthState(transferId: "tx-1", state: TransferReconciliationConstants.statePausedUser, stateVersion: 6)
        let cancelledV1 = TransferReconciliationAuthState(transferId: "tx-1", state: TransferReconciliationConstants.stateCancelled, stateVersion: 1)

        XCTAssertEqual(TransferReconciliationCodec.resolveConflict(local: activeV5, incoming: pausedV4), .keepLocal)
        XCTAssertEqual(TransferReconciliationCodec.resolveConflict(local: activeV5, incoming: pausedV6), .applyIncoming)
        XCTAssertEqual(TransferReconciliationCodec.resolveConflict(local: activeV5, incoming: cancelledV1), .applyIncoming)
        XCTAssertEqual(TransferReconciliationCodec.resolveConflict(local: cancelledV1, incoming: activeV5), .keepLocal)
    }
}
