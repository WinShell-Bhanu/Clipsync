// MacSettingsView.swift
// Redesigned Bento + Liquid Glass macOS Settings screen matching Figma node 592:173.
// Reuses the existing MeshBackground (via parent NewHomeScreen) and InnerGlassCard unchanged, with native SwiftUI switches.

import AppKit
import CoreBluetooth
import ServiceManagement
import SwiftUI

struct MacSettingsView: View {
    @ObservedObject private var store = MacSettingsStore.shared
    @ObservedObject private var updateManager = MacUpdateManager.shared
    @ObservedObject private var wakeupReceiver = WakeupReceiver.shared

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    let onOpenDiagnostics: () -> Void

    @State private var showResetPairingConfirm = false
    @State private var showSupportFallbackAlert = false

    private let contentWidth: CGFloat = 532
    private let rowGap: CGFloat = 24

    private var stackBentoColumns: Bool {
        dynamicTypeSize.isAccessibilitySize
    }

    var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(alignment: .leading, spacing: rowGap) {
                bleSessionBanner
                quotaHeroCard

                // Row 2: Asymmetric Bento Split (Health + Full Offline Mode | Sync & Cloud)
                if stackBentoColumns {
                    VStack(spacing: 14) {
                        healthCard
                        fullOfflineModeCard
                        syncAndCloudCard
                    }
                } else {
                    HStack(alignment: .top, spacing: 14) {
                        VStack(spacing: 9) {
                            healthCard
                            fullOfflineModeCard
                        }
                        .frame(width: 197)

                        syncAndCloudCard
                            .frame(maxWidth: .infinity)
                    }
                }

                // Row 3: Full-Width UltraFast Transfer (Apple Music Liquid Glass 3-segment pill)
                ultraFastCard

                // Row 4: Received File Location (Mac-local, Security-Scoped Bookmark)
                fileLocationCard

                // Row 5: Bottom 2-Column Bento Split (macOS Behavior | Reset + BMC + Check for Updates)
                if stackBentoColumns {
                    VStack(spacing: 15) {
                        macOSBehaviorCard
                        bottomRightActionStack
                    }
                } else {
                    HStack(alignment: .top, spacing: 18) {
                        macOSBehaviorCard
                            .frame(width: 257)
                        bottomRightActionStack
                            .frame(width: 257)
                    }
                }
            }
            .frame(width: contentWidth)
            .padding(.top, 96) // Clears macOS unified hidden-titlebar traffic lights (matches Figma y=60)
            .padding(.bottom, 120) // Keeps bottom cards comfortably above floating NHSNavPill
            .frame(maxWidth: .infinity)
        }
        .mask(
            LinearGradient(
                stops: [
                    .init(color: .clear, location: 0.0),
                    .init(color: .clear, location: 0.055),
                    .init(color: .black, location: 0.10),
                    .init(color: .black, location: 0.88),
                    .init(color: .black.opacity(0.25), location: 0.96),
                    .init(color: .clear, location: 1.0)
                ],
                startPoint: .top,
                endPoint: .bottom
            )
        )
        .onAppear {
            store.onSettingsOpened()
        }
        .onDisappear {
            store.onSettingsClosed()
        }
        .preferredColorScheme(.light)
        .confirmationDialog(
            "Enable Unencrypted LAN Transfer?",
            isPresented: Binding(
                get: { store.pendingUltraFastConfirmation != nil },
                set: { if !$0 { store.cancelUltraFastPolicyChange() } }
            ),
            titleVisibility: .visible
        ) {
            if let pending = store.pendingUltraFastConfirmation {
                Button("Enable \(pending.label)", role: .destructive) {
                    store.confirmUltraFastPolicyChange()
                }
            }
            Button("Cancel", role: .cancel) {
                store.cancelUltraFastPolicyChange()
            }
        } message: {
            Text("UltraFast Transfer disables encryption on local Wi-Fi file transfers for maximum speed. Cloud transfers remain end-to-end encrypted. Only use this on a trusted home network.")
        }
        .alert("Reset Pairing?", isPresented: $showResetPairingConfirm) {
            Button("Reset Pairing", role: .destructive) {
                store.resetPairing(useBiometrics: true)
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            if wakeupReceiver.isAndroidSubscribed && !store.sharedSettings.off {
                Text("This cancels any active transfer and unpairs your Mac from your Android device. Both devices will need to pair again.")
            } else {
                Text("Your Android device is not currently reachable for confirmation. Resetting will clear pairing on this Mac and stop active transfers; you may also need to reset on Android.")
            }
        }
        .alert("Could Not Open Link", isPresented: $showSupportFallbackAlert) {
            Button("Copy Link") {
                store.copySupportURLToPasteboard()
            }
            Button("OK", role: .cancel) {}
        } message: {
            Text("Unable to open Buy Me a Coffee in your browser. You can copy \(MacSettingsStore.supportURLString) instead.")
        }
        .alert(
            "Pairing Reset",
            isPresented: Binding(
                get: { store.resetPairingStatusMessage != nil },
                set: { if !$0 { store.resetPairingStatusMessage = nil } }
            )
        ) {
            Button("OK", role: .cancel) {
                store.resetPairingStatusMessage = nil
            }
        } message: {
            Text(store.resetPairingStatusMessage ?? "")
        }
    }

    // MARK: - BLE Shared Session Status Banner (shown only when needed)

    @ViewBuilder
    private var bleSessionBanner: some View {
        // Never flash a banner while a background toggle commit is in flight (.updating).
        let showBanner = (!store.sessionState.canEditSharedSettings || store.statusBannerMessage != nil)
            && !store.sessionState.isBusyUpdating
        if showBanner {
            HStack(spacing: 8) {
                if case .syncingSnapshot = store.sessionState {
                    ProgressView().controlSize(.mini)
                } else if case .updating = store.sessionState {
                    ProgressView().controlSize(.mini)
                } else if case .connecting = store.sessionState {
                    ProgressView().controlSize(.mini)
                } else if case .reconnecting = store.sessionState {
                    ProgressView().controlSize(.mini)
                } else {
                    Image(systemName: bannerIcon)
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundColor(bannerTint)
                }

                Text(store.statusBannerMessage ?? bannerText)
                    .font(.system(size: 11, weight: .medium))
                    .foregroundColor(.black.opacity(0.8))
                    .lineLimit(2)

                Spacer(minLength: 4)

                if shouldShowRetryButton {
                    Button {
                        store.retryConnectionAndSync()
                    } label: {
                        Text("Retry")
                            .font(.system(size: 11, weight: .semibold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(Capsule().fill(Color(red: 0.0, green: 0.48, blue: 1.0)))
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.94, hoverOpacity: 0.90))
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(Color.white.opacity(reduceTransparency ? 0.90 : 0.42))
                    .overlay(
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .stroke(bannerTint.opacity(0.28), lineWidth: 0.75)
                    )
            )
            .accessibilityElement(children: .combine)
            .transition(clipSyncBannerTransition(reduceMotion: reduceMotion))
        }
    }

    private var bannerIcon: String {
        switch store.sessionState {
        case .readOnlyPeerEditing: return "lock.fill"
        case .readOnlySchemaMismatch: return "exclamationmark.triangle.fill"
        case .unpaired: return "link.badge.plus"
        case .error: return "wifi.exclamationmark"
        default: return "dot.radiowaves.left.and.right"
        }
    }

    private var bannerTint: Color {
        switch store.sessionState {
        case .readOnlyPeerEditing: return Color(red: 0.275, green: 0.282, blue: 0.831)
        case .readOnlySchemaMismatch, .error: return .orange
        case .readyToEdit: return Color(red: 0.16, green: 0.65, blue: 0.31)
        default: return Color(red: 0.29, green: 0.31, blue: 0.41)
        }
    }

    private var bannerText: String {
        switch store.sessionState {
        case .unpaired:
            return "Pair with an Android device to edit shared settings."
        case .disconnected(let reason):
            return reason
        case .connecting:
            return "Connecting via Bluetooth…"
        case .syncingSnapshot:
            return "Syncing with Android…"
        case .updating:
            return "Saving change on both devices…"
        case .readOnlyPeerEditing(let peer, _):
            return "Settings currently being edited on \(peer) (read-only)."
        case .readOnlySchemaMismatch(let v):
            return "Incompatible settings version (\(v)). Update both apps to edit."
        case .reconnecting:
            return "Reconnecting to Android…"
        case .error(let msg, _):
            return msg
        case .readyToEdit:
            return "Synced over Bluetooth"
        }
    }

    private var shouldShowRetryButton: Bool {
        switch store.sessionState {
        case .disconnected, .error(_, true):
            return true
        default:
            return false
        }
    }

    // MARK: - Row 1: Cloud Daily Quota (Figma 567:24 — continuous warm orange gradient bar)

    @State private var lastAutoResetRefreshDate: Date?

    private func formatQuotaUsage(usedBytes: Int64, limitBytes: Int64) -> String {
        let usedGiB = Double(usedBytes) / 1_073_741_824.0
        let limitGiB = max(0.1, Double(limitBytes) / 1_073_741_824.0)
        if usedGiB >= 0.1 {
            return String(format: "%.1f / %.0f GB", usedGiB, limitGiB)
        }
        let usedMB = Double(usedBytes) / 1_048_576.0
        return String(format: "%.0f MB / %.0f GB", usedMB, limitGiB)
    }

    private var quotaHeroCard: some View {
        let isOffline = store.sharedSettings.off
        let usedBytes = store.quotaBytesUsed + store.quotaBytesReserved
        let fraction = isOffline ? 0.0 : min(1.0, max(0.0, store.quotaUsedFraction))

        return glassCard {
            VStack(alignment: .leading, spacing: 11) {
                HStack(spacing: 10) {
                    SettingsSquircleIcon(
                        systemName: isOffline ? SettingsSymbols.offlineCloud : "icloud.fill",
                        size: 28,
                        iconSize: 13
                    )
                    .contentTransition(.symbolEffect(.replace))
                    .animation(ClipSyncMotion.preferred(ClipSyncMotion.snappy, reduceMotion: reduceMotion), value: isOffline)

                    Text("Cloud Daily Quota")
                        .font(.system(size: 18, weight: .semibold))
                        .tracking(-0.54)
                        .foregroundColor(.black)

                    Spacer()

                    Button {
                        if !isOffline && !store.isLoadingQuota {
                            store.refreshQuota()
                        }
                    } label: {
                        HStack(spacing: 5) {
                            if store.isLoadingQuota && !isOffline {
                                ProgressView()
                                    .controlSize(.mini)
                                    .frame(width: 11, height: 11)
                            } else if !isOffline {
                                Image(systemName: SettingsSymbols.refreshQuota)
                                    .font(.system(size: 10, weight: .semibold))
                                    .foregroundColor(Color(red: 0.18, green: 0.31, blue: 0.81))
                            }

                            Text(isOffline ? "Offline" : formatQuotaUsage(usedBytes: usedBytes, limitBytes: store.quotaDailyLimit))
                                .font(.system(size: 11, weight: .semibold).monospacedDigit())
                                .foregroundColor(.black.opacity(0.80))
                                .contentTransition(.numericText())
                                .animation(ClipSyncMotion.preferred(ClipSyncMotion.snappy, reduceMotion: reduceMotion), value: usedBytes)
                        }
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(Color.white.opacity(0.55)))
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
                    .disabled(isOffline || store.isLoadingQuota)
                    .help(isOffline ? "Cloud disabled in Full Offline Mode" : "Refresh daily cloud quota")
                }

                // Continuous rounded progress bar with warm amber gradient matching Figma 587:20 / 588:21
                GeometryReader { geo in
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(Color(red: 0.714, green: 0.729, blue: 0.898))

                        LinearGradient(
                            stops: [
                                .init(color: .green, location: 0.0),
                                .init(color: .green, location: 0.35),
                                .init(color: .yellow, location: 0.55),
                                .init(color: .orange, location: 0.75),
                                .init(color: .red, location: 1.0)
                            ],
                            startPoint: .leading,
                            endPoint: .trailing
                        )
                        .mask(alignment: .leading) {
                            Capsule()
                                .frame(width: fraction > 0.005 ? max(12, geo.size.width * fraction) : 0)
                        }
                        .animation(reduceMotion ? nil : .spring(response: 0.45, dampingFraction: 0.82), value: fraction)
                    }
                }
                .frame(height: 8)
                .accessibilityLabel("Cloud quota used: \(Int(fraction * 100)) percent")

                TimelineView(.periodic(from: .now, by: 30)) { context in
                    HStack {
                        if isOffline {
                            Text("Cloud disabled in Full Offline Mode")
                        } else if let err = store.quotaError, !err.isEmpty {
                            Text("Quota unavailable — retry later")
                        } else if let resetDate = store.quotaResetDate {
                            Text(formatResetCountdown(until: resetDate, now: context.date))
                                .onChange(of: context.date) { _, now in
                                    if now >= resetDate && lastAutoResetRefreshDate != resetDate {
                                        lastAutoResetRefreshDate = resetDate
                                        store.refreshQuota()
                                    }
                                }
                        } else {
                            Text("Resets daily at 00:00 UTC")
                        }

                        Spacer()

                        Text("Local LAN never uses quota")
                    }
                    .font(.system(size: 10, weight: .medium))
                    .foregroundColor(.black.opacity(0.55))
                }
            }
            .padding(.horizontal, 15)
            .padding(.vertical, 14)
        }
        .opacity(isOffline ? 0.62 : 1.0)
        .animation(ClipSyncMotion.preferred(ClipSyncMotion.smooth, reduceMotion: reduceMotion), value: isOffline)
    }

    private func formatResetCountdown(until date: Date, now: Date = Date()) -> String {
        let remaining = date.timeIntervalSince(now)
        if remaining <= 0 { return "Resetting now…" }
        let secs = Int(remaining)
        let h = secs / 3600
        let m = (secs % 3600) / 60
        if h > 0 { return "Resets in \(h)h \(m)m" }
        if m > 0 { return "Resets in \(m)m" }
        return "Resets in < 1m"
    }

    // MARK: - Row 2 Left Top: Health (Figma 567:59 — Notifications + Bluetooth)

    private var visibleMissingHealthCount: Int {
        var count = 0
        if !store.notificationsAuthorized { count += 1 }
        if !isBluetoothSystemHealthy { count += 1 }
        return count
    }

    private var healthCard: some View {
        let missing = visibleMissingHealthCount
        return glassCard {
            VStack(alignment: .leading, spacing: 9) {
                HStack(spacing: 8) {
                    SettingsSquircleIcon(systemName: SettingsSymbols.systemHealth, size: 28, iconSize: 14)
                    Text("Health")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(.black)
                    Spacer()
                    if missing > 0 {
                        Text("\(missing)")
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(.black.opacity(0.85))
                            .contentTransition(.numericText(value: Double(missing)))
                            .frame(width: 18, height: 18)
                            .background(Circle().fill(Color(red: 1.0, green: 0.78, blue: 0.35)))
                            .transition(.scale(scale: 0.85).combined(with: .opacity))
                    } else {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.system(size: 14))
                            .foregroundColor(Color(red: 0.18, green: 0.70, blue: 0.36))
                            .symbolEffect(.bounce, value: missing)
                            .transition(.scale(scale: 0.85).combined(with: .opacity))
                    }
                }
                .animation(ClipSyncMotion.preferred(ClipSyncMotion.celebration, reduceMotion: reduceMotion), value: missing)

                Rectangle()
                    .fill(Color(red: 0.498, green: 0.514, blue: 0.537).opacity(0.65))
                    .frame(height: 0.75)

                healthRow(
                    icon: store.notificationsAuthorized ? "bell.badge.waveform.fill" : "bell.badge.slash.fill",
                    label: "Notifications",
                    isHealthy: store.notificationsAuthorized,
                    actionTitle: "Fix",
                    action: { store.requestOrOpenNotificationSettings() }
                )

                healthRow(
                    icon: isBluetoothSystemHealthy ? "antenna.radiowaves.left.and.right" : SettingsSymbols.bluetoothIssue,
                    label: bluetoothHealthLabel,
                    isHealthy: isBluetoothSystemHealthy,
                    actionTitle: "Fix",
                    action: { store.openBluetoothSettings() }
                )
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 11)
        }
        .frame(height: 119)
    }

    // MARK: - Row 2 Left Bottom: Full Offline Mode (Figma 619:260 — 197 × 56)

    private var fullOfflineModeCard: some View {
        let canEdit = store.sessionState.canEditSharedSettings
        return glassCard {
            HStack(spacing: 5) {
                SettingsSquircleIcon(systemName: SettingsSymbols.offlineCloud, size: 28, iconSize: 13)

                VStack(alignment: .leading, spacing: 1) {
                    Text("Full Offline Mode")
                        .font(.system(size: 12, weight: .semibold))
                        .tracking(-0.42)
                        .foregroundColor(.black)
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                    Text("BLE + local Wi-Fi")
                        .font(.system(size: 9.5, weight: .medium))
                        .foregroundColor(.black.opacity(0.55))
                        .lineLimit(1)
                        .fixedSize(horizontal: true, vertical: false)
                }

                Spacer(minLength: 2)

                glassSwitch(
                    "Full Offline Mode",
                    isOn: store.sharedSettings.off,
                    enabled: canEdit
                ) { value in
                    store.updateSharedSetting { $0.off = value }
                }
            }
            .padding(.horizontal, 9)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .opacity(canEdit ? 1.0 : 0.45)
            .animation(ClipSyncMotion.snappy, value: canEdit)
        }
        .frame(height: 56)
    }

    private var isBluetoothSystemHealthy: Bool {
        store.bluetoothAuthorization != .denied
            && store.bluetoothAuthorization != .restricted
            && store.bluetoothPowerState != .poweredOff
    }

    private var bluetoothHealthLabel: String {
        if store.bluetoothAuthorization == .denied || store.bluetoothAuthorization == .restricted {
            return "BT Denied"
        }
        if store.bluetoothPowerState == .poweredOff {
            return "BT Off"
        }
        return "Bluetooth"
    }

    private func healthRow(
        icon: String,
        label: String,
        isHealthy: Bool,
        actionTitle: String,
        action: @escaping () -> Void
    ) -> some View {
        HStack(spacing: 8) {
            Image(systemName: icon)
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(.black.opacity(0.82))
                .frame(width: 16)
                .contentTransition(.symbolEffect(.replace))
                .animation(ClipSyncMotion.snappy, value: icon)
            Text(label)
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(.black.opacity(0.88))
                .lineLimit(1)
            Spacer(minLength: 4)
            if isHealthy {
                Image(systemName: "checkmark.circle.fill")
                    .font(.system(size: 14))
                    .foregroundColor(Color(red: 0.18, green: 0.70, blue: 0.36))
                    .contentTransition(reduceMotion ? .identity : .symbolEffect(.replace))
                    .accessibilityLabel("\(label) enabled")
            } else {
                Button(action: action) {
                    Text(actionTitle)
                        .font(.system(size: 10, weight: .semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 3)
                        .background(Capsule().fill(Color(red: 0.0, green: 0.48, blue: 1.0)))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.93, hoverOpacity: 0.90))
                .accessibilityLabel("Fix \(label)")
            }
        }
        .frame(minHeight: 22)
    }

    // MARK: - Row 2 Right: Sync & Cloud (Figma 567:84 — 3 cloud toggles)

    private var syncAndCloudCard: some View {
        let canEdit = store.sessionState.canEditSharedSettings
        let cloudEnabled = canEdit && !store.sharedSettings.off

        return glassCard {
            VStack(alignment: .leading, spacing: 9.5) {
                HStack {
                    Text("Sync & Cloud")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(.black.opacity(0.62))
                    Spacer()
                    sharedBadge(isEditable: canEdit)
                }

                sharedToggleRow(
                    icon: "icloud.and.arrow.up.fill",
                    title: "Auto-send via Cloud",
                    subtitle: "When devices are on different networks",
                    isOn: store.sharedSettings.asc,
                    enabled: cloudEnabled
                ) { next in
                    store.updateSharedSetting { $0.asc = next }
                }

                Rectangle()
                    .fill(Color(red: 0.612, green: 0.667, blue: 0.780).opacity(0.32))
                    .frame(height: 0.75)

                sharedToggleRow(
                    icon: SettingsSymbols.autoContinueCloud,
                    title: "Resume interrupted transfers",
                    subtitle: "Automatically resume interrupted transfers",
                    isOn: store.sharedSettings.acd,
                    enabled: cloudEnabled
                ) { next in
                    store.updateSharedSetting { $0.acd = next }
                }

                Rectangle()
                    .fill(Color(red: 0.612, green: 0.667, blue: 0.780).opacity(0.32))
                    .frame(height: 0.75)

                sharedToggleRow(
                    icon: "wifi.exclamationmark.circle.fill",
                    title: "Wi-Fi Stall Fallback",
                    subtitle: "Switch to cloud when local transfer stalls",
                    isOn: store.sharedSettings.fcs,
                    enabled: cloudEnabled
                ) { next in
                    store.updateSharedSetting { $0.fcs = next }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 12)
        }
        .frame(height: 184)
    }

    private func sharedToggleRow(
        icon: String,
        title: String,
        subtitle: String,
        isOn: Bool,
        enabled: Bool,
        onToggle: @escaping (Bool) -> Void
    ) -> some View {
        HStack(spacing: 8) {
            SettingsSquircleIcon(systemName: icon, size: 26, iconSize: 12)
            VStack(alignment: .leading, spacing: 1) {
                Text(title)
                    .font(.system(size: 12, weight: .semibold))
                    .tracking(-0.36)
                    .foregroundColor(.black)
                    .lineLimit(1)
                Text(subtitle)
                    .font(.system(size: 9.5, weight: .regular))
                    .foregroundColor(.black.opacity(0.56))
                    .lineLimit(1)
                    .minimumScaleFactor(0.92)
            }
            Spacer(minLength: 4)
            glassSwitch(title, isOn: isOn, enabled: enabled, onChange: onToggle)
        }
        .opacity(enabled ? 1.0 : 0.45)
        .animation(ClipSyncMotion.snappy, value: enabled)
    }

    // MARK: - Row 3: UltraFast Transfer (Figma 567:129)

    private var ultraFastCard: some View {
        let canEdit = store.sessionState.canEditSharedSettings
        return glassCard {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 10) {
                    SettingsSquircleIcon(assetName: "ultrafast_speed", size: 28, iconSize: 16)
                    VStack(alignment: .leading, spacing: 1) {
                        Text("UltraFast Transfer")
                            .font(.system(size: 14, weight: .semibold))
                            .foregroundColor(.black)
                        Text("Unencrypted on trusted Wi-Fi · Cloud stays encrypted")
                            .font(.system(size: 11, weight: .regular))
                            .foregroundColor(.black.opacity(0.56))
                    }
                    Spacer()
                    sharedBadge(isEditable: canEdit)
                }

                ultraFastPicker(enabled: canEdit)
            }
            .padding(14)
        }
    }

    @ViewBuilder
    private func ultraFastPicker(enabled: Bool) -> some View {
        let picker = Picker(
            "UltraFast Transfer",
            selection: Binding(
                get: { store.sharedSettings.uf },
                set: { newValue in
                    if newValue != store.sharedSettings.uf {
                        store.requestUltraFastPolicyChange(newValue)
                    }
                }
            )
        ) {
            ForEach(UltraFastModePolicy.allCases, id: \.self) { option in
                Text(option.label).tag(option)
            }
        }
        .labelsHidden()
        .controlSize(.extraLarge)
        .disabled(!enabled)
        .environment(\.colorScheme, .light)

        if #available(macOS 27.0, *) {
            picker
                .pickerStyle(.tabs)
                .buttonSizing(.flexible)
                .buttonBorderShape(.capsule)
        } else if #available(macOS 26.0, *) {
            picker
                .pickerStyle(.segmented)
                .buttonSizing(.flexible)
                .buttonBorderShape(.capsule)
        } else {
            picker.pickerStyle(.segmented)
        }
    }

    // MARK: - Row 4: Received File Location (Figma 567:147)

    private var fileLocationCard: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 6) {
                HStack(spacing: 10) {
                    SettingsSquircleIcon(systemName: SettingsSymbols.receivedFolder, size: 32, iconSize: 15)

                    Rectangle()
                        .fill(Color.black.opacity(0.14))
                        .frame(width: 1, height: 30)

                    VStack(alignment: .leading, spacing: 1) {
                        Text("Received File Location")
                            .font(.system(size: 15, weight: .semibold))
                            .tracking(-0.45)
                            .foregroundColor(.black)
                            .lineLimit(1)
                        Text("Where incoming files are saved")
                            .font(.system(size: 11.5, weight: .regular))
                            .foregroundColor(.black.opacity(0.56))
                            .lineLimit(1)
                    }

                    Spacer(minLength: 6)

                    // Frosted folder info capsule matching Figma 625:506
                    HStack(spacing: 6) {
                        Text(store.downloadFolderName)
                            .font(.system(size: 11, weight: .medium))
                            .foregroundColor(.black.opacity(0.85))
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .frame(maxWidth: 74, alignment: .trailing)

                        if store.isDefaultDownloadFolder {
                            Text("DEFAULT")
                                .font(.system(size: 8.5, weight: .bold))
                                .foregroundColor(Color(red: 0.18, green: 0.31, blue: 0.81))
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(Capsule().fill(Color(red: 0.667, green: 0.722, blue: 0.953).opacity(0.65)))
                                .transition(.opacity.combined(with: .scale(scale: 0.9)))
                        } else {
                            Button("Reset") {
                                store.resetDownloadFolderToDefault()
                            }
                            .font(.system(size: 9.5, weight: .semibold))
                            .foregroundColor(Color(red: 0.18, green: 0.31, blue: 0.81))
                            .buttonStyle(TactileButtonStyle(pressedScale: 0.92, hoverOpacity: 0.75))
                            .transition(.opacity.combined(with: .scale(scale: 0.9)))
                        }

                        Rectangle()
                            .fill(Color.black.opacity(0.14))
                            .frame(width: 1, height: 15)

                        Button {
                            store.revealDownloadFolderInFinder()
                        } label: {
                            Image(systemName: "arrow.up.forward.square")
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundColor(.black.opacity(0.72))
                                .frame(width: 20, height: 20)
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.88, hoverOpacity: 0.75))
                        .help("Reveal in Finder")
                        .accessibilityLabel("Reveal received files folder in Finder")
                    }
                    .animation(ClipSyncMotion.snappy, value: store.isDefaultDownloadFolder)
                    .padding(.horizontal, 10)
                    .frame(height: 28)
                    .background(
                        Capsule()
                            .fill(Color.white.opacity(reduceTransparency ? 0.88 : 0.38))
                            .shadow(color: Color.black.opacity(0.08), radius: 5, x: 0, y: 0)
                    )

                    Button {
                        store.chooseDownloadFolder()
                    } label: {
                        Text("Change")
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundColor(.black.opacity(0.88))
                            .padding(.horizontal, 14)
                            .frame(height: 28)
                            .background(
                                Capsule()
                                    .fill(Color.white.opacity(0.78))
                                    .overlay(Capsule().stroke(Color.white.opacity(0.9), lineWidth: 0.75))
                            )
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
                }

                if let warning = store.downloadFolderWarning {
                    Text(warning)
                        .font(.system(size: 10, weight: .medium))
                        .foregroundColor(.orange)
                        .padding(.leading, 44)
                        .transition(.opacity.combined(with: .move(edge: .top)))
                }
            }
            .animation(ClipSyncMotion.snappy, value: store.downloadFolderWarning != nil)
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
        }
        .frame(minHeight: 60)
    }

    // MARK: - Row 5 Left: macOS Behavior (Figma 567:163 — 257 × 222)

    private var macOSBehaviorCard: some View {
        glassCard {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 6) {
                    Image(systemName: SettingsSymbols.macBehaviorHeader)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(.black.opacity(0.55))
                    Text("macOS Behavior")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(.black.opacity(0.62))
                }
                .padding(.bottom, 2)

                localToggleRow(
                    title: "Launch at Login",
                    isOn: store.launchAtLoginStatus == .enabled,
                    onToggle: { store.setLaunchAtLogin($0) }
                )
                if store.launchAtLoginStatus == .requiresApproval {
                    Button("Approve in Login Items…") {
                        store.openLoginItemsSettings()
                    }
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundColor(Color(red: 0.0, green: 0.48, blue: 1.0))
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.78))
                    .transition(.opacity.combined(with: .move(edge: .top)))
                }

                behaviorDivider

                localToggleRow(
                    title: "Show in Dock",
                    isOn: store.showDockIconWhenPaired,
                    onToggle: { store.setShowDockIconWhenPaired($0) }
                )

                behaviorDivider

                localToggleRow(
                    title: "Sharing Shelf",
                    isOn: store.sharingShelfEnabled,
                    onToggle: { store.setSharingShelfEnabled($0) }
                )

                behaviorDivider

                localToggleRow(
                    title: "Keep Awake on Transfer",
                    isOn: store.keepMacAwakeDuringTransfers,
                    onToggle: { store.setKeepMacAwakeDuringTransfers($0) }
                )

                behaviorDivider

                localToggleRow(
                    title: "Auto-check Updates",
                    isOn: store.autoCheckUpdatesOnLaunch,
                    onToggle: { store.setAutoCheckUpdatesOnLaunch($0) }
                )
            }
            .padding(.horizontal, 15)
            .padding(.vertical, 14)
        }
        .frame(minHeight: 222)
    }

    private var behaviorDivider: some View {
        Rectangle()
            .fill(Color(red: 0.612, green: 0.667, blue: 0.780).opacity(0.45))
            .frame(height: 1.2)
    }

    private func glassSwitch(
        _ title: String,
        isOn: Bool,
        enabled: Bool = true,
        controlSize: ControlSize = .small,
        onChange: @escaping (Bool) -> Void
    ) -> some View {
        Toggle(title, isOn: Binding(get: { isOn }, set: onChange))
            .toggleStyle(.switch)
            .labelsHidden()
            .controlSize(controlSize)
            .disabled(!enabled)
            .environment(\.colorScheme, .light)
    }

    private func localToggleRow(
        title: String,
        isOn: Bool,
        enabled: Bool = true,
        onToggle: @escaping (Bool) -> Void
    ) -> some View {
        HStack {
            Text(title)
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(.black.opacity(0.88))
                .lineLimit(1)
            Spacer(minLength: 6)
            glassSwitch(title, isOn: isOn, enabled: enabled, onChange: onToggle)
        }
        .opacity(enabled ? 1.0 : 0.45)
        .frame(minHeight: 22)
    }

    // MARK: - Row 5 Right: 3 Android-Matched Action Cards (Reset Slider, Support Slider, Check for Updates)

    private var bottomRightActionStack: some View {
        VStack(spacing: 15) {
            MacResetPairingSlider(
                isResetting: store.isResettingPairing,
                enabled: PairingManager.shared.isPaired,
                reduceMotion: reduceMotion,
                onResetTriggered: {
                    showResetPairingConfirm = true
                }
            )

            MacSupportSlider(
                reduceMotion: reduceMotion,
                onSupportTriggered: {
                    if !store.openSupportURL() {
                        showSupportFallbackAlert = true
                    }
                }
            )

            MacCheckUpdatesCard(
                installedVersion: store.installedVersionDisplay,
                updateManager: updateManager,
                reduceTransparency: reduceTransparency,
                onCheckUpdates: {
                    UpdateWindowController.shared.showWindow()
                    updateManager.checkForUpdate(manual: true)
                }
            )
        }
    }

    // MARK: - Shared Helpers

    @ViewBuilder
    private func glassCard<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        if reduceTransparency {
            ZStack {
                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .fill(Color.white.opacity(0.88))
                    .overlay(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .stroke(Color.black.opacity(0.08), lineWidth: 0.75)
                    )
                content()
            }
        } else {
            InnerGlassCard(content: content)
        }
    }

    private func sharedBadge(isEditable: Bool) -> some View {
        HStack(spacing: 3) {
            Image(systemName: isEditable ? "link" : "lock.fill")
                .font(.system(size: 8.5, weight: .semibold))
            Text(isEditable ? "Synced" : "Locked")
                .font(.system(size: 9, weight: .semibold))
        }
        .foregroundColor(
            isEditable
                ? Color(red: 0.16, green: 0.56, blue: 0.32)
                : Color.black.opacity(0.45)
        )
        .padding(.horizontal, 6)
        .padding(.vertical, 2)
        .background(Capsule().fill(Color.white.opacity(0.52)))
        .animation(ClipSyncMotion.snappy, value: isEditable)
    }
}

