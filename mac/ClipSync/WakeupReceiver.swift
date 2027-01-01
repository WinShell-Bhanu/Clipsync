// WakeupReceiver.swift
// The ONE and ONLY Mac-side BLE peripheral (GATT server) for ClipSync.
//
// This used to be two competing CBPeripheralManager instances:
//   - BLEAdvertiser (BLEDiscover.swift) -> served DeviceName (read)
//   - WakeupReceiver (this file)        -> served Wakeup (write)
// Both registered the SAME service UUID independently, which caused CoreBluetooth's
// per-process GATT database to have two owners fighting over one service. Android's
// GATT service-discovery could resolve against whichever registration "won" the race,
// silently missing the wakeup characteristic and leaving the Mac stuck on QRGen.swift.
//
// Fix: exactly one CBPeripheralManager, one CBMutableService, both characteristics
// added together, started once at app launch and never torn down mid-flow.

import Foundation
import CoreBluetooth
import Combine
import CryptoKit

class WakeupReceiver: NSObject, ObservableObject, CBPeripheralManagerDelegate {

    // MARK: - Constants
    static let shared = WakeupReceiver()

    /// Single ClipSync BLE Service UUID — must match BLEScanner.kt on Android.
    private let serviceUUID = CBUUID(string: "C11C5AC0-0001-1000-8000-00805F9B34FB")
    /// Readable — serves the Mac's device name during initial discovery.
    private let deviceNameCharUUID = CBUUID(string: "C11C5AC1-0001-1000-8000-00805F9B34FB")
    /// Writable — receives pairing_ack / wakeup pings from Android.
    private let wakeupCharUUID = CBUUID(string: "C11C5AC2-0001-1000-8000-00805F9B34FB")
    /// Notify — Mac pushes text/file signals to Android (Mac→Android path).
    private let sendRequestCharUUID = CBUUID(string: "C11C5AC3-0001-1000-8000-00805F9B34FB")
    private let bleQueue = DispatchQueue(label: "com.clipsync.ble")
    private let bleQueueKey = DispatchSpecificKey<UInt8>()
    private let maxPendingNotifications = 128

    // MARK: - State
    @Published var lastPing: WakeupPayload? = nil
    @Published var isReady = false
    @Published private(set) var isAndroidSubscribed = false
    @Published private(set) var bluetoothState: CBManagerState = .unknown

    /// Fired once Android successfully reads the DeviceName characteristic —
    /// replaces BLEAdvertiser.onDeviceConnected from the old dual-manager design.
    var onDeviceConnected: (() -> Void)?

    /// Fired on main queue when a shared-settings protocol frame (`type == "ss"`) arrives.
    var onSettingsPacketReceived: ((Data) -> Void)?

    /// Fired on main queue when a BLE pairing protocol frame (`t == "bp"`) arrives.
    var onPairingPacketReceived: ((Data) -> Void)?

    /// Fired on main queue when all subscribed Android centrals disconnect or Bluetooth turns off.
    var onAndroidDisconnected: (() -> Void)?

    /// Separate disconnect callback for BLE pairing so it never overwrites MacSettingsStore's callback.
    var onPairingDisconnected: (() -> Void)?

    /// Effective per-notification payload limit across all active subscribed centrals.
    var maxNotifyPayloadBytes: Int {
        performOnBleQueue {
            if let minMax = subscribedCentrals.map(\.maximumUpdateValueLength).min() {
                return max(20, minMax)
            }
            return 180
        }
    }

    /// Last Android IP received from a wakeup ping — used by Mac for initiating TCP to Android.
    private(set) var lastAndroidIp: String? = nil
    private var lastAndroidIpDate: Date? = nil

    private struct QueuedNotification {
        let payload: Data
        let targetCentralId: UUID?
    }

    private var peripheralManager: CBPeripheralManager?
    private var deviceNameCharacteristic: CBMutableCharacteristic?
    private var wakeupCharacteristic: CBMutableCharacteristic?
    private var sendRequestCharacteristic: CBMutableCharacteristic?
    private var subscribedCentrals: [CBCentral] = []
    private var activePairingCentralId: UUID? = nil
    private var isPairingActiveFlag = false
    private var pendingNotifications: [QueuedNotification] = []
    private var hasAddedService = false

