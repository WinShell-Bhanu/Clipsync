// BlePairingSessionManager.swift
// Manages the macOS side of the ephemeral P-256 ECDH + 6-digit SAS BLE pairing handshake.

import Combine
import CryptoKit
import Foundation

@MainActor
final class BlePairingSessionManager: ObservableObject {
    static let shared = BlePairingSessionManager()

    enum State: Equatable {
        case idle
        case advertising
        case awaitingConfirmation(
            sasCode: String,
            androidName: String,
            localConfirmed: Bool,
            remoteConfirmed: Bool
        )
        case paired(syncMode: String)
        case failed(String)

        var diagnosticLabel: String {
            switch self {
            case .idle: return "Idle"
            case .advertising: return "Advertising"
            case .awaitingConfirmation(_, _, let local, let remote):
                return "AwaitingConfirmation(local=\(local),remote=\(remote))"
            case .paired(let mode): return "Paired(\(mode))"
            case .failed(let reason): return "Failed(\(reason))"
            }
        }
    }

    @Published private(set) var state: State = .idle

    private struct ActiveSession {
        let sid: String
        let pairingId: String
        let syncMode: String
        let androidName: String
        let derivedKeys: BlePairingDerivedKeys
        var localConfirmed: Bool = false
        var remoteConfirmed: Bool = false
        var isFinalizing: Bool = false
    }

    private var isAcceptingPairing = false
    private var activeSession: ActiveSession?
    private var completedSid: String?
    private let reassembler = BlePairingChunkReassembler()
    private var confirmationTimeoutTask: Task<Void, Never>?

    private init() {
        wireCallbacks()
    }

    // MARK: - Lifecycle

    func beginPairingSession() {
        cancelTimeout()
        reassembler.reset()
        activeSession = nil
        completedSid = nil
        isAcceptingPairing = true

        // Clear any stale half-finished pairing so the new BLE session starts cleanly.
        if PairingManager.shared.isPaired && !PairingManager.shared.isSetupComplete {
            PairingManager.shared.unpair()
        }

        wireCallbacks()
        WakeupReceiver.shared.setPairingSessionActive(true)
        state = .advertising
        WakeupReceiver.shared.start()
        ClipSyncServer.shared.start()

        BlePairingLog.event(
            "PAIRING_GATT_READY",
            sid: nil,
            state: state.diagnosticLabel,
            ok: true
        )
    }

    func endPairingScreen() {
        isAcceptingPairing = false
        WakeupReceiver.shared.setPairingSessionActive(false)
        if case .paired = state {
            return
        }
        cancelTimeout()
        activeSession = nil
        reassembler.reset()
        if case .awaitingConfirmation = state {
            state = .idle
        }
    }

    func confirmPairing() {
        guard case .awaitingConfirmation = state,
              var session = activeSession else {
            BlePairingLog.event(
                "PAIRING_SAS_CONFIRMED_LOCAL",
                sid: activeSession?.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "confirmPairing called with no active awaitingConfirmation session"
            )
            return
        }
        guard !session.localConfirmed, !session.isFinalizing else { return }

        BlePairingLog.event(
            "PAIRING_SAS_CONFIRMED_LOCAL",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )

        let tag = BlePairingProtocol.computeMacConfirmTag(
            confirmKey: session.derivedKeys.confirmKey,
            sid: session.sid
        )
        let sent = sendPacket([
            "t": BlePairingProtocolConstants.packetType,
            "op": "confirm",
            "sid": session.sid,
            "mac": tag
        ])
        guard sent else {
            BlePairingLog.event(
                "PAIRING_HMAC_SENT",
                sid: session.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Failed to transmit Mac HMAC confirmation over BLE"
            )
            fail("Could not send confirmation over Bluetooth. Please try again.")
            return
        }

        BlePairingLog.event(
            "PAIRING_HMAC_SENT",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )

        session.localConfirmed = true
        activeSession = session

        if session.remoteConfirmed {
            finalizePairing(session)
        } else {
            state = .awaitingConfirmation(
                sasCode: session.derivedKeys.formattedSasCode,
                androidName: session.androidName,
                localConfirmed: true,
                remoteConfirmed: false
            )
        }
    }