// MARK: - Android-Matched Slide to Reset Pairing (257 × 64, bouncy drag physics)

private struct MacResetPairingSlider: View {
    let isResetting: Bool
    let enabled: Bool
    let reduceMotion: Bool
    let onResetTriggered: () -> Void

    @State private var dragOffset: CGFloat = 0
    @State private var isHolding = false
    @State private var dragVelocity: CGFloat = 0
    @State private var lastTranslation: CGFloat = 0
    @State private var didFire = false

    private let cardHeight: CGFloat = 64
    private let trackHeight: CGFloat = 46
    private let thumbWidth: CGFloat = 48
    private let thumbHeight: CGFloat = 46
    private let outerInset: CGFloat = 7

    var body: some View {
        GeometryReader { geo in
            let maxDrag = max(1, geo.size.width - (outerInset * 2) - thumbWidth)
            let progress = min(1, max(0, dragOffset / maxDrag))
            let tilt = (reduceMotion || !isHolding) ? 0 : min(6.5, max(-6.5, Double(dragVelocity) * 0.22))

            ZStack(alignment: .leading) {
                // Outer frosted capsule pill (Figma 647:151)
                Capsule()
                    .fill(Color.white.opacity(0.60))
                    .overlay(Capsule().stroke(Color.white.opacity(0.75), lineWidth: 0.75))
                    .shadow(color: Color.black.opacity(0.08), radius: 5, x: 0, y: 4)

                // Inner recessed lavender track (Figma 647:152)
                ZStack {
                    Capsule()
                        .fill(Color(red: 0.831, green: 0.851, blue: 0.988))
                        .shadow(color: Color.white.opacity(0.9), radius: 4, x: 0, y: 0)
                        .overlay(
                            Capsule()
                                .fill(Color(red: 0.827, green: 0.153, blue: 0.157).opacity(0.14 * progress))
                        )
                        .overlay(
                            Capsule()
                                .stroke(Color(red: 0.729, green: 0.765, blue: 0.992).opacity(0.7), lineWidth: 1.5)
                        )

                    HStack(spacing: 0) {
                        Spacer(minLength: thumbWidth + 8)

                        Text(isResetting ? "Resetting Pairing…" : "Slide to Reset Pairing")
                            .font(.system(size: 13, weight: .semibold))
                            .tracking(-0.38)
                            .foregroundColor(Color(red: 0.827, green: 0.153, blue: 0.157))
                            .lineLimit(1)
                            .minimumScaleFactor(0.92)
                            .opacity(max(0, 1.0 - progress * 1.15))
                            .offset(x: reduceMotion ? 0 : progress * 16)

                        Spacer(minLength: 6)

                        SliderChevronGroup(color: Color(red: 0.616, green: 0.651, blue: 0.925))
                            .opacity(max(0, 1.0 - progress * 1.35))
                            .offset(x: reduceMotion ? 0 : progress * 10)
                            .padding(.trailing, 12)
                    }
                }
                .frame(height: trackHeight)
                .padding(.horizontal, 8)

                // Draggable red rounded-square thumb (Figma 647:165)
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(Color(red: 0.875, green: 0.157, blue: 0.165).opacity(0.92))
                        .overlay(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                                .stroke(Color.white, lineWidth: 3.2)
                        )
                        .shadow(color: Color.black.opacity(0.24), radius: 6, x: 0, y: 2)

                    if isResetting {
                        ProgressView()
                            .controlSize(.small)
                            .tint(.white)
                    } else if NSImage(named: "settings_broken_link") != nil {
                        Image("settings_broken_link")
                            .renderingMode(.template)
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(width: 22, height: 22)
                            .foregroundColor(.white)
                    } else {
                        Image(systemName: "link")
                            .font(.system(size: 18, weight: .bold))
                            .foregroundColor(.white)
                    }
                }
                .frame(width: thumbWidth, height: thumbHeight)
                .scaleEffect(isHolding && !reduceMotion ? 1.09 : 1.0)
                .rotationEffect(.degrees(tilt))
                .offset(x: outerInset + dragOffset)
                .animation(.spring(response: 0.28, dampingFraction: 0.55), value: isHolding)
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            guard enabled && !isResetting else { return }
                            if !isHolding {
                                isHolding = true
                                lastTranslation = value.translation.width
                            }
                            let delta = value.translation.width - lastTranslation
                            dragVelocity = delta
                            lastTranslation = value.translation.width
                            dragOffset = min(maxDrag, max(0, value.translation.width))
                        }
                        .onEnded { _ in
                            guard enabled && !isResetting else { return }
                            isHolding = false
                            dragVelocity = 0
                            let threshold = maxDrag * 0.82
                            if dragOffset >= threshold && !didFire {
                                didFire = true
                                NSHapticFeedbackManager.defaultPerformer.perform(.levelChange, performanceTime: .now)
                                onResetTriggered()
                            }
                            withAnimation(reduceMotion ? .easeOut(duration: 0.15) : .spring(response: 0.42, dampingFraction: 0.58)) {
                                dragOffset = 0
                            }
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                                didFire = false
                            }
                        }
                )
            }
        }
        .frame(height: cardHeight)
        .opacity(enabled ? 1.0 : 0.55)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Slide to Reset Pairing")
        .accessibilityHint("Unpairs this Mac from your Android device.")
        .accessibilityAction(named: Text("Reset Pairing")) {
            if enabled && !isResetting {
                onResetTriggered()
            }
        }
    }
}