    private override init() {
        super.init()
        bleQueue.setSpecific(key: bleQueueKey, value: 1)
    }

    /// Returns Android's IP if it was seen within the last 2 minutes, otherwise nil.
    func getFreshAndroidIp() -> String? {
        performOnBleQueue {
            guard let ip = lastAndroidIp, let date = lastAndroidIpDate else { return nil }
            return Date().timeIntervalSince(date) < 120 ? ip : nil
        }
    }

    /// Dynamically builds the JSON payload served when Android reads the DeviceName characteristic.
    /// Format: {"name": "Bunty's MacBook", "ip": "192.168.x.x", "port": 8765}
    private func buildDeviceInfoJSON() -> Data {
        let name = Host.current().localizedName ?? "Mac"
        let ip = localIPv4Address ?? ""
        let port = ClipSyncServer.shared.dynamicPort
        let payload: [String: Any] = ["name": name, "ip": ip, "port": port, "queue_batch_v1": true]
        return (try? JSONSerialization.data(withJSONObject: payload)) ?? Data()
    }

    struct LocalInterfaceInfo: Equatable {
        let ip: String
        let netmask: String?
        let interfaceName: String
    }

    /// Returns true only for RFC 1918 private LAN/hotspot IPv4 addresses.
    /// Excludes 192.0.0.x (464XLAT / CLAT), loopback, link-local, and carrier CGNAT.
    static func isPrivateLanIPv4(_ ip: String) -> Bool {
        let parts = ip.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4, parts.allSatisfy({ (0...255).contains($0) }) else { return false }
        let a = parts[0], b = parts[1]
        if a == 10 { return true }
        if a == 172 && (16...31).contains(b) { return true }
        if a == 192 && b == 168 { return true }
        return false
    }

    static func ipv4ToUInt32(_ ip: String) -> UInt32? {
        let parts = ip.split(separator: ".").compactMap { UInt32($0) }
        guard parts.count == 4, parts.allSatisfy({ $0 <= 255 }) else { return nil }
        return (parts[0] << 24) | (parts[1] << 16) | (parts[2] << 8) | parts[3]
    }

    /// Checks whether two IPv4 addresses belong to the same local subnet (using interface netmask, or /24 fallback).
    static func isSameLocalSubnet(_ ipA: String, _ ipB: String, netmask: String? = nil) -> Bool {
        guard let a = ipv4ToUInt32(ipA), let b = ipv4ToUInt32(ipB) else { return false }
        let mask = netmask.flatMap(ipv4ToUInt32) ?? 0xFFFF_FF00
        return (a & mask) == (b & mask)
    }

    private func formatIPv4(_ addrPtr: UnsafeMutablePointer<sockaddr>?) -> String? {
        guard let address = addrPtr, address.pointee.sa_family == UInt8(AF_INET) else { return nil }
        var hostname = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        let result = getnameinfo(
            address,
            socklen_t(address.pointee.sa_len),
            &hostname,
            socklen_t(hostname.count),
            nil,
            0,
            NI_NUMERICHOST
        )
        guard result == 0 else { return nil }
        let ip = String(cString: hostname)
        return ip.isEmpty ? nil : ip
    }

    /// Returns the Mac's current Wi-Fi/LAN IPv4 address & netmask, or nil if not on a private LAN/hotspot.
    private func getLocalWifiInterfaceInfo() -> LocalInterfaceInfo? {
        var preferred: [LocalInterfaceInfo] = []
        var fallback: [LocalInterfaceInfo] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>? = nil
        guard getifaddrs(&ifaddr) == 0 else { return nil }
        defer { freeifaddrs(ifaddr) }
        var ptr = ifaddr
        while let current = ptr {
            let iface = current.pointee
            if Int32(iface.ifa_flags) & IFF_UP != 0,
               Int32(iface.ifa_flags) & IFF_LOOPBACK == 0,
               let ip = formatIPv4(iface.ifa_addr),
               Self.isPrivateLanIPv4(ip) {
                let name = String(cString: iface.ifa_name)
                let netmask = formatIPv4(iface.ifa_netmask)
                let info = LocalInterfaceInfo(ip: ip, netmask: netmask, interfaceName: name)
                if name == "en0" {
                    preferred.insert(info, at: 0)
                } else if name.hasPrefix("en") {
                    preferred.append(info)
                } else if !name.hasPrefix("awdl") &&
                            !name.hasPrefix("llw") &&
                            !name.hasPrefix("utun") &&
                            !name.hasPrefix("ipsec") &&
                            !name.hasPrefix("pdp") &&
                            !name.hasPrefix("clat") {
                    fallback.append(info)
                }
            }
            ptr = iface.ifa_next
        }
        return preferred.first ?? fallback.first
    }

