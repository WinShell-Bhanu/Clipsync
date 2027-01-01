// MacSettingsStore.swift
// Central state & side-effect owner for ClipSync macOS Settings.
// - Owns pair-shared settings synchronization via WakeupReceiver + SharedSettingsArbiter.
// - Owns Cloud Daily Quota fetching (via existing CloudTransferAPI.shared.getQuotaStatus).
// - Owns macOS-local settings: System Health (Notifications, Bluetooth, Share Extension),
//   Security-Scoped Bookmark download folder, Launch at Login (SMAppService), Dock policy,
//   Sharing Shelf, OTP alert sound, Hotspot/Low Data guard, Keep Awake, Auto-check Updates.

import AppKit
import Combine
import CoreBluetooth
import Foundation
import LocalAuthentication
import ServiceManagement
import UserNotifications

extension Notification.Name {
    static let openSettingsTab = Notification.Name("openSettingsTab")
    static let dockPolicyPreferenceChanged = Notification.Name("dockPolicyPreferenceChanged")
    static let keepAwakePreferenceChanged = Notification.Name("keepAwakePreferenceChanged")
}

@MainActor
final class MacSettingsStore: ObservableObject {
    static let shared = MacSettingsStore()

    // MARK: - UserDefaults Keys

    static let sharedRevisionKey = "shared_settings_revision"
    static let sharedSchemaVersionKey = "shared_settings_schema_version"
    static let autoSendCloudDiffNetKey = "auto_send_cloud_different_networks"
    static let autoContinueCloudDisconnectKey = "auto_continue_cloud_on_disconnect"
    static let fallbackCloudStallKey = "fallback_cloud_on_wifi_stall"
    static let ultraFastPolicyKey = "ultra_fast_mode_policy"
    static let legacyUltraFastKey = "UltraFastTransfer"

    static let bookmarkKey = "PreferredFileStorageBookmark"
    static let storageDisplayNameKey = "PreferredFileStorageDisplayName"
    static let legacyStoragePathKey = "PreferredFileStorageLocation"

    static let sharingShelfKey = "sharingShelfEnabled"
    static let showDockIconKey = "show_dock_icon_when_paired"
    static let otpSoundEnabledKey = "otp_sound_enabled"
    static let avoidExpensiveNetworkKey = "avoid_expensive_cloud_network"
    static let keepAwakeKey = "keep_mac_awake_during_transfers"
    static let autoCheckUpdatesKey = "auto_check_updates"

    static let supportURLString = "https://buymeacoffee.com/clipsync"

    // MARK: - Non-isolated Fast Helpers (for background queues / ClipSyncServer / AppDelegate)

    nonisolated static var isFullOfflineModeEnabled: Bool {
        UserDefaults.standard.string(forKey: "sync_mode") == "local"
    }

    nonisolated static var autoSendCloudDiffNetEnabled: Bool {
        UserDefaults.standard.bool(forKey: autoSendCloudDiffNetKey)
    }

    nonisolated static var autoContinueCloudDisconnectEnabled: Bool {
        UserDefaults.standard.bool(forKey: autoContinueCloudDisconnectKey)
    }

    nonisolated static var fallbackCloudStallEnabled: Bool {
        UserDefaults.standard.bool(forKey: fallbackCloudStallKey)
    }

    nonisolated static var isAnyAutomaticCloudEnabled: Bool {
        !isFullOfflineModeEnabled &&
            (autoSendCloudDiffNetEnabled || autoContinueCloudDisconnectEnabled || fallbackCloudStallEnabled)
    }

    nonisolated static var avoidExpensiveCloudNetworkEnabled: Bool {
        UserDefaults.standard.bool(forKey: avoidExpensiveNetworkKey)
    }

    nonisolated static var keepAwakeDuringTransfersEnabled: Bool {
        if UserDefaults.standard.object(forKey: keepAwakeKey) == nil { return true }
        return UserDefaults.standard.bool(forKey: keepAwakeKey)
    }

    nonisolated static var autoCheckUpdatesOnLaunchEnabled: Bool {
        if UserDefaults.standard.object(forKey: autoCheckUpdatesKey) == nil { return true }
        return UserDefaults.standard.bool(forKey: autoCheckUpdatesKey)
    }

    nonisolated static var isUltraFastEnabled: Bool {
        currentUltraFastPolicy() != .off
    }

    nonisolated static func currentUltraFastPolicy() -> UltraFastModePolicy {
        if let raw = UserDefaults.standard.string(forKey: ultraFastPolicyKey) {
            return UltraFastModePolicy.fromStorageKey(raw)
        }
        return UserDefaults.standard.bool(forKey: legacyUltraFastKey) ? .once : .off
    }

    /// Resolves the custom download folder via Security-Scoped Bookmark (falling back safely to ~/Downloads).
    /// Always calls `stopAccessingSecurityScopedResource()` after `body` returns.
    nonisolated static func withResolvedDownloadDirectory<T>(_ body: (URL) throws -> T) throws -> T {
        let defaults = UserDefaults.standard
        let defaultDownloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first!

        guard let bookmarkData = defaults.data(forKey: bookmarkKey) else {
            return try body(defaultDownloads)
        }

        var isStale = false
        guard let url = try? URL(
            resolvingBookmarkData: bookmarkData,
            options: [.withSecurityScope],
            relativeTo: nil,
            bookmarkDataIsStale: &isStale
        ) else {
            return try body(defaultDownloads)
        }

        let accessing = url.startAccessingSecurityScopedResource()
        defer {
            if accessing {
                url.stopAccessingSecurityScopedResource()
            }
        }

        if isStale, let refreshed = try? url.bookmarkData(
            options: [.withSecurityScope],
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        ) {
            defaults.set(refreshed, forKey: bookmarkKey)
        }

        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir),
              isDir.boolValue,
              FileManager.default.isWritableFile(atPath: url.path) else {
            return try body(defaultDownloads)
        }