    func cancelPairing(sendReject: Bool = true) {
        if sendReject, let session = activeSession {
            _ = sendPacket([
                "t": BlePairingProtocolConstants.packetType,
                "op": "reject",
                "sid": session.sid,
                "reason": "Cancelled on Mac"
            ])
        }
        cancelTimeout()
        let sid = activeSession?.sid
        activeSession = nil
        reassembler.reset()
        isAcceptingPairing = false
        WakeupReceiver.shared.setPairingSessionActive(false)
        state = .idle
        BlePairingLog.event(
            "PAIRING_CANCELLED_LOCAL",
            sid: sid,
            state: state.diagnosticLabel,
            ok: true
        )
    }

    // MARK: - Callback Wiring

    private func wireCallbacks() {
        WakeupReceiver.shared.onPairingPacketReceived = { [weak self] data in
            Task { @MainActor [weak self] in
                self?.handleIncomingPacket(data)
            }
        }
        WakeupReceiver.shared.onPairingDisconnected = { [weak self] in
            Task { @MainActor [weak self] in
                self?.handleDisconnect()
            }
        }
    }

    // MARK: - Packet Handling

    private func handleIncomingPacket(_ data: Data) {
        guard let assembled = reassembler.ingest(data) else {
            if let envelope = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
               (envelope["c"] as? Int) != 1 {
                BlePairingLog.event(
                    "PAIRING_PACKET_REASSEMBLY_FAILED",
                    sid: activeSession?.sid,
                    state: state.diagnosticLabel,
                    ok: false,
                    error: "Unchunked pairing frame rejected by reassembler"
                )
            }
            return
        }

        guard let json = try? JSONSerialization.jsonObject(with: assembled) as? [String: Any],
              let op = json["op"] as? String else {
            BlePairingLog.event(
                "PAIRING_PACKET_REASSEMBLY_FAILED",
                sid: activeSession?.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Reassembled pairing payload is not valid JSON or missing op"
            )
            return
        }

        switch op {
        case "hello":
            handleHello(json)
        case "confirm":
            handleConfirm(json)
        case "reject":
            handleReject(json)
        default:
            BlePairingLog.event(
                "PAIRING_INVALID_OP",
                sid: json["sid"] as? String ?? activeSession?.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Unknown pairing op '\(op)'"
            )
        }
    }