    var localInterfaceInfo: LocalInterfaceInfo? {
        getLocalWifiInterfaceInfo()
    }

    var localIPv4Address: String? {
        getLocalWifiInterfaceInfo()?.ip
    }

    // MARK: - Start / Stop

    /// Idempotent — safe to call multiple times (from PairingManager, QRGenScreen,
    /// BLEDiscover, etc). Only creates the peripheral manager once; subsequent calls
    /// are no-ops if already running, and re-advertise if the manager exists but
    /// advertising was stopped.
    func start() {
        performOnBleQueue {
            if peripheralManager == nil {
                // Triggers the one-time system Bluetooth permission dialog on first run.
                peripheralManager = CBPeripheralManager(
                    delegate: self,
                    queue: bleQueue,
                    options: [CBPeripheralManagerOptionShowPowerAlertKey: true]
                )
                return
            }

            if peripheralManager?.state == .poweredOn, let peripheralManager {
                addServiceIfNeeded(peripheralManager)
                startAdvertisingIfNeeded()
            }
        }
    }

    /// Stops advertising but keeps the peripheral manager and service registered.
    /// We deliberately do NOT call removeAllServices() here — tearing the service
    /// down and re-adding it is exactly the race condition that caused this bug.
    /// Only call stop() on full app teardown / explicit unpair, never mid-onboarding.
    func stop() {
        performOnBleQueue {
            peripheralManager?.stopAdvertising()
            DispatchQueue.main.async { self.isReady = false }
        }
    }

    func setPairingSessionActive(_ active: Bool) {
        performOnBleQueue {
            isPairingActiveFlag = active
            if !active {
                activePairingCentralId = nil
                pendingNotifications.removeAll { $0.targetCentralId != nil }
            }
        }
    }

    private func pairingTargetCentralLocked() -> CBCentral? {
        if let id = activePairingCentralId,
           let match = subscribedCentrals.first(where: { $0.identifier == id }) {
            return match
        }
        return subscribedCentrals.last
    }