        return try body(url)
    }

    // MARK: - Published Shared Settings State

    @Published private(set) var sharedSettings: SharedSettingsSnapshot
    @Published private(set) var sessionState: SettingsSessionState
    @Published var statusBannerMessage: String?
    @Published var pendingUltraFastConfirmation: UltraFastModePolicy?
    @Published var offlineRePairNoticeVisible = false

    // MARK: - Published Quota State

    @Published private(set) var quotaBytesUsed: Int64 = 0
    @Published private(set) var quotaBytesReserved: Int64 = 0
    @Published private(set) var quotaDailyLimit: Int64 = 1_073_741_824
    @Published private(set) var quotaResetDate: Date?
    @Published private(set) var isLoadingQuota = false
    @Published private(set) var quotaError: String?

    // MARK: - Published System Health & Local Settings State

    @Published private(set) var notificationsAuthorized = false
    @Published private(set) var notificationsStatus: UNAuthorizationStatus = .notDetermined
    @Published private(set) var bluetoothAuthorization: CBManagerAuthorization = .notDetermined
    @Published private(set) var bluetoothPowerState: CBManagerState = .unknown

    @Published private(set) var downloadFolderName = "Downloads"
    @Published private(set) var isDefaultDownloadFolder = true
    @Published private(set) var downloadFolderWarning: String?

    @Published var sharingShelfEnabled: Bool
    @Published var launchAtLoginStatus: SMAppService.Status = .notRegistered
    @Published var showDockIconWhenPaired: Bool
    @Published var otpSoundEnabled: Bool
    @Published var avoidExpensiveCloudNetwork: Bool
    @Published var keepMacAwakeDuringTransfers: Bool
    @Published var autoCheckUpdatesOnLaunch: Bool

    @Published var resetPairingStatusMessage: String?
    @Published var isResettingPairing = false

    // MARK: - Private BLE Session Plumbing

    private let arbiter: SharedSettingsArbiter
    private let reassembler = SharedSettingsReassembler()
    private var isSettingsViewVisible = false
    private var lastSyncedAt: Date?
    private var pendingCommitRid: String?
    private var pendingPreviousSnapshot: SharedSettingsSnapshot?
    private var pendingInFlightSnapshot: SharedSettingsSnapshot?
    private var queuedDesiredSnapshot: SharedSettingsSnapshot?
    private var pendingTimeoutTask: Task<Void, Never>?
    private var syncTimeoutTask: Task<Void, Never>?
    private var heartbeatTask: Task<Void, Never>?
    private var pendingPeerSyncRid: String?
    private var cancellables = Set<AnyCancellable>()
    private var isFetchingQuota = false
    private var quotaFetchTask: Task<Void, Never>?

    private static let isoFormatterWithFractional: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()

    private static let isoFormatterBasic: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f
    }()

    // MARK: - Computed Helpers

    var missingPermissionsCount: Int {
        var count = 0
        if !notificationsAuthorized { count += 1 }
        if bluetoothAuthorization == .denied || bluetoothAuthorization == .restricted || bluetoothPowerState == .poweredOff {
            count += 1
        }
        return count
    }

    var installedVersionDisplay: String {
        let short = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0.0.0"
        return short
    }

    var serverRegionDisplay: String {
        let country = UserDefaults.standard.string(forKey: "selected_country_name")
        let code = UserDefaults.standard.string(forKey: "server_region") ?? "IN"
        if let country, !country.isEmpty { return country }
        switch code.uppercased() {
        case "IN": return "India"
        case "US": return "United States"
        case "EU": return "Europe"
        default: return code.uppercased()
        }
    }

    var quotaUsedFraction: Double {
        let total = max(0, quotaBytesUsed + quotaBytesReserved)
        guard quotaDailyLimit > 0 else { return 0 }
        return min(1.0, max(0.0, Double(total) / Double(quotaDailyLimit)))
    }

    // MARK: - Init

    private init() {
        let migrated = Self.loadAndMigrateSharedSnapshot()
        self.sharedSettings = migrated
        self.arbiter = SharedSettingsArbiter(initialSnapshot: migrated)
        self.sessionState = PairingManager.shared.isPaired
            ? .disconnected(reason: "Open Settings to sync with Android.")
            : .unpaired

        let d = UserDefaults.standard
        self.sharingShelfEnabled = d.object(forKey: Self.sharingShelfKey) as? Bool ?? true
        self.showDockIconWhenPaired = d.bool(forKey: Self.showDockIconKey)
        self.otpSoundEnabled = d.object(forKey: Self.otpSoundEnabledKey) as? Bool ?? true
        self.avoidExpensiveCloudNetwork = d.bool(forKey: Self.avoidExpensiveNetworkKey)
        self.keepMacAwakeDuringTransfers = d.object(forKey: Self.keepAwakeKey) as? Bool ?? true
        self.autoCheckUpdatesOnLaunch = d.object(forKey: Self.autoCheckUpdatesKey) as? Bool ?? true

        refreshDownloadFolderMetadata()
        wireBleCallbacks()
        observeAppState()
    }

    // MARK: - Migration from Legacy UserDefaults Keys

    private static func loadAndMigrateSharedSnapshot() -> SharedSettingsSnapshot {
        let d = UserDefaults.standard
        let rev = max(0, Int64(d.integer(forKey: sharedRevisionKey)))
        let off = d.string(forKey: "sync_mode") == "local"
        let asc = d.bool(forKey: autoSendCloudDiffNetKey)
        let acd = d.bool(forKey: autoContinueCloudDisconnectKey)
        let fcs = d.bool(forKey: fallbackCloudStallKey)
        let uf = currentUltraFastPolicy()
        let a2m = d.object(forKey: "syncToMac") as? Bool ?? true
        let m2a = d.object(forKey: "syncFromMac") as? Bool ?? true
        let otp = d.object(forKey: "syncOTPs") as? Bool ?? true

        d.set(SharedSettingsProtocolConstants.schemaVersion, forKey: sharedSchemaVersionKey)
        return SharedSettingsSnapshot(
            rev: rev,
            off: off,
            asc: asc,
            acd: acd,
            fcs: fcs,
            uf: uf,
            a2m: a2m,
            m2a: m2a,
            otp: otp
        )
    }

    // MARK: - Wiring WakeupReceiver & Lifecycle Observers

    private func wireBleCallbacks() {
        WakeupReceiver.shared.onSettingsPacketReceived = { [weak self] data in
            Task { @MainActor [weak self] in
                self?.handleIncomingPacket(data)
            }
        }
        WakeupReceiver.shared.onAndroidDisconnected = { [weak self] in
            Task { @MainActor [weak self] in
                self?.handleBleDisconnected()
            }
        }
    }

    private func observeAppState() {
        NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                guard let self, self.isSettingsViewVisible else { return }
                self.refreshSystemHealth()
                self.refreshLaunchAtLoginStatus()
                if !self.sessionState.canEditSharedSettings {
                    self.beginHandshake()
                }
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: NSApplication.willResignActiveNotification)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.onAppWillResignActive()
            }
            .store(in: &cancellables)

        WakeupReceiver.shared.$bluetoothState
            .receive(on: DispatchQueue.main)
            .sink { [weak self] state in
                self?.bluetoothPowerState = state
            }
            .store(in: &cancellables)

        WakeupReceiver.shared.$isAndroidSubscribed
            .removeDuplicates()
            .receive(on: DispatchQueue.main)
            .sink { [weak self] subscribed in
                guard let self, subscribed, PairingManager.shared.isPaired else { return }
                if self.isSettingsViewVisible {
                    self.beginHandshake()
                } else {
                    self.sendBackgroundReconcileRequest()
                }
            }
            .store(in: &cancellables)

        PairingManager.shared.$isPaired
            .receive(on: DispatchQueue.main)
            .sink { [weak self] paired in
                guard let self else { return }
                if !paired {
                    self.arbiter.forceClearLease()
                    self.stopHeartbeat()
                    self.cancelPendingCommit(rollback: true)
                    self.sessionState = .unpaired
                } else if self.isSettingsViewVisible {
                    self.beginHandshake()
                } else {
                    self.sessionState = .disconnected(reason: "Connect to your paired device via Bluetooth to edit shared settings.")
                }
            }
            .store(in: &cancellables)
    }

    // MARK: - Settings Screen Lifecycle

    func onSettingsOpened() {
        isSettingsViewVisible = true
        statusBannerMessage = nil
        refreshSystemHealth()
        refreshLaunchAtLoginStatus()
        refreshDownloadFolderMetadata()
        refreshQuota()
        beginHandshake()
    }

    func onSettingsClosed() {
        isSettingsViewVisible = false
        stopHeartbeat()
        syncTimeoutTask?.cancel()
        syncTimeoutTask = nil
        quotaFetchTask?.cancel()
        quotaFetchTask = nil
        isLoadingQuota = false
        isFetchingQuota = false
        releaseMacLeaseAndNotifyPeer()
    }

    func onAppWillResignActive() {
        // Keep the lease intact while a local modal sheet/panel (e.g. NSOpenPanel folder picker) is open.
        if NSApp.modalWindow != nil { return }
        // Release edit lease when app loses focus or backgrounds to prevent stranding peer read-only.
        if isSettingsViewVisible {
            stopHeartbeat()
            releaseMacLeaseAndNotifyPeer()
            if case .readyToEdit = sessionState {
                sessionState = .disconnected(reason: "Paused while ClipSync is in the background.")
            }
        }
    }

    private func sendBackgroundReconcileRequest() {
        guard let pairingId = PairingManager.shared.pairingId,
              !pairingId.isEmpty,
              WakeupReceiver.shared.isAndroidSubscribed else { return }
        let rid = UUID().uuidString
        pendingPeerSyncRid = rid
        let req = SharedSettingsMessage(
            op: .peerSyncReq,
            pid: pairingId,
            rid: rid,
            role: .mac,
            dev: DeviceManager.shared.getFriendlyMacName()
        )
        _ = sendMessage(req)
    }

    /// Allows toggling Home Screen sync rows (`a2m`, `m2a`, `otp`) directly when BLE is connected,
    /// even if the Settings tab wasn't explicitly opened first.
    func toggleHomeSyncSetting(_ transform: (inout SharedSettingsSnapshot) -> Void) -> Bool {
        guard PairingManager.shared.isPaired,
              let pairingId = PairingManager.shared.pairingId,
              WakeupReceiver.shared.isAndroidSubscribed else {
            return false
        }
        if sessionState.canEditSharedSettings {
            updateSharedSetting(transform)
            return true
        }
        let current = sharedSettings
        var desired = current
        transform(&desired)
        guard desired != current else { return true }
        sharedSettings = desired
        if pendingCommitRid != nil {
            queuedDesiredSnapshot = desired
            return true
        }
        dispatchCommitPush(from: current, to: desired, pairingId: pairingId)
        return true
    }

    func onAppWillTerminate() {
        stopHeartbeat()
        releaseMacLeaseAndNotifyPeer()
    }

    func retryConnectionAndSync() {
        statusBannerMessage = nil
        WakeupReceiver.shared.start()
        beginHandshake()
    }

    // MARK: - Handshake & Lease Management

    private func beginHandshake() {
        syncTimeoutTask?.cancel()
        syncTimeoutTask = nil
        reassembler.reset()

        guard PairingManager.shared.isPaired,
              let pairingId = PairingManager.shared.pairingId,
              !pairingId.isEmpty,
              let hexKey = KeychainHelper.getEncryptionKey(),
              !hexKey.isEmpty else {
            sessionState = .unpaired
            return
        }

        guard WakeupReceiver.shared.bluetoothState == .poweredOn,
              WakeupReceiver.shared.isAndroidSubscribed else {
            arbiter.forceClearLease()
            stopHeartbeat()
            sessionState = .disconnected(reason: "Connect to your paired device via Bluetooth to edit shared settings.")
            return
        }

        sessionState = .syncingSnapshot
        let rid = UUID().uuidString
        pendingPeerSyncRid = rid

        let req = SharedSettingsMessage(
            op: .peerSyncReq,
            pid: pairingId,
            rid: rid,
            role: .mac,
            dev: DeviceManager.shared.getFriendlyMacName()
        )
        let sent = sendMessage(req)
        guard sent else {
            pendingPeerSyncRid = nil
            sessionState = .error(message: "Could not send Bluetooth sync request.", canRetry: true)
            return
        }

        syncTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(SharedSettingsProtocolConstants.requestTimeoutSeconds * 1_000_000_000))
            guard !Task.isCancelled, let self else { return }
            if self.pendingPeerSyncRid == rid {
                self.pendingPeerSyncRid = nil
                self.sessionState = .disconnected(reason: "Android did not respond over Bluetooth. Retry to edit shared settings.")
            }
        }
    }

    private func startHeartbeat() {
        stopHeartbeat()
        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(SharedSettingsProtocolConstants.heartbeatIntervalSeconds * 1_000_000_000))
                guard !Task.isCancelled, let self else { return }
                guard self.isSettingsViewVisible,
                      let lease = self.arbiter.activeLease,
                      lease.owner == .mac,
                      let pairingId = PairingManager.shared.pairingId else {
                    return
                }
                let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                _ = self.arbiter.refreshLease(for: .mac, leaseId: lease.leaseId, nowMs: nowMs)
                let hb = SharedSettingsMessage(
                    op: .sessionHeartbeat,
                    pid: pairingId,
                    role: .mac,
                    dev: DeviceManager.shared.getFriendlyMacName(),
                    lid: lease.leaseId,
                    ttlMs: SharedSettingsProtocolConstants.leaseTTLMs
                )
                _ = self.sendMessage(hb)
            }
        }
    }

    private func stopHeartbeat() {
        heartbeatTask?.cancel()
        heartbeatTask = nil
    }

    private func releaseMacLeaseAndNotifyPeer() {
        guard let lease = arbiter.activeLease, lease.owner == .mac else { return }
        let lid = lease.leaseId
        arbiter.releaseLease(for: .mac, leaseId: lid)
        guard let pairingId = PairingManager.shared.pairingId else { return }
        let msg = SharedSettingsMessage(
            op: .sessionRelease,
            pid: pairingId,
            role: .mac,
            dev: DeviceManager.shared.getFriendlyMacName(),
            lid: lid
        )
        _ = sendMessage(msg)
    }

    private func handleBleDisconnected() {
        stopHeartbeat()
        syncTimeoutTask?.cancel()
        syncTimeoutTask = nil
        pendingPeerSyncRid = nil
        reassembler.reset()
        arbiter.forceClearLease()
        cancelPendingCommit(rollback: true)
        if PairingManager.shared.isPaired {
            sessionState = .disconnected(reason: "Bluetooth connection lost. Shared settings are read-only until reconnected.")
        } else {
            sessionState = .unpaired
        }
    }

    // MARK: - Outgoing Shared Setting Edits (Requires Active Authenticated Session + Ack)

    func requestUltraFastPolicyChange(_ policy: UltraFastModePolicy) {
        guard sessionState.canEditSharedSettings else {
            statusBannerMessage = "Connect to Android via Bluetooth to change shared settings."
            return
        }
        if policy != .off && sharedSettings.uf == .off {
            pendingUltraFastConfirmation = policy
        } else {
            updateSharedSetting { $0.uf = policy }
        }
    }

    func confirmUltraFastPolicyChange() {
        guard let policy = pendingUltraFastConfirmation else { return }
        pendingUltraFastConfirmation = nil
        updateSharedSetting { $0.uf = policy }
    }

    func cancelUltraFastPolicyChange() {
        pendingUltraFastConfirmation = nil
    }

    func updateSharedSetting(_ transform: (inout SharedSettingsSnapshot) -> Void) {
        guard sessionState.canEditSharedSettings else {
            statusBannerMessage = "Shared settings are read-only right now."
            return
        }
        guard let pairingId = PairingManager.shared.pairingId,
              WakeupReceiver.shared.isAndroidSubscribed else {
            handleBleDisconnected()
            return
        }

        let currentDisplayed = sharedSettings
        var desired = currentDisplayed
        transform(&desired)
        guard desired != currentDisplayed else { return }

        // Apply optimistically right away so the toggle flips cleanly with zero UI flash.
        sharedSettings = desired
        statusBannerMessage = nil

        // If a BLE commit is already in flight, coalesce this newer toggle state and flush on ACK.
        if pendingCommitRid != nil {
            queuedDesiredSnapshot = desired
            return
        }

        dispatchCommitPush(from: currentDisplayed, to: desired, pairingId: pairingId)
    }

    private func dispatchCommitPush(
        from baseSnapshot: SharedSettingsSnapshot,
        to desiredSnapshot: SharedSettingsSnapshot,
        pairingId: String
    ) {
        var nextSnap = desiredSnapshot
        let nextRev = baseSnapshot.rev + 1
        nextSnap.rev = nextRev
        let rid = UUID().uuidString

        pendingCommitRid = rid
        pendingPreviousSnapshot = baseSnapshot
        pendingInFlightSnapshot = nextSnap
        if queuedDesiredSnapshot == nil {
            sharedSettings = nextSnap
        }
        sessionState = .updating(reqId: rid, revision: baseSnapshot.rev)

        let push = SharedSettingsMessage(
            op: .commitPush,
            pid: pairingId,
            rid: rid,
            role: .mac,
            dev: DeviceManager.shared.getFriendlyMacName(),
            expRev: baseSnapshot.rev,
            newRev: nextRev,
            rev: nextRev,
            snap: nextSnap
        )

        guard sendMessage(push) else {
            cancelPendingCommit(rollback: true)
            sessionState = .error(message: "Failed to send setting change over Bluetooth.", canRetry: true)
            return
        }

        pendingTimeoutTask?.cancel()
        pendingTimeoutTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(SharedSettingsProtocolConstants.requestTimeoutSeconds * 1_000_000_000))
            guard !Task.isCancelled, let self else { return }
            if self.pendingCommitRid == rid {
                self.cancelPendingCommit(rollback: true)
                self.sessionState = .error(message: "Change was not acknowledged by Android. Rolled back.", canRetry: true)
            }
        }
    }

    private func cancelPendingCommit(rollback: Bool) {
        pendingTimeoutTask?.cancel()
        pendingTimeoutTask = nil
        queuedDesiredSnapshot = nil
        if rollback, let previous = pendingPreviousSnapshot {
            sharedSettings = previous
        }
        pendingCommitRid = nil
        pendingPreviousSnapshot = nil
        pendingInFlightSnapshot = nil
    }

    // MARK: - Incoming Packet Handling

    private func handleIncomingPacket(_ data: Data) {
        guard let pairingId = PairingManager.shared.pairingId,
              let hexKey = KeychainHelper.getEncryptionKey() else { return }

        guard let reassembled = reassembler.ingest(frameData: data) else { return }

        let message: SharedSettingsMessage
        do {
            message = try SharedSettingsCodec.decodeMessage(
                fromBase64: reassembled,
                hexKey: hexKey,
                expectedPairingId: pairingId
            )
        } catch {
            // Authentication failure / wrong pairing ID / tampered payload — drop silently without logging secrets.
            return
        }

        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let macName = DeviceManager.shared.getFriendlyMacName()

        switch message.typedOp {
        case .sessionOpen:
            let reply = arbiter.handleAndroidSessionOpen(
                message: message,
                pairingId: pairingId,
                macName: macName,
                nowMs: nowMs
            )
            if reply.typedOp == .sessionGranted, let snap = reply.snap {
                applyAndPersistCommittedSnapshot(snap)
                if isSettingsViewVisible {
                    stopHeartbeat()
                    let peerName = message.dev?.isEmpty == false ? message.dev! : "Android"
                    sessionState = .readOnlyPeerEditing(peerName: peerName, revision: snap.rev)
                }
            } else if reply.typedOp == .schemaMismatch && isSettingsViewVisible {
                sessionState = .readOnlySchemaMismatch(peerVersion: message.sv)
            }
            _ = sendMessage(reply)

        case .peerSyncResp:
            guard message.rid == pendingPeerSyncRid else { return }
            syncTimeoutTask?.cancel()
            syncTimeoutTask = nil
            pendingPeerSyncRid = nil

            guard message.sv == SharedSettingsProtocolConstants.schemaVersion else {
                sessionState = .readOnlySchemaMismatch(peerVersion: message.sv)
                return
            }

            if let androidSnap = message.snap, androidSnap.rev > arbiter.currentSnapshot.rev {
                arbiter.setSnapshot(androidSnap)
                applyAndPersistCommittedSnapshot(androidSnap)
            } else if let androidSnap = message.snap,
                      (androidSnap.rev < arbiter.currentSnapshot.rev || androidSnap != arbiter.currentSnapshot) {
                // On equal revision with divergent values, Mac (as authority) pushes its snapshot so both converge.
                let broadcast = SharedSettingsMessage(
                    op: .snapshotChanged,
                    pid: pairingId,
                    role: .mac,
                    dev: macName,
                    rev: arbiter.currentSnapshot.rev,
                    snap: arbiter.currentSnapshot
                )
                _ = sendMessage(broadcast)
            }

            if !isSettingsViewVisible {
                return
            }

            let peerEditing = message.editing ?? false
            let peerName = message.dev?.isEmpty == false ? message.dev! : "Android"
            if peerEditing {
                stopHeartbeat()
                sessionState = .readOnlyPeerEditing(peerName: peerName, revision: arbiter.currentSnapshot.rev)
            } else if arbiter.tryAcquireMacLease(macName: macName, requestTsMs: nowMs, nowMs: nowMs) {
                lastSyncedAt = Date()
                sessionState = .readyToEdit(revision: arbiter.currentSnapshot.rev, lastSyncedAt: lastSyncedAt)
                startHeartbeat()
            } else {
                let owner = arbiter.activeLease?.ownerName ?? peerName
                sessionState = .readOnlyPeerEditing(peerName: owner, revision: arbiter.currentSnapshot.rev)
            }

        case .sessionHeartbeat:
            let refreshed = arbiter.refreshLease(for: .android, leaseId: message.lid, nowMs: nowMs)
            if !refreshed && isSettingsViewVisible && !sessionState.canEditSharedSettings {
                beginHandshake()
            }

        case .sessionRelease:
            arbiter.releaseLease(for: .android, leaseId: message.lid)
            if isSettingsViewVisible, case .readOnlyPeerEditing = sessionState {
                beginHandshake()
            }

        case .updateReq:
            let (reply, didCommit) = arbiter.handleAndroidUpdateRequest(
                message: message,
                pairingId: pairingId,
                macName: macName,
                nowMs: nowMs
            )
            if didCommit, let committed = reply.snap {
                applyAndPersistCommittedSnapshot(committed)
                if isSettingsViewVisible {
                    lastSyncedAt = Date()
                    if case .readOnlyPeerEditing(let owner, _) = sessionState {
                        sessionState = .readOnlyPeerEditing(peerName: owner, revision: committed.rev)
                    }
                }
            }
            _ = sendMessage(reply)

        case .commitAck:
            guard message.rid == pendingCommitRid else { return }
            let committed = pendingInFlightSnapshot ?? sharedSettings
            let queued = queuedDesiredSnapshot
            pendingTimeoutTask?.cancel()
            pendingTimeoutTask = nil
            pendingCommitRid = nil
            pendingPreviousSnapshot = nil
            pendingInFlightSnapshot = nil
            queuedDesiredSnapshot = nil

            arbiter.setSnapshot(committed)
            applyAndPersistCommittedSnapshot(committed)
            lastSyncedAt = Date()

            if let nextDesired = queued {
                var normalizedDesired = nextDesired
                normalizedDesired.rev = committed.rev
                if normalizedDesired != committed {
                    sharedSettings = normalizedDesired
                    dispatchCommitPush(from: committed, to: normalizedDesired, pairingId: pairingId)
                    return
                }
            }
            if isSettingsViewVisible && arbiter.activeLease?.owner == .mac {
                sessionState = .readyToEdit(revision: committed.rev, lastSyncedAt: lastSyncedAt)
            } else if isSettingsViewVisible {
                sessionState = .disconnected(reason: "Reconnect to continue editing shared settings.")
            }

        case .commitNack:
            guard message.rid == pendingCommitRid else { return }
            cancelPendingCommit(rollback: true)
            if let authoritative = message.snap {
                arbiter.setSnapshot(authoritative)
                applyAndPersistCommittedSnapshot(authoritative)
            }
            sessionState = .error(message: message.reason ?? "Android rejected the update.", canRetry: true)

        case .resyncReq:
            let resp = SharedSettingsMessage(
                op: .snapshotChanged,
                pid: pairingId,
                rid: message.rid,
                role: .mac,
                dev: macName,
                rev: arbiter.currentSnapshot.rev,
                snap: arbiter.currentSnapshot
            )
            _ = sendMessage(resp)

        case .snapshotChanged:
            if let incoming = message.snap, incoming.rev > arbiter.currentSnapshot.rev {
                arbiter.setSnapshot(incoming)
                applyAndPersistCommittedSnapshot(incoming)
            }

        default:
            break
        }
    }

    private func sendMessage(_ message: SharedSettingsMessage) -> Bool {
        guard let hexKey = KeychainHelper.getEncryptionKey() else { return false }
        let limit = WakeupReceiver.shared.maxNotifyPayloadBytes
        guard let frames = try? SharedSettingsCodec.encodeFrames(
            message: message,
            hexKey: hexKey,
            maxPacketBytes: limit
        ) else {
            return false
        }
        for frame in frames {
            if !WakeupReceiver.shared.pushToAndroid(frame) {
                return false
            }
        }
        return true
    }

    // MARK: - Persistence & Real Side Effects for Shared Settings

    private func applyAndPersistCommittedSnapshot(_ snap: SharedSettingsSnapshot) {
        let wasOffline = Self.isFullOfflineModeEnabled
        let d = UserDefaults.standard
        d.set(Int(snap.rev), forKey: Self.sharedRevisionKey)
        d.set(SharedSettingsProtocolConstants.schemaVersion, forKey: Self.sharedSchemaVersionKey)
        d.set(snap.off ? "local" : "hybrid", forKey: "sync_mode")
        d.set(snap.asc, forKey: Self.autoSendCloudDiffNetKey)
        d.set(snap.acd, forKey: Self.autoContinueCloudDisconnectKey)
        d.set(snap.fcs, forKey: Self.fallbackCloudStallKey)
        d.set(snap.uf.rawValue, forKey: Self.ultraFastPolicyKey)
        d.set(snap.uf != .off, forKey: Self.legacyUltraFastKey)
        d.set(snap.a2m, forKey: "syncToMac")
        d.set(snap.m2a, forKey: "syncFromMac")
        d.set(snap.otp, forKey: "syncOTPs")

        sharedSettings = snap
        arbiter.setSnapshot(snap)

        // Apply Full Offline Mode transitions (BLE & local LAN stay active!).
        if snap.off != wasOffline {
            if snap.off {
                ClipboardManager.shared.stopListening()
                OTPNotificationManager.shared.stopListening()
                CloudTransferCoordinator.shared.cancelAllForOfflineMode()
                quotaError = nil
            } else {
                _ = FirebaseManager.shared
                if PairingManager.shared.isPaired {
                    ClipboardManager.shared.listenForAndroidClipboard()
                    OTPNotificationManager.shared.startListening()
                    CloudTransferCoordinator.shared.startMonitoringIfPaired()
                    refreshQuota()
                }
            }
        }
    }

    /// Consumes `UltraFastModePolicy.once` → `.off` after a single LAN transfer completes/cancels.
    /// Leaves `.alwaysOn` untouched. Broadcasts updated snapshot to Android when BLE is connected.
    func consumeUltraFastModeIfOnce() {
        guard Self.currentUltraFastPolicy() == .once else { return }
        var next = sharedSettings
        next.uf = .off
        next.rev += 1
        applyAndPersistCommittedSnapshot(next)
        if let pairingId = PairingManager.shared.pairingId, WakeupReceiver.shared.isAndroidSubscribed {
            let msg = SharedSettingsMessage(
                op: .snapshotChanged,
                pid: pairingId,
                role: .mac,
                dev: DeviceManager.shared.getFriendlyMacName(),
                rev: next.rev,
                snap: next
            )
            _ = sendMessage(msg)
        }
    }

    // MARK: - Cloud Daily Quota

    func refreshQuota() {
        guard !isFetchingQuota,
              PairingManager.shared.isPaired,
              !Self.isFullOfflineModeEnabled,
              let pairingId = PairingManager.shared.pairingId,
              let secretHex = KeychainHelper.getEncryptionKey() else {
            return
        }
        isFetchingQuota = true
        isLoadingQuota = true
        quotaError = nil
        let deviceId = DeviceManager.shared.getDeviceId()

        quotaFetchTask?.cancel()
        quotaFetchTask = Task { [weak self] in
            guard let self else { return }
            do {
                let res = try await CloudTransferAPI.shared.getQuotaStatus(
                    pairingId: pairingId,
                    deviceId: deviceId,
                    pairingSecretHex: secretHex
                )
                guard !Task.isCancelled else {
                    self.isLoadingQuota = false
                    self.isFetchingQuota = false
                    return
                }
                // Ignore stale in-flight response if Full Offline Mode turned ON mid-request.
                guard !Self.isFullOfflineModeEnabled else {
                    self.isLoadingQuota = false
                    self.isFetchingQuota = false
                    return
                }
                self.quotaBytesUsed = max(0, res.bytesUsed)
                self.quotaBytesReserved = max(0, res.bytesReserved)
                self.quotaDailyLimit = max(1, res.dailyLimit)
                self.quotaResetDate = Self.isoFormatterWithFractional.date(from: res.resetAtUtc)
                    ?? Self.isoFormatterBasic.date(from: res.resetAtUtc)
                self.quotaError = nil
            } catch {
                if !Task.isCancelled && !Self.isFullOfflineModeEnabled {
                    self.quotaError = error.localizedDescription
                }
            }
            self.isLoadingQuota = false
            self.isFetchingQuota = false
            self.quotaFetchTask = nil
        }
    }

    // MARK: - System Health (Notifications, Bluetooth)

    func refreshSystemHealth() {
        bluetoothAuthorization = CBManager.authorization
        bluetoothPowerState = WakeupReceiver.shared.bluetoothState

        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            DispatchQueue.main.async {
                self?.notificationsStatus = settings.authorizationStatus
                self?.notificationsAuthorized = (settings.authorizationStatus == .authorized)
            }
        }
    }

    func requestOrOpenNotificationSettings() {
        if notificationsStatus == .notDetermined {
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound]) { [weak self] _, _ in
                DispatchQueue.main.async { self?.refreshSystemHealth() }
            }
        } else if let url = URL(string: "x-apple.systempreferences:com.apple.preference.notifications") {
            NSWorkspace.shared.open(url)
        }
    }

    func openBluetoothSettings() {
        let target: String
        if bluetoothPowerState == .poweredOff {
            target = "x-apple.systempreferences:com.apple.BluetoothSettings"
        } else {
            target = "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth"
        }
        if let url = URL(string: target) {
            NSWorkspace.shared.open(url)
        }
    }

    // MARK: - Received File Location (Security-Scoped Bookmarks)

    func refreshDownloadFolderMetadata() {
        let d = UserDefaults.standard
        guard let bookmarkData = d.data(forKey: Self.bookmarkKey) else {
            downloadFolderName = "Downloads"
            isDefaultDownloadFolder = true
            downloadFolderWarning = nil
            return
        }
        var isStale = false
        if let url = try? URL(
            resolvingBookmarkData: bookmarkData,
            options: [.withSecurityScope],
            relativeTo: nil,
            bookmarkDataIsStale: &isStale
        ) {
            let accessing = url.startAccessingSecurityScopedResource()
            defer {
                if accessing {
                    url.stopAccessingSecurityScopedResource()
                }
            }
            if isStale, let refreshed = try? url.bookmarkData(
                options: [.withSecurityScope],
                includingResourceValuesForKeys: nil,
                relativeTo: nil
            ) {
                d.set(refreshed, forKey: Self.bookmarkKey)
            }
            downloadFolderName = url.lastPathComponent.isEmpty
                ? (d.string(forKey: Self.storageDisplayNameKey) ?? "Custom Folder")
                : url.lastPathComponent
            isDefaultDownloadFolder = false
            var isDir: ObjCBool = false
            if !FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir) || !isDir.boolValue {
                downloadFolderWarning = "Folder unavailable — new files fall back to Downloads."
            } else if !FileManager.default.isWritableFile(atPath: url.path) {
                downloadFolderWarning = "Folder is not writable — new files fall back to Downloads."
            } else {
                downloadFolderWarning = nil
            }
        } else {
            downloadFolderName = "Downloads"
            isDefaultDownloadFolder = true
            downloadFolderWarning = "Saved folder permission expired — reverted to Downloads."
        }
    }

    func chooseDownloadFolder() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.title = "Choose Received Files Folder"
        NSApp.activate(ignoringOtherApps: true)
        if panel.runModal() == .OK, let url = panel.url {
            saveCustomDownloadFolder(url)
        }
    }

    func saveCustomDownloadFolder(_ url: URL) {
        let d = UserDefaults.standard
        if let data = try? url.bookmarkData(
            options: [.withSecurityScope],
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        ) {
            d.set(data, forKey: Self.bookmarkKey)
            d.set(url.lastPathComponent, forKey: Self.storageDisplayNameKey)
            d.set(url.path, forKey: Self.legacyStoragePathKey)
            downloadFolderWarning = nil
        } else {
            d.set(url.path, forKey: Self.legacyStoragePathKey)
            downloadFolderWarning = "Could not persist sandbox permission for this folder."
        }
        refreshDownloadFolderMetadata()
    }

    func resetDownloadFolderToDefault() {
        let d = UserDefaults.standard
        d.removeObject(forKey: Self.bookmarkKey)
        d.removeObject(forKey: Self.storageDisplayNameKey)
        d.removeObject(forKey: Self.legacyStoragePathKey)
        downloadFolderWarning = nil
        refreshDownloadFolderMetadata()
    }

    func revealDownloadFolderInFinder() {
        _ = try? Self.withResolvedDownloadDirectory { url in
            NSWorkspace.shared.activateFileViewerSelecting([url])
        }
    }

    // MARK: - Local macOS Preferences

    func setSharingShelfEnabled(_ enabled: Bool) {
        sharingShelfEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: Self.sharingShelfKey)
        SharingShelfCoordinator.shared.syncMonitoringState()
    }

    func refreshLaunchAtLoginStatus() {
        launchAtLoginStatus = SMAppService.mainApp.status
    }

    func setLaunchAtLogin(_ enabled: Bool) {
        if enabled && SMAppService.mainApp.status == .requiresApproval {
            openLoginItemsSettings()
            return
        }
        do {
            if enabled {
                try SMAppService.mainApp.register()
            } else {
                try SMAppService.mainApp.unregister()
            }
        } catch {
            statusBannerMessage = "Could not update Login Item: \(error.localizedDescription)"
        }
        refreshLaunchAtLoginStatus()
    }

    func openLoginItemsSettings() {
        SMAppService.openSystemSettingsLoginItems()
    }

    func setShowDockIconWhenPaired(_ show: Bool) {
        showDockIconWhenPaired = show
        UserDefaults.standard.set(show, forKey: Self.showDockIconKey)
        NotificationCenter.default.post(name: .dockPolicyPreferenceChanged, object: nil)
    }

    func setOtpSoundEnabled(_ enabled: Bool) {
        otpSoundEnabled = enabled
        UserDefaults.standard.set(enabled, forKey: Self.otpSoundEnabledKey)
    }

    func setAvoidExpensiveCloudNetwork(_ enabled: Bool) {
        avoidExpensiveCloudNetwork = enabled
        UserDefaults.standard.set(enabled, forKey: Self.avoidExpensiveNetworkKey)
    }

    func setKeepMacAwakeDuringTransfers(_ enabled: Bool) {
        keepMacAwakeDuringTransfers = enabled
        UserDefaults.standard.set(enabled, forKey: Self.keepAwakeKey)
        NotificationCenter.default.post(name: .keepAwakePreferenceChanged, object: nil)
    }

    func setAutoCheckUpdatesOnLaunch(_ enabled: Bool) {
        autoCheckUpdatesOnLaunch = enabled
        UserDefaults.standard.set(enabled, forKey: Self.autoCheckUpdatesKey)
    }

    // MARK: - Destructive & Utility Actions

    func clearMacClipboardHistory() {
        ClipboardManager.shared.clearHistory()
    }

    func resetPairing(useBiometrics: Bool = false) {
        guard !isResettingPairing else { return }
        if useBiometrics {
            let context = LAContext()
            var error: NSError?
            if context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) {
                context.evaluatePolicy(
                    .deviceOwnerAuthentication,
                    localizedReason: "Authenticate to reset ClipSync pairing"
                ) { [weak self] success, _ in
                    DispatchQueue.main.async {
                        if success {
                            self?.executePairingReset()
                        }
                    }
                }
                return
            }
        }
        executePairingReset()
    }

    private func executePairingReset() {
        isResettingPairing = true
        stopHeartbeat()
        cancelPendingCommit(rollback: false)
        ClipSyncServer.shared.cancelCurrentTransfer()
        CloudTransferCoordinator.shared.cancelAllForOfflineMode()
        let bleWasConnected = WakeupReceiver.shared.isAndroidSubscribed
        let wasOffline = Self.isFullOfflineModeEnabled

        PairingManager.shared.clearPairing(
            onSuccess: { [weak self] in
                self?.isResettingPairing = false
                if wasOffline && !bleWasConnected {
                    self?.resetPairingStatusMessage = "Pairing reset on this Mac. Re-pair your Android device to reconnect."
                } else if wasOffline {
                    self?.resetPairingStatusMessage = "Pairing reset locally. Remote reset on Android could not be confirmed in offline mode."
                } else {
                    self?.resetPairingStatusMessage = nil
                }
            },
            onFailure: { [weak self] _ in
                self?.isResettingPairing = false
                self?.resetPairingStatusMessage = "Pairing reset on this Mac. Remote cleanup could not be confirmed."
            }
        )
    }

    func openSupportURL() -> Bool {
        guard let url = URL(string: Self.supportURLString) else { return false }
        return NSWorkspace.shared.open(url)
    }

    func copySupportURLToPasteboard() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(Self.supportURLString, forType: .string)
    }
}