// MARK: - Android-Matched Support / Buy Me a Coffee Slider (257 × 64 + continuous cup wiggle)

private struct MacSupportSlider: View {
    let reduceMotion: Bool
    let onSupportTriggered: () -> Void

    @State private var dragOffset: CGFloat = 0
    @State private var isHolding = false
    @State private var dragVelocity: CGFloat = 0
    @State private var lastTranslation: CGFloat = 0
    @State private var didFire = false

    // Periodic playful wiggle for the Buy Me a Coffee cup icon while the screen is visible
    @State private var cupWiggleAngle: Double = 0
    @State private var cupWiggleScale: CGFloat = 1.0
    @State private var isVisible = false

    private let cardHeight: CGFloat = 64
    private let trackHeight: CGFloat = 46
    private let thumbWidth: CGFloat = 48
    private let thumbHeight: CGFloat = 46
    private let outerInset: CGFloat = 7

    var body: some View {
        GeometryReader { geo in
            let maxDrag = max(1, geo.size.width - (outerInset * 2) - thumbWidth)
            let progress = min(1, max(0, dragOffset / maxDrag))
            let tilt = (reduceMotion || !isHolding) ? 0 : min(6.5, max(-6.5, Double(dragVelocity) * 0.22))

            ZStack(alignment: .leading) {
                // Outer frosted capsule pill (Figma 647:191)
                Capsule()
                    .fill(Color.white.opacity(0.60))
                    .overlay(Capsule().stroke(Color.white.opacity(0.75), lineWidth: 0.75))
                    .shadow(color: Color.black.opacity(0.08), radius: 5, x: 0, y: 4)

                // Recessed warm yellow track (Figma 647:192)
                ZStack {
                    Capsule()
                        .fill(Color(red: 0.949, green: 0.863, blue: 0.310).opacity(0.40))
                        .shadow(color: Color.white.opacity(0.85), radius: 4, x: 0, y: 0)
                        .overlay(
                            Capsule()
                                .fill(Color(red: 1.0, green: 0.867, blue: 0.0).opacity(0.22 * progress))
                        )
                        .overlay(
                            Capsule()
                                .stroke(Color(red: 1.0, green: 0.867, blue: 0.0).opacity(0.42), lineWidth: 1.2)
                        )

                    HStack(spacing: 0) {
                        Spacer(minLength: thumbWidth + 8)

                        Text("Need some Support <3")
                            .font(.system(size: 13, weight: .semibold))
                            .tracking(-0.38)
                            .foregroundColor(Color(red: 0.275, green: 0.259, blue: 0.165))
                            .lineLimit(1)
                            .minimumScaleFactor(0.92)
                            .opacity(max(0, 1.0 - progress * 1.15))
                            .offset(x: reduceMotion ? 0 : progress * 16)

                        Spacer(minLength: 6)

                        SliderChevronGroup(color: Color(red: 0.659, green: 0.616, blue: 0.306))
                            .opacity(max(0, 1.0 - progress * 1.35))
                            .offset(x: reduceMotion ? 0 : progress * 10)
                            .padding(.trailing, 12)
                    }
                }
                .frame(height: trackHeight)
                .padding(.horizontal, 8)

                // Protruding yellow rounded-square thumb with continuously wiggling BMC cup (Figma 647:207)
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(Color(red: 1.0, green: 0.867, blue: 0.0))
                        .overlay(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                                .stroke(Color.white, lineWidth: 3.2)
                        )
                        .shadow(color: Color.black.opacity(0.22), radius: 6, x: 0, y: 2)

                    Group {
                        if NSImage(named: "settings_bmc_cup") != nil {
                            Image("settings_bmc_cup")
                                .resizable()
                                .aspectRatio(contentMode: .fit)
                                .frame(width: 22, height: 26)
                        } else {
                            Image(systemName: "cup.and.saucer.fill")
                                .font(.system(size: 18, weight: .semibold))
                                .foregroundColor(Color(red: 0.051, green: 0.047, blue: 0.133))
                        }
                    }
                    .scaleEffect(isHolding ? 1.0 : cupWiggleScale)
                    .rotationEffect(.degrees(isHolding ? 0 : cupWiggleAngle))
                }
                .frame(width: thumbWidth, height: thumbHeight)
                .scaleEffect(isHolding && !reduceMotion ? 1.09 : 1.0)
                .rotationEffect(.degrees(tilt))
                .offset(x: outerInset + dragOffset)
                .animation(.spring(response: 0.28, dampingFraction: 0.55), value: isHolding)
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            if !isHolding {
                                isHolding = true
                                lastTranslation = value.translation.width
                            }
                            let delta = value.translation.width - lastTranslation
                            dragVelocity = delta
                            lastTranslation = value.translation.width
                            dragOffset = min(maxDrag, max(0, value.translation.width))
                        }
                        .onEnded { _ in
                            isHolding = false
                            dragVelocity = 0
                            let threshold = maxDrag * 0.75
                            if dragOffset >= threshold && !didFire {
                                didFire = true
                                NSHapticFeedbackManager.defaultPerformer.perform(.alignment, performanceTime: .now)
                                onSupportTriggered()
                            }
                            withAnimation(reduceMotion ? .easeOut(duration: 0.15) : .spring(response: 0.42, dampingFraction: 0.58)) {
                                dragOffset = 0
                            }
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                                didFire = false
                            }
                        }
                )
            }
        }
        .frame(height: cardHeight)
        .onAppear {
            isVisible = true
        }
        .onDisappear {
            isVisible = false
            cupWiggleAngle = 0
            cupWiggleScale = 1.0
        }
        .task(id: isVisible) {
            guard isVisible, !reduceMotion else { return }
            // Initial gentle delay, then wiggle periodically while the screen is visible.
            try? await Task.sleep(nanoseconds: 650_000_000)
            while !Task.isCancelled && isVisible {
                if !isHolding {
                    await performCupWiggle()
                }
                try? await Task.sleep(nanoseconds: 2_200_000_000)
            }
        }
        .help("Slide to open Buy Me a Coffee and support ClipSync")
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("Need some Support. Slide to open Buy Me a Coffee.")
        .accessibilityAction(named: Text("Open Buy Me a Coffee")) {
            onSupportTriggered()
        }
    }

    @MainActor
    private func performCupWiggle() async {
        let keyframes: [(angle: Double, scale: CGFloat, duration: Double)] = [
            (-12, 1.08, 0.085),
            (12,  1.08, 0.095),
            (-9,  1.05, 0.085),
            (8,   1.04, 0.085),
            (-4,  1.02, 0.075),
            (0,   1.00, 0.090)
        ]
        for frame in keyframes {
            guard !Task.isCancelled && isVisible && !isHolding else {
                cupWiggleAngle = 0
                cupWiggleScale = 1.0
                return
            }
            withAnimation(.easeInOut(duration: frame.duration)) {
                cupWiggleAngle = frame.angle
                cupWiggleScale = frame.scale
            }
            try? await Task.sleep(nanoseconds: UInt64(frame.duration * 1_000_000_000))
        }
    }
}