    private func handleHello(_ json: [String: Any]) {
        let incomingSid = json["sid"] as? String
        guard isAcceptingPairing else {
            BlePairingLog.event(
                "PAIRING_PUBLIC_KEY_RECEIVED",
                sid: incomingSid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Mac is not on the BLE pairing screen"
            )
            if let sid = incomingSid, !sid.isEmpty {
                _ = sendPacket([
                    "t": BlePairingProtocolConstants.packetType,
                    "op": "reject",
                    "sid": sid,
                    "reason": "Open the pairing screen on your Mac first and try again."
                ])
            }
            return
        }

        guard let sid = incomingSid, !sid.isEmpty,
              let androidPubB64 = json["apub"] as? String,
              let androidPubKey = BlePairingProtocol.importPublicKey(base64: androidPubB64) else {
            BlePairingLog.event(
                "PAIRING_PUBLIC_KEY_RECEIVED",
                sid: incomingSid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Malformed hello or invalid Android P-256 public key"
            )
            if let sid = incomingSid, !sid.isEmpty {
                _ = sendPacket([
                    "t": BlePairingProtocolConstants.packetType,
                    "op": "reject",
                    "sid": sid,
                    "reason": "Invalid pairing key from Android."
                ])
            }
            fail("Received invalid pairing key from Android. Please try again.")
            return
        }

        // Idempotent handling if Android retransmitted hello for the exact active session.
        if let existing = activeSession, existing.sid == sid {
            BlePairingLog.event(
                "PAIRING_PUBLIC_KEY_RECEIVED",
                sid: sid,
                state: state.diagnosticLabel,
                ok: true,
                error: "Ignored duplicate hello for active session"
            )
            return
        }

        BlePairingLog.event(
            "PAIRING_PUBLIC_KEY_RECEIVED",
            sid: sid,
            state: state.diagnosticLabel,
            ok: true
        )

        let androidNameRaw = (json["aname"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let androidName = androidNameRaw.isEmpty ? "Android Device" : androidNameRaw
        let macSyncMode = (UserDefaults.standard.string(forKey: "sync_mode") == "local") ? "local" : "hybrid"
        let region = UserDefaults.standard.string(forKey: "server_region") ?? RegionConfig.REGION_INDIA
        let macDeviceId = DeviceManager.shared.getDeviceId()
        let macName = DeviceManager.shared.getMacName()
        let pairingId = UUID().uuidString

        let macPrivKey = BlePairingProtocol.generateKeyPair()
        let macPubB64 = BlePairingProtocol.exportPublicKeyBase64(macPrivKey)
        let nonceB64 = BlePairingProtocol.generateNonceBase64(byteCount: 16)

        guard let sharedSecret = BlePairingProtocol.computeSharedSecret(
            privateKey: macPrivKey,
            peerPublicKey: androidPubKey
        ) else {
            BlePairingLog.event(
                "PAIRING_KEYS_DERIVED",
                sid: sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "ECDH shared secret computation failed"
            )
            fail("Could not derive pairing key. Please retry.")
            return
        }

        let derived = BlePairingProtocol.deriveSessionKeys(
            sharedSecret: sharedSecret,
            macPubB64: macPubB64,
            androidPubB64: androidPubB64,
            nonceB64: nonceB64,
            sid: sid,
            pairingId: pairingId,
            macDeviceId: macDeviceId,
            region: region,
            syncMode: macSyncMode
        )

        BlePairingLog.event(
            "PAIRING_KEYS_DERIVED",
            sid: sid,
            state: state.diagnosticLabel,
            ok: true
        )

        activeSession = ActiveSession(
            sid: sid,
            pairingId: pairingId,
            syncMode: macSyncMode,
            androidName: androidName,
            derivedKeys: derived
        )

        let offerSent = sendPacket([
            "t": BlePairingProtocolConstants.packetType,
            "op": "offer",
            "sid": sid,
            "mpub": macPubB64,
            "nonce": nonceB64,
            "mid": macDeviceId,
            "mname": macName,
            "pid": pairingId,
            "reg": region,
            "mode": macSyncMode
        ])
        guard offerSent else {
            BlePairingLog.event(
                "PAIRING_PUBLIC_KEY_SENT",
                sid: sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Failed to transmit pairing offer over BLE"
            )
            fail("Could not send pairing offer over Bluetooth. Please try again.")
            return
        }

        BlePairingLog.event(
            "PAIRING_PUBLIC_KEY_SENT",
            sid: sid,
            state: state.diagnosticLabel,
            ok: true
        )

        state = .awaitingConfirmation(
            sasCode: derived.formattedSasCode,
            androidName: androidName,
            localConfirmed: false,
            remoteConfirmed: false
        )
        startConfirmationTimeout()
    }

    private func handleConfirm(_ json: [String: Any]) {
        guard let incomingSid = json["sid"] as? String else {
            BlePairingLog.event(
                "PAIRING_HMAC_RECEIVED",
                sid: activeSession?.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Confirm packet missing sid"
            )
            return
        }

        if incomingSid == completedSid {
            BlePairingLog.event(
                "PAIRING_HMAC_RECEIVED",
                sid: incomingSid,
                state: state.diagnosticLabel,
                ok: true,
                error: "Ignored duplicate confirm for already-completed session"
            )
            return
        }

        guard var session = activeSession,
              incomingSid == session.sid,
              let incomingMac = json["mac"] as? String else {
            BlePairingLog.event(
                "PAIRING_INVALID_SESSION",
                sid: incomingSid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Confirm packet sid mismatch or no active session"
            )
            return
        }

        BlePairingLog.event(
            "PAIRING_HMAC_RECEIVED",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )

        let expectedMac = BlePairingProtocol.computeAndroidConfirmTag(
            confirmKey: session.derivedKeys.confirmKey,
            sid: session.sid
        )

        guard BlePairingProtocol.constantTimeEquals(base64A: incomingMac, base64B: expectedMac) else {
            BlePairingLog.event(
                "PAIRING_HMAC_VERIFIED",
                sid: session.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Remote HMAC mismatch"
            )
            _ = sendPacket([
                "t": BlePairingProtocolConstants.packetType,
                "op": "reject",
                "sid": session.sid,
                "reason": "Verification mismatch"
            ])
            fail("Verification failed. Please retry.")
            return
        }

        BlePairingLog.event(
            "PAIRING_HMAC_VERIFIED",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )

        if session.remoteConfirmed {
            return
        }

        session.remoteConfirmed = true
        activeSession = session

        if session.localConfirmed {
            finalizePairing(session)
        } else {
            state = .awaitingConfirmation(
                sasCode: session.derivedKeys.formattedSasCode,
                androidName: session.androidName,
                localConfirmed: false,
                remoteConfirmed: true
            )
        }
    }

    private func handleReject(_ json: [String: Any]) {
        guard let session = activeSession else { return }
        guard let sid = json["sid"] as? String, sid == session.sid else {
            BlePairingLog.event(
                "PAIRING_INVALID_SESSION",
                sid: json["sid"] as? String,
                state: state.diagnosticLabel,
                ok: false,
                error: "Reject packet sid mismatch"
            )
            return
        }
        let reason = (json["reason"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let message = reason?.isEmpty == false ? reason! : "Pairing cancelled on Android."
        BlePairingLog.event(
            "PAIRING_REMOTE_REJECTED",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: false,
            error: message
        )
        fail(message)
    }

    private func handleDisconnect() {
        guard let session = activeSession else { return }
        if session.isFinalizing {
            return
        }
        if case .awaitingConfirmation = state {
            BlePairingLog.event(
                "PAIRING_BLE_DISCONNECTED",
                sid: session.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Bluetooth disconnected before confirmation finished"
            )
            fail("Bluetooth disconnected before confirmation finished.")
        }
    }

    // MARK: - Finalize & Helpers

    private func finalizePairing(_ session: ActiveSession) {
        if case .paired = state {
            return
        }
        if var current = activeSession {
            guard !current.isFinalizing else { return }
            current.isFinalizing = true
            activeSession = current
        }

        BlePairingLog.event(
            "PAIRING_FINALIZATION_STARTED",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )

        cancelTimeout()
        completedSid = session.sid
        activeSession = nil
        reassembler.reset()
        isAcceptingPairing = false
        WakeupReceiver.shared.setPairingSessionActive(false)

        let keySaved = KeychainHelper.setEncryptionKey(session.derivedKeys.aesKeyHex)
        guard keySaved else {
            BlePairingLog.event(
                "PAIRING_PERSISTENCE_FAILED",
                sid: session.sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Failed to save AES encryption key to Keychain"
            )
            fail("Could not save pairing encryption key. Please try again.")
            return
        }

        PairingManager.shared.completeBlePairing(
            pairingId: session.pairingId,
            androidDeviceName: session.androidName,
            syncMode: session.syncMode
        )

        state = .paired(syncMode: session.syncMode)
        BlePairingLog.event(
            "PAIRING_COMPLETED",
            sid: session.sid,
            state: state.diagnosticLabel,
            ok: true
        )
    }

    private func fail(_ message: String) {
        let sid = activeSession?.sid
        cancelTimeout()
        activeSession = nil
        reassembler.reset()
        state = .failed(message)
        BlePairingLog.event(
            "PAIRING_FAILED",
            sid: sid,
            state: state.diagnosticLabel,
            ok: false,
            error: message
        )
    }

    private func startConfirmationTimeout() {
        cancelTimeout()
        confirmationTimeoutTask = Task { @MainActor [weak self] in
            let ns = UInt64(BlePairingProtocolConstants.confirmationTimeoutSeconds * 1_000_000_000)
            try? await Task.sleep(nanoseconds: ns)
            guard !Task.isCancelled, let self, let session = self.activeSession else { return }
            BlePairingLog.event(
                "PAIRING_CONFIRMATION_TIMEOUT",
                sid: session.sid,
                state: self.state.diagnosticLabel,
                ok: false,
                error: "60s SAS confirmation timer expired"
            )
            _ = self.sendPacket([
                "t": BlePairingProtocolConstants.packetType,
                "op": "reject",
                "sid": session.sid,
                "reason": "Confirmation timed out"
            ])
            self.fail("Confirmation timed out. Please try again.")
        }
    }

    private func cancelTimeout() {
        confirmationTimeoutTask?.cancel()
        confirmationTimeoutTask = nil
    }

    @discardableResult
    private func sendPacket(_ dict: [String: Any]) -> Bool {
        let sid = dict["sid"] as? String ?? activeSession?.sid
        guard let raw = try? JSONSerialization.data(withJSONObject: dict, options: []) else {
            BlePairingLog.event(
                "PAIRING_PACKET_SEND_FAILED",
                sid: sid,
                state: state.diagnosticLabel,
                ok: false,
                error: "Failed to JSON-serialize packet"
            )
            return false
        }
        let maxBytes = WakeupReceiver.shared.maxNotifyPayloadBytes
        let frames = BlePairingProtocol.chunkPayload(raw, maxPayloadBytes: maxBytes)
        for frame in frames {
            if !WakeupReceiver.shared.pushPairingPacket(frame) {
                return false
            }
        }
        return true
    }
}