    // MARK: - CBPeripheralManagerDelegate

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        let state = peripheral.state
        DispatchQueue.main.async { self.bluetoothState = state }
        switch state {
        case .poweredOn:
            addServiceIfNeeded(peripheral)
        case .unauthorized, .poweredOff:
            performOnBleQueue {
                subscribedCentrals.removeAll()
                activePairingCentralId = nil
                pendingNotifications.removeAll()
            }
            BlePairingLog.event(
                "PAIRING_BLE_DISCONNECTED",
                state: "bt_\(state.rawValue)",
                ok: false,
                error: "Bluetooth unavailable (state=\(state.rawValue))"
            )
            DispatchQueue.main.async {
                self.isReady = false
                self.isAndroidSubscribed = false
                self.onAndroidDisconnected?()
                self.onPairingDisconnected?()
            }
        default:
            break
        }
    }

    private func addServiceIfNeeded(_ peripheral: CBPeripheralManager) {
        guard !hasAddedService else {
            startAdvertisingIfNeeded()
            return
        }


        let deviceNameChar = CBMutableCharacteristic(
            type: deviceNameCharUUID,
            properties: [.read],
            value: nil,
            permissions: [.readable]
        )
        deviceNameCharacteristic = deviceNameChar

        let wakeupChar = CBMutableCharacteristic(
            type: wakeupCharUUID,
            properties: [.write, .writeWithoutResponse],
            value: nil,
            permissions: [.writeable]
        )
        wakeupCharacteristic = wakeupChar

        // Mac→Android push characteristic: Android subscribes once and receives
        // notify events whenever Mac calls pushToAndroid().
        let sendRequestChar = CBMutableCharacteristic(
            type: sendRequestCharUUID,
            properties: [.notify, .indicate],
            value: nil,
            permissions: []
        )
        sendRequestCharacteristic = sendRequestChar

        // All three characteristics on ONE service, added ONCE.
        let service = CBMutableService(type: serviceUUID, primary: true)
        service.characteristics = [deviceNameChar, wakeupChar, sendRequestChar]
        peripheral.add(service)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        if let error {
            BlePairingLog.event(
                "PAIRING_GATT_READY",
                state: "service_add_failed",
                ok: false,
                error: error.localizedDescription
            )
            return
        }

        hasAddedService = true
        BlePairingLog.event("PAIRING_GATT_READY", state: "service_added", ok: true)
        startAdvertisingIfNeeded()
    }

    private func startAdvertisingIfNeeded() {
        guard let peripheral = peripheralManager, hasAddedService else { return }

        let macName = Host.current().localizedName ?? "ClipSync"
        peripheral.startAdvertising([
            CBAdvertisementDataServiceUUIDsKey: [serviceUUID],
            CBAdvertisementDataLocalNameKey: macName
        ])
        DispatchQueue.main.async { self.isReady = true }
    }

    /// Android connected and issued a GATT read on the DeviceName characteristic.
    /// Now serves a JSON payload containing the Mac's name AND current Wi-Fi IP,
    /// so Android can extract the IP and use it for TCP without mDNS discovery.
    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == deviceNameCharUUID else {
            peripheral.respond(to: request, withResult: .attributeNotFound)
            return
        }

        let value = buildDeviceInfoJSON()
        guard request.offset <= value.count else {
            peripheral.respond(to: request, withResult: .invalidOffset)
            return
        }

        request.value = value.subdata(in: request.offset..<value.count)
        peripheral.respond(to: request, withResult: .success)
    }

    /// Called when Android writes to the Wakeup characteristic (pairing_ack, handshake,
    /// pairing protocol frames, or a real transfer wakeup ping).
    func peripheralManager(
        _ peripheral: CBPeripheralManager,
        didReceiveWrite requests: [CBATTRequest]
    ) {
        guard let firstReq = requests.first else { return }

        guard requests.allSatisfy({ $0.characteristic.uuid == wakeupCharUUID }) else {
            peripheral.respond(to: firstReq, withResult: .attributeNotFound)
            return
        }

        let isPreparedLongWrite = requests.count > 1 || requests.contains { $0.offset > 0 }
        let payloads: [(data: Data, central: CBCentral)]
        if isPreparedLongWrite {
            var assembled = Data()
            for req in requests.sorted(by: { $0.offset < $1.offset }) {
                guard let chunk = req.value else { continue }
                if req.offset == assembled.count {
                    assembled.append(chunk)
                } else if req.offset < assembled.count {
                    let end = req.offset + chunk.count
                    if end > assembled.count {
                        assembled.append(Data(repeating: 0, count: end - assembled.count))
                    }
                    assembled.replaceSubrange(req.offset..<end, with: chunk)
                } else {
                    assembled.append(Data(repeating: 0, count: req.offset - assembled.count))
                    assembled.append(chunk)
                }
            }
            payloads = assembled.isEmpty ? [] : [(assembled, firstReq.central)]
        } else {
            payloads = requests.compactMap { req in
                guard let value = req.value, !value.isEmpty else { return nil }
                return (value, req.central)
            }
        }

        for (data, central) in payloads {
            processIncomingWritePayload(data, from: central)
        }

        if firstReq.characteristic.properties.contains(.write) {
            peripheral.respond(to: firstReq, withResult: .success)
        }
    }

    private func processIncomingWritePayload(_ data: Data, from central: CBCentral) {
        let json: [String: Any]
        do {
            guard let parsed = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
                BlePairingLog.event(
                    "PAIRING_PACKET_REASSEMBLY_FAILED",
                    state: "incoming_write",
                    ok: false,
                    error: "Write payload is not a JSON object (bytes=\(data.count))"
                )
                return
            }
            json = parsed
        } catch {
            BlePairingLog.event(
                "PAIRING_PACKET_REASSEMBLY_FAILED",
                state: "incoming_write",
                ok: false,
                error: "Malformed JSON write (bytes=\(data.count)): \(error.localizedDescription)"
            )
            return
        }

        if let type = json["type"] as? String, type == "ss" {
            DispatchQueue.main.async { self.onSettingsPacketReceived?(data) }
            return
        }

        if let t = json["t"] as? String, t == TransferReconciliationConstants.frameType {
            TransferReconciliationManager.shared.handleIncomingFrame(data)
            return
        }

        if let t = json["t"] as? String, t == BlePairingProtocolConstants.packetType {
            activePairingCentralId = central.identifier
            if !subscribedCentrals.contains(where: { $0.identifier == central.identifier }) {
                subscribedCentrals.append(central)
            }
            DispatchQueue.main.async { self.onPairingPacketReceived?(data) }
            return
        }

        if let type = json["type"] as? String, type == "pair" {
            DispatchQueue.main.async { self.onDeviceConnected?() }
            return
        }

        let isPaired = PairingManager.shared.isPaired
            && (PairingManager.shared.pairingId?.isEmpty == false)
            && (KeychainHelper.getEncryptionKey()?.count == 64)

        let effectiveJson: [String: Any]
        if let t = json["t"] as? String, t == "bc" {
            guard let decryptedData = Self.unwrapControlEnvelope(json),
                  let parsed = (try? JSONSerialization.jsonObject(with: decryptedData)) as? [String: Any] else {
                BlePairingLog.event(
                    "BLE_CTRL_AUTH_FAILED",
                    state: "incoming_write",
                    ok: false,
                    error: "Rejected invalid or unauthenticated BLE control envelope"
                )
                return
            }
            effectiveJson = parsed
        } else if isPaired {
            // Once paired, reject unauthenticated plaintext control writes.
            BlePairingLog.event(
                "BLE_CTRL_REJECTED_PLAINTEXT",
                state: "incoming_write",
                ok: false,
                error: "Rejected unauthenticated plaintext BLE write while paired"
            )
            return
        } else {
            effectiveJson = json
        }

        let androidIp = effectiveJson["ip"] as? String ?? ""
        let ping = WakeupPayload(
            ip: androidIp,
            port: effectiveJson["p"] as? Int ?? 8765,
            payloadSize: effectiveJson["s"] as? Int64 ?? 0,
            payloadType: effectiveJson["t"] as? String ?? "text",
            directPayload: effectiveJson["d"] as? String,
            battery: effectiveJson["b"] as? Int,
            network: effectiveJson["n"] as? String,
            deviceName: effectiveJson["dev"] as? String,
            isDiagnostic: effectiveJson["diagnostic"] as? Bool ?? false
        )

        if ping.isDiagnostic {
            self.pushToAndroid(json: ["diagnostic_ack": true])
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: NSNotification.Name("DiagnosticPingReceived"), object: nil)
            }
            return
        }

        if let devName = ping.deviceName {
            DispatchQueue.main.async {
                if self.shouldUpdatePairedDeviceName(current: PairingManager.shared.pairedDeviceName, incoming: devName) {
                    PairingManager.shared.pairedDeviceName = devName
                    UserDefaults.standard.set(devName, forKey: "paired_device_name")
                }
            }
        }

        // Cache Android's IP for Mac-initiated transfers (2-min freshness window)
        if !androidIp.isEmpty {
            let previousIp = self.lastAndroidIp
            self.lastAndroidIp = androidIp
            self.lastAndroidIpDate = Date()
            if previousIp != androidIp {
                ClipSyncServer.shared.noteAndroidIpUpdated(androidIp)
            }
        }

        DispatchQueue.main.async {
            self.lastPing = ping

            if ping.payloadType == "transfer_choice", let choice = ping.directPayload {
                ClipSyncServer.shared.handleRemoteTransferChoice(choice)
            } else if ping.payloadType == "transfer_paused", let pausePayload = ping.directPayload {
                ClipSyncServer.shared.handleRemoteTransferPaused(pausePayload)
            } else if ping.payloadType == "transfer_queue_item", let queueUpdate = ping.directPayload {
                ClipSyncServer.shared.handleAndroidQueuedTransfer(queueUpdate)
            } else if ping.payloadType == "transfer_cancel", let transferId = ping.directPayload {
                ClipSyncServer.shared.handleRemoteTransferCancellation(transferId)
            } else if ping.payloadType == "resume_offset_query", let request = ping.directPayload {
                ClipSyncServer.shared.respondToResumeOffsetQuery(request)
            } else if ping.payloadType == "ip_probe" {
                if !ClipSyncServer.shared.isListening {
                    ClipSyncServer.shared.start()
                } else {
                    ClipSyncServer.shared.announceLocalRouteAfterAndroidProbe()
                }
            } else if let directData = ping.directPayload {
                ClipSyncServer.shared.handleDirectBLEPayload(
                    base64Encrypted: directData,
                    type: ping.payloadType
                )
            } else {
                if !ClipSyncServer.shared.isListening {
                    ClipSyncServer.shared.start()
                }
            }
        }
    }

    private func shouldUpdatePairedDeviceName(current: String, incoming: String) -> Bool {
        let trimmedIncoming = incoming.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedIncoming.isEmpty else { return false }
        if current.isEmpty || current == "Android Device" { return true }
        if current == trimmedIncoming { return false }

        let modelLike = current.range(
            of: #"^[A-Za-z]?\d{3,}[A-Za-z0-9-]*$"#,
            options: .regularExpression
        ) != nil
        let incomingLooksFriendly = trimmedIncoming.contains(" ") || trimmedIncoming.contains("'")
        return modelLike && incomingLooksFriendly
    }

    // MARK: - Subscription tracking

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        guard characteristic.uuid == sendRequestCharUUID else { return }
        subscribedCentrals.removeAll { $0.identifier == central.identifier }
        subscribedCentrals.append(central)
        if isPairingActiveFlag {
            activePairingCentralId = central.identifier
        }
        BlePairingLog.event(
            "PAIRING_NOTIFICATIONS_ENABLED",
            state: isPairingActiveFlag ? "pairing_active" : "idle",
            ok: true,
            error: "maxUpdateLen=\(central.maximumUpdateValueLength) subs=\(subscribedCentrals.count)"
        )
        let pairingActive = isPairingActiveFlag
        DispatchQueue.main.async {
            self.isAndroidSubscribed = true
        }
        if !pairingActive {
            ClipSyncServer.shared.androidBLESubscriptionDidRestore()
            TransferReconciliationManager.shared.onBleSubscribed()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        guard characteristic.uuid == sendRequestCharUUID else { return }
        let wasActivePairingCentral = (activePairingCentralId == central.identifier)
        subscribedCentrals.removeAll { $0.identifier == central.identifier }
        if wasActivePairingCentral {
            activePairingCentralId = nil
            pendingNotifications.removeAll { $0.targetCentralId == central.identifier }
        }
        let hasSubs = !subscribedCentrals.isEmpty
        if !hasSubs {
            pendingNotifications.removeAll()
        }
        BlePairingLog.event(
            "PAIRING_BLE_DISCONNECTED",
            state: hasSubs ? "other_subscribers_remain" : "unsubscribed",
            ok: !wasActivePairingCentral && hasSubs,
            error: wasActivePairingCentral ? "Active pairing central unsubscribed" : nil
        )
        DispatchQueue.main.async {
            self.isAndroidSubscribed = hasSubs
            if !hasSubs {
                self.onAndroidDisconnected?()
                self.onPairingDisconnected?()
            } else if wasActivePairingCentral {
                self.onPairingDisconnected?()
            }
        }
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        flushPendingNotifications(using: peripheral)
    }

    // MARK: - Mac → Android push

    /// Returns true if at least one Android central is subscribed to the SendRequest characteristic.
    var hasAndroidSubscriber: Bool {
        performOnBleQueue { !subscribedCentrals.isEmpty }
    }

    /// Pushes a pairing frame specifically to the active pairing central, refusing unsendable payloads.
    @discardableResult
    func pushPairingPacket(_ payload: Data) -> Bool {
        performOnBleQueue {
            guard let peripheral = peripheralManager,
                  let char = sendRequestCharacteristic,
                  let target = pairingTargetCentralLocked() else {
                BlePairingLog.event(
                    "PAIRING_PACKET_SEND_FAILED",
                    state: "push_pairing",
                    ok: false,
                    error: "No subscribed pairing central"
                )
                return false
            }
            guard payload.count <= target.maximumUpdateValueLength else {
                BlePairingLog.event(
                    "PAIRING_PACKET_SEND_FAILED",
                    state: "push_pairing",
                    ok: false,
                    error: "Payload \(payload.count)B exceeds central.maximumUpdateValueLength \(target.maximumUpdateValueLength)B"
                )
                return false
            }
            guard pendingNotifications.count < maxPendingNotifications else {
                BlePairingLog.event(
                    "PAIRING_PACKET_SEND_FAILED",
                    state: "push_pairing",
                    ok: false,
                    error: "Pending notification queue full"
                )
                return false
            }
            let targetList = [target]
            if pendingNotifications.isEmpty,
               peripheral.updateValue(payload, for: char, onSubscribedCentrals: targetList) {
                return true
            }
            pendingNotifications.append(QueuedNotification(payload: payload, targetCentralId: target.identifier))
            return true
        }
    }

    /// Maximum safe notification payload size across currently subscribed centrals (floor 20B).
    var effectiveNotifyPayloadLimit: Int {
        performOnBleQueue {
            subscribedCentrals.map(\.maximumUpdateValueLength).max() ?? 180
        }
    }

    /// Sends raw chunked `"tr"` transfer-reconciliation frames without re-wrapping in `"bc"`.
    @discardableResult
    func pushRawReconciliationFrames(_ frames: [Data]) -> Bool {
        performOnBleQueue {
            guard let peripheral = peripheralManager,
                  let char = sendRequestCharacteristic,
                  !subscribedCentrals.isEmpty else {
                return false
            }
            for frame in frames {
                guard pendingNotifications.count < maxPendingNotifications else { return false }
                let eligible = subscribedCentrals.filter { $0.maximumUpdateValueLength >= frame.count }
                guard !eligible.isEmpty else {
                    BlePairingLog.event(
                        "PAIRING_PACKET_SEND_FAILED",
                        state: "push_recon",
                        ok: false,
                        error: "Recon frame \(frame.count)B exceeds all subscribed centrals"
                    )
                    return false
                }
                if pendingNotifications.isEmpty,
                   peripheral.updateValue(frame, for: char, onSubscribedCentrals: eligible) {
                    continue
                }
                pendingNotifications.append(QueuedNotification(payload: frame, targetCentralId: eligible.first?.identifier))
            }
            return true
        }
    }

    /// Pushes [payload] to all subscribed Android centrals via BLE Notify.
    /// Automatically wraps non-`ss`/non-`bp`/non-`bc` JSON payloads in the authenticated
    /// AES-256-GCM `"bc"` envelope when paired (F-05).
    /// Returns true if delivered to CoreBluetooth or retained for backpressure retry.
    @discardableResult
    func pushToAndroid(_ payload: Data) -> Bool {
        let effectivePayload: Data
        if let json = (try? JSONSerialization.jsonObject(with: payload)) as? [String: Any],
           ((json["type"] as? String) == "ss" || (json["t"] as? String) == "bp" || (json["t"] as? String) == "bc") {
            effectivePayload = payload
        } else {
            let isPaired = PairingManager.shared.isPaired
                && (PairingManager.shared.pairingId?.isEmpty == false)
                && (KeychainHelper.getEncryptionKey()?.count == 64)
            if isPaired {
                guard let wrapped = Self.wrapControlEnvelope(payload) else {
                    BlePairingLog.event(
                        "BLE_CTRL_AUTH_FAILED",
                        state: "push_to_android",
                        ok: false,
                        error: "Failed to wrap outbound BLE control payload"
                    )
                    return false
                }
                effectivePayload = wrapped
            } else {
                effectivePayload = payload
            }
        }

        return performOnBleQueue {
            guard let peripheral = peripheralManager,
                  let char = sendRequestCharacteristic,
                  !subscribedCentrals.isEmpty else {
                return false
            }
            guard pendingNotifications.count < maxPendingNotifications else {
                return false
            }
            let eligible = subscribedCentrals.filter { $0.maximumUpdateValueLength >= effectivePayload.count }
            guard !eligible.isEmpty else {
                let maxAvailable = subscribedCentrals.map(\.maximumUpdateValueLength).max() ?? 0
                BlePairingLog.event(
                    "PAIRING_PACKET_SEND_FAILED",
                    state: "push_to_android",
                    ok: false,
                    error: "Payload \(effectivePayload.count)B exceeds max central.maximumUpdateValueLength \(maxAvailable)B"
                )
                return false
            }
            let targets: [CBCentral]? = eligible.count == subscribedCentrals.count ? nil : eligible
            if pendingNotifications.isEmpty,
               peripheral.updateValue(effectivePayload, for: char, onSubscribedCentrals: targets) {
                return true
            }
            pendingNotifications.append(QueuedNotification(payload: effectivePayload, targetCentralId: eligible.first?.identifier))
            return true
        }
    }

    private func performOnBleQueue<T>(_ operation: () -> T) -> T {
        if DispatchQueue.getSpecific(key: bleQueueKey) != nil {
            return operation()
        }
        return bleQueue.sync(execute: operation)
    }

    private func flushPendingNotifications(using peripheral: CBPeripheralManager) {
        guard let char = sendRequestCharacteristic, !subscribedCentrals.isEmpty else { return }
        while let item = pendingNotifications.first {
            let targets: [CBCentral]?
            if let targetId = item.targetCentralId {
                guard let match = subscribedCentrals.first(where: { $0.identifier == targetId }) else {
                    pendingNotifications.removeFirst()
                    continue
                }
                targets = [match]
            } else {
                targets = nil
            }
            guard peripheral.updateValue(item.payload, for: char, onSubscribedCentrals: targets) else { return }
            pendingNotifications.removeFirst()
        }
    }

    /// Pushes a JSON-serialisable dictionary to Android via BLE Notify.
    /// Delegates to `pushToAndroid(_:)` which wraps in AES-256-GCM `"bc"` envelope when paired (F-05).
    @discardableResult
    func pushToAndroid(json: [String: Any]) -> Bool {
        guard let rawData = try? JSONSerialization.data(withJSONObject: json) else { return false }
        return pushToAndroid(rawData)
    }

    // MARK: - Authenticated BLE Control Envelope (F-05)

    private static let controlEnvelopeType = "bc"
    private static let controlEnvelopeVersion = 1

    private static func controlKeyFromHex(_ hex: String) -> SymmetricKey? {
        guard hex.count == 64 else { return nil }
        var bytes = [UInt8]()
        bytes.reserveCapacity(32)
        var idx = hex.startIndex
        for _ in 0..<32 {
            let next = hex.index(idx, offsetBy: 2)
            guard let b = UInt8(hex[idx..<next], radix: 16) else { return nil }
            bytes.append(b)
            idx = next
        }
        return SymmetricKey(data: bytes)
    }

    private static func wrapControlEnvelope(_ plaintext: Data) -> Data? {
        guard let pairingId = PairingManager.shared.pairingId, !pairingId.isEmpty,
              let keyHex = KeychainHelper.getEncryptionKey(),
              let key = controlKeyFromHex(keyHex) else {
            return nil
        }
        let aad = Data("clipsync-ble-ctrl-v1|\(pairingId)".utf8)
        guard let sealed = try? AES.GCM.seal(plaintext, using: key, authenticating: aad),
              let combined = sealed.combined else {
            return nil
        }
        let envelope: [String: Any] = [
            "t": controlEnvelopeType,
            "v": controlEnvelopeVersion,
            "pid": pairingId,
            "p": combined.base64EncodedString()
        ]
        return try? JSONSerialization.data(withJSONObject: envelope)
    }

    private static func unwrapControlEnvelope(_ envelope: [String: Any]) -> Data? {
        guard (envelope["t"] as? String) == controlEnvelopeType,
              (envelope["v"] as? Int) == controlEnvelopeVersion,
              let pid = envelope["pid"] as? String,
              let expectedPid = PairingManager.shared.pairingId,
              !expectedPid.isEmpty,
              pid == expectedPid,
              let payloadB64 = envelope["p"] as? String,
              let combined = Data(base64Encoded: payloadB64),
              combined.count >= 28,
              let keyHex = KeychainHelper.getEncryptionKey(),
              let key = controlKeyFromHex(keyHex) else {
            return nil
        }
        let aad = Data("clipsync-ble-ctrl-v1|\(expectedPid)".utf8)
        guard let box = try? AES.GCM.SealedBox(combined: combined),
              let decrypted = try? AES.GCM.open(box, using: key, authenticating: aad) else {
            return nil
        }
        return decrypted
    }
}

// MARK: - Payload model

struct WakeupPayload {
    let ip: String
    let port: Int
    let payloadSize: Int64
    let payloadType: String
    let directPayload: String?
    let battery: Int?
    let network: String?
    let deviceName: String?
    let isDiagnostic: Bool
}