// MARK: - 3-Chevron Slider Hint (matches Android SliderChevronGroup)

private struct SliderChevronGroup: View {
    let color: Color

    var body: some View {
        HStack(spacing: 3.5) {
            ForEach(0..<3, id: \.self) { index in
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundColor(color.opacity(0.65 + Double(index) * 0.15))
            }
        }
    }
}

// MARK: - Android-Matched Check for Updates Card (257 × 64, properly fitted)

private struct MacCheckUpdatesCard: View {
    let installedVersion: String
    @ObservedObject var updateManager: MacUpdateManager
    let reduceTransparency: Bool
    let onCheckUpdates: () -> Void

    private var isChecking: Bool {
        updateManager.isCheckingForUpdate || updateManager.isDownloading
    }

    private var buttonLabel: String {
        if updateManager.isCheckingForUpdate { return "Checking…" }
        if updateManager.isDownloading { return "Downloading…" }
        if updateManager.updateAvailable != nil { return "View Update" }
        if updateManager.updateError != nil { return "Retry Check" }
        return "Check Updates"
    }

    private var headerTitle: String {
        if let rel = updateManager.updateAvailable {
            return "Update v\(rel.version)"
        }
        if updateManager.isUpToDate {
            return "Up to Date"
        }
        return "Check for Updates"
    }

    var body: some View {
        HStack(spacing: 9) {
            // Left 38×38 update icon badge (Figma 647:210)
            ZStack {
                RoundedRectangle(cornerRadius: 11, style: .continuous)
                    .fill(Color(red: 0.820, green: 0.851, blue: 0.973))
                    .frame(width: 38, height: 38)

                Image(systemName: SettingsSymbols.checkUpdatesIdle)
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundColor(Color(red: 0.18, green: 0.31, blue: 0.81))
            }

            VStack(alignment: .leading, spacing: 5) {
                Text(headerTitle)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(.black)
                    .lineLimit(1)

                HStack(spacing: 6) {
                    // Compact version pill (sized so it never collides with the action button)
                    HStack(spacing: 2) {
                        Text("Current:")
                            .foregroundColor(Color(red: 0.263, green: 0.275, blue: 0.341))
                        Text("v\(installedVersion)")
                            .fontWeight(.semibold)
                            .foregroundColor(.black)
                    }
                    .font(.system(size: 9.5, weight: .medium).monospacedDigit())
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
                    .padding(.horizontal, 7)
                    .frame(height: 22)
                    .background(
                        Capsule()
                            .fill(Color.white.opacity(0.72))
                            .overlay(Capsule().stroke(Color.white, lineWidth: 0.75))
                    )

                    // Primary blue action pill
                    Button(action: onCheckUpdates) {
                        HStack(spacing: 4) {
                            if isChecking {
                                ProgressView()
                                    .controlSize(.mini)
                                    .tint(.white)
                                    .frame(width: 11, height: 11)
                            } else {
                                Image(systemName: SettingsSymbols.checkUpdatesIdle)
                                    .font(.system(size: 10.5, weight: .semibold))
                                    .foregroundColor(.white)
                            }

                            Text(buttonLabel)
                                .font(.system(size: 10, weight: .semibold))
                                .foregroundColor(.white)
                                .lineLimit(1)
                                .minimumScaleFactor(0.84)
                        }
                        .padding(.horizontal, 7)
                        .frame(maxWidth: .infinity)
                        .frame(height: 26)
                        .background(
                            Capsule()
                                .fill(Color(red: 0.0, green: 0.478, blue: 1.0))
                        )
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
                    .disabled(isChecking)
                }
            }
            .animation(ClipSyncMotion.snappy, value: headerTitle)
            .animation(ClipSyncMotion.snappy, value: buttonLabel)
            .animation(ClipSyncMotion.snappy, value: isChecking)
        }
        .padding(.horizontal, 9)
        .frame(height: 64)
        .background(
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .fill(Color.white.opacity(reduceTransparency ? 0.90 : 0.62))
                .overlay(
                    RoundedRectangle(cornerRadius: 20, style: .continuous)
                        .stroke(Color.white.opacity(0.75), lineWidth: 0.75)
                )
                .shadow(color: Color.black.opacity(0.08), radius: 5, x: 0, y: 4)
        )
        .accessibilityElement(children: .contain)
        .accessibilityLabel("Check for Updates. Current version v\(installedVersion).")
    }
}

// MARK: - Verified SF Symbols 6 & 7 Catalog (with macOS 14.6 fallbacks)

private enum SettingsSymbols {
    static var checkUpdatesIdle: String {
        if #available(macOS 15.0, *) { return "arrow.trianglehead.2.clockwise.rotate.90" }
        return "arrow.triangle.2.circlepath"
    }

    static var refreshQuota: String {
        if #available(macOS 15.0, *) { return "arrow.trianglehead.clockwise" }
        return "arrow.clockwise"
    }

    static var offlineCloud: String {
        return "icloud.slash"
    }

    static var systemHealth: String {
        return "checkmark.shield.fill"
    }

    static var bluetoothIssue: String {
        if #available(macOS 15.0, *) { return "antenna.radiowaves.left.and.right.slash.circle.fill" }
        return "antenna.radiowaves.left.and.right.slash"
    }

    static var autoContinueCloud: String {
        if #available(macOS 15.0, *) { return "arrow.trianglehead.2.clockwise.rotate.90.icloud.fill" }
        return "arrow.triangle.2.circlepath.icloud.fill"
    }

    static var receivedFolder: String {
        return "folder.fill"
    }

    static var macBehaviorHeader: String {
        return "macwindow"
    }
}

// MARK: - Redesigned Blue Squircle Icon Tile (Figma #AAB8F3 + #2E4FCF)

private struct SettingsSquircleIcon: View {
    var systemName: String? = nil
    var assetName: String? = nil
    var size: CGFloat = 28
    var iconSize: CGFloat = 13

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(Color(red: 0.667, green: 0.722, blue: 0.953))
                .frame(width: size, height: size)
            if let assetName {
                Image(assetName)
                    .renderingMode(.template)
                    .resizable()
                    .scaledToFit()
                    .frame(width: iconSize, height: iconSize)
                    .foregroundColor(Color(red: 0.180, green: 0.310, blue: 0.812))
            } else if let systemName {
                Image(systemName: systemName)
                    .font(.system(size: iconSize, weight: .semibold))
                    .symbolRenderingMode(.monochrome)
                    .foregroundColor(Color(red: 0.180, green: 0.310, blue: 0.812))
            }
        }
    }
}
