// NewHomeScreen.swift
// Main dashboard screen with bento layout, quick actions, and floating bottom navigation.

import SwiftUI
import AppKit
import UniformTypeIdentifiers

// MARK: - Navigation Tab

enum MacNavigationTab: CaseIterable {
    case home, history, settings

    var title: String {
        switch self {
        case .home:     return "Home"
        case .history:  return "History"
        case .settings: return "Settings"
        }
    }
    var iconName: String {
        switch self {
        case .home:     return "square.grid.2x2.fill"
        case .history:  return "clock.fill"
        case .settings: return "gearshape.fill"
        }
    }
}

// MARK: - NewHomeScreen

struct NewHomeScreen: View {
    @ObservedObject private var clipboardManager = ClipboardManager.shared
    @ObservedObject private var pairingManager   = PairingManager.shared
    @ObservedObject private var server        = ClipSyncServer.shared
    @ObservedObject private var updateManager    = MacUpdateManager.shared

    @State private var currentTab: MacNavigationTab = .home
    @State private var contentOpacity: Double = 0
    @State private var contentOffset: CGFloat = 20
    @State private var navigateToRePair  = false
    @State private var showResetConfirm  = false
    @State private var showDiagnosticConsole = false
    @State private var isFileDragTargeted = false

    var body: some View {
        ZStack(alignment: .top) {

            MeshBackground(introProgress: 1.0, shouldAnimate: false)
                .ignoresSafeArea()

            if currentTab == .home {
                VStack(alignment: .leading, spacing: 20) {

                    NHSTransferCard()

                    HStack(alignment: .top, spacing: 15) {

                        // LEFT COLUMN: w=170
                        VStack(spacing: 20) {
                            NHSDeviceCard(deviceName: pairingManager.pairedDeviceName)
                            NHSSyncCard()
                        }

                        // RIGHT COLUMN: w=345
                        VStack(alignment: .leading, spacing: 20) {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 7.5) {
                                    NHSRePairButton {
                                        pairingManager.clearPairing {
                                            navigateToRePair = true
                                        } onFailure: { _ in
                                            navigateToRePair = true
                                        }
                                    }
                                    .frame(width: 110, height: 100)
                                    NHSQuickActionCard(iconName: "paperplane.fill",
                                                      title: "Send File") {
                                        let panel = NSOpenPanel()
                                        panel.allowsMultipleSelection = true
                                        panel.canChooseDirectories = false
                                        panel.canChooseFiles = true
                                        panel.title = "Select files to send to Android"
                                        if panel.runModal() == .OK {
                                            ClipSyncServer.shared.sendFiles(urls: panel.urls)
                                        }
                                    }
                                    NHSQuickActionCard(iconName: "stethoscope.circle.fill",
                                                      title: "Repair") {
                                        showDiagnosticConsole = true
                                    }
                                }
                                // Give buttons room to breathe when scaling so they don't clip against ScrollView bounds
                                .padding(.vertical, 10)
                                .padding(.horizontal, 15)
                            }
                            // Expand the clipping bounds by 30px to fit the 15px internal padding
                            .frame(width: 345 + 30)
                            // Shift the whole view left by 15px and up by 15px to perfectly align with the original layout grid
                            .offset(x: -15, y: -15)
                            .padding(.bottom, -30) // Remove the extra vertical height from layout footprint
                            NHSClipboardHistoryCard(showResetConfirm: $showResetConfirm)
                        }
                    }
                }
                .padding(.top, 115)
                .padding(.leading, 45)
                .padding(.trailing, 15)
                .opacity(contentOpacity)
                .offset(y: contentOffset)
                .transition(.asymmetric(
                    insertion: .opacity.combined(with: .offset(x: -20)),
                    removal:   .opacity.combined(with: .offset(x: -20))
                ))
            } else if currentTab == .history {
                NHSHistoryTab()
                    .transition(.asymmetric(
                        insertion: .opacity.combined(with: .offset(x: 20)),
                        removal:   .opacity.combined(with: .offset(x: 20))
                    ))
            } else {
                MacSettingsView(onOpenDiagnostics: { showDiagnosticConsole = true })
                    .transition(.asymmetric(
                        insertion: .opacity.combined(with: .offset(x: 20)),
                        removal:   .opacity.combined(with: .offset(x: 20))
                    ))
            }

            // Floating pill navigation bar
            VStack {
                Spacer()
                NHSNavPill(tabs: MacNavigationTab.allCases,
                           selectedTab: $currentTab)
                    .padding(.bottom, 42)
            }

        }
        .frame(width: 590, height: 590)
        .ignoresSafeArea()
        .overlay {
            if isFileDragTargeted {
                ZStack {
                    RoundedRectangle(cornerRadius: 28, style: .continuous)
                        .fill(Color.white.opacity(0.68))
                        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 28, style: .continuous))
                    RoundedRectangle(cornerRadius: 28, style: .continuous)
                        .strokeBorder(
                            Color(red: 0.275, green: 0.282, blue: 0.831),
                            style: StrokeStyle(lineWidth: 2, dash: [8, 6])
                        )
                    VStack(spacing: 10) {
                        Image(systemName: "arrow.down.doc.fill")
                            .font(.system(size: 36, weight: .semibold))
                            .foregroundColor(Color(red: 0.275, green: 0.282, blue: 0.831))
                            .symbolEffect(.bounce, value: isFileDragTargeted)
                        Text("Drop files to send")
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundColor(.black.opacity(0.85))
                    }
                }
                .padding(22)
                .allowsHitTesting(false)
                .transition(.scale(scale: 0.96).combined(with: .opacity))
            }
        }
        .animation(ClipSyncMotion.smooth, value: isFileDragTargeted)
        .onDrop(of: [.fileURL], isTargeted: $isFileDragTargeted) { providers in
            handleDroppedFiles(providers)
        }
        .navigationDestination(isPresented: Binding(
            get: { navigateToRePair },
            set: { if !$0 { navigateToRePair = false } }
        )) {
            BLEDiscover()
        }
        .onAppear {
            server.configureHealthMonitorHooks()
            if !clipboardManager.isSyncPaused {
                clipboardManager.startMonitoring()
                clipboardManager.listenForAndroidClipboard()
            }
            withAnimation(.spring(response: 0.4, dampingFraction: 1.0).delay(0.1)) {
                contentOpacity = 1
                contentOffset  = 0
            }
        }
        .alert("Reset Pairing?", isPresented: $showResetConfirm) {
            Button("Reset", role: .destructive) { pairingManager.clearPairing() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("This will disconnect your Android device and delete all pairing data. You'll need to pair via Bluetooth again to reconnect.")
        }
        .alert(item: $server.lowSpeedAlert) { alert in
            let speedStr = TransferHealthMonitor.formatSpeed(alert.rollingBytesPerSec)
            let retryNote = alert.hasRetries ? " Connection retries detected." : ""
            return Alert(
                title: Text("Upload is very slow"),
                message: Text("\(alert.fileName) is uploading at \(speedStr).\(retryNote)"),
                primaryButton: .default(Text("Continue anyway")) {
                    server.dismissLowSpeedAlert(transferId: alert.transferId, continueAnyway: true)
                },
                secondaryButton: .cancel(Text("Later on Wi-Fi")) {
                    server.dismissLowSpeedAlert(transferId: alert.transferId, continueAnyway: false)
                }
            )
        }
        .alert(item: $server.internalStallAlert) { alert in
            Alert(
                title: Text("Transfer session stopped responding"),
                message: Text("\(alert.diagnosticSummary)\n\nResetting the session safely clears stuck connections without unpairing your devices."),
                primaryButton: .default(Text(server.isRecoveringSession ? "Resetting…" : "Reset Session")) {
                    server.performInternalSessionRecovery()
                },
                secondaryButton: .cancel(Text("Dismiss")) {
                    TransferStallDetector.shared.snooze()
                    server.dismissInternalStallAlert()
                }
            )
        }
        .sheet(isPresented: $showDiagnosticConsole) {
            MacDiagnosticConsole()
        }
        .onReceive(NotificationCenter.default.publisher(for: .openSettingsTab)) { _ in
            withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) {
                currentTab = .settings
            }
        }
    }

    private func handleDroppedFiles(_ providers: [NSItemProvider]) -> Bool {
        var urls: [URL] = []
        let lock = NSLock()
        let group = DispatchGroup()

        for provider in providers where provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
            group.enter()
            provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier, options: nil) { item, _ in
                defer { group.leave() }
                var loadedURL: URL?

                if let data = item as? Data,
                   let url = URL(dataRepresentation: data, relativeTo: nil) {
                    loadedURL = url
                } else if let url = item as? URL {
                    loadedURL = url
                } else if let string = item as? String,
                          let url = URL(string: string) {
                    loadedURL = url
                }

                if let loadedURL {
                    lock.lock()
                    urls.append(loadedURL)
                    lock.unlock()
                }
            }
        }

        group.notify(queue: .main) {
            ClipSyncServer.shared.sendFiles(urls: urls)
        }
        return true
    }
}

// MARK: - Transfer Progress Card (w=530, h=130)

private struct NHSTransferCard: View {
    @ObservedObject var server = ClipSyncServer.shared
    private let totalSegments = 20

    var body: some View {
        let isPaused = server.isTransferPaused
        let isProcessing = server.isProcessingFile && !isPaused
        let isSending = server.isSendingFile && !isPaused && !isProcessing
        let isReceiving = ((server.transferProgress > 0 && server.transferProgress < 1.0) || (server.isCloudTransferActive && !server.isSendingFile)) && !isPaused && !isProcessing
        let didCompleteReceive = server.transferProgress >= 1.0 && server.bytesReceived > 0 && !isPaused && !isProcessing
        let didCompleteSend = server.sendFileProgress >= 1.0 && !server.isSendingFile && !isPaused && !isProcessing
        let pausedIsSend = server.pausedTransferDirection == "send"
        
        let progress = isPaused
            ? (pausedIsSend ? server.sendFileProgress : server.transferProgress)
            : (isProcessing ? server.processingFileProgress : (isSending ? server.sendFileProgress : (isReceiving ? server.transferProgress : ((didCompleteReceive || didCompleteSend) ? 1.0 : 0.0))))
        let filledSegments = Int(progress * Double(totalSegments))
        let percentage = Int(progress * 100)
        let isSyncing = isProcessing || isSending || isReceiving
        let statusText = isProcessing
            ? (server.processingFileName ?? server.currentTransferFileName ?? "Processing...")
            : ((isSyncing || isPaused) ? (server.currentTransferFileName ?? "Syncing...") : "Ready")
        let speedText = server.transferSpeedString.isEmpty ? "0 MB/s" : server.transferSpeedString
        let stateText = isPaused
            ? "Paused"
            : (isProcessing
                ? "Processing"
                : (server.isCloudTransferActive
                    ? (isSending ? "Internet Send" : "Internet Recv")
                    : (isSending ? "Sending" : (isReceiving ? "Receiving" : ((didCompleteReceive || didCompleteSend) ? "Complete" : "Idle")))))
        let iconName = isProcessing ? "gearshape.2.fill" : ((isSending || (isPaused && pausedIsSend)) ? "arrow.up.doc.fill" : ((isReceiving || isPaused) ? "arrow.down.doc.fill" : "doc.fill"))

        ZStack {
            // Existing transfer progress card remains underneath and blurs when paused.
            InnerGlassCard {
                VStack(spacing: 0) {

                    // Header row: icon + filename + progress badge
                    HStack(spacing: 10) {
                        Image(systemName: iconName)
                            .font(.system(size: 20))
                            .foregroundColor(
                                isProcessing
                                    ? Color(red: 0.04, green: 0.52, blue: 1.0)
                                    : (server.isCloudTransferActive
                                        ? Color(red: 0.953, green: 0.502, blue: 0.125)
                                        : (isSyncing ? Color(red: 0.204, green: 0.780, blue: 0.349) : Color(red: 0.04, green: 0.52, blue: 1.0)))
                            )
                            .contentTransition(.symbolEffect(.replace))
                            .animation(ClipSyncMotion.snappy, value: iconName)
                            .animation(.easeInOut(duration: 0.65), value: server.isCloudTransferActive)

                        Text(statusText)
                            .font(.system(size: 13, weight: .semibold))
                            .foregroundColor(Color(hex: "020202"))
                            .lineLimit(1)
                            .truncationMode(.tail)
                            .frame(maxWidth: 150, alignment: .leading)
                            .contentTransition(.opacity)
                            .animation(ClipSyncMotion.snappy, value: statusText)

                        Spacer()

                        // Progress badge: 75%
                        HStack(spacing: 0) {
                            Text("\(percentage)%")
                                .font(.system(size: 14, weight: .medium))
                                .monospacedDigit()
                                .foregroundColor(.black)
                                .contentTransition(.numericText(value: Double(percentage)))
                                .animation(ClipSyncMotion.snappy, value: percentage)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(Color(red: 0.565, green: 0.639, blue: 0.937).opacity(0.25))
                        .cornerRadius(10)
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 18)

                    // Segmented progress bar (h=10, segments=20, gap=5)
                    HStack(spacing: 5) {
                        ForEach(0..<totalSegments, id: \.self) { i in
                            RoundedRectangle(cornerRadius: 12)
                                .fill(
                                    segmentColor(
                                        at: i,
                                        filledCount: filledSegments,
                                        isProcessing: isProcessing,
                                        isSyncing: isSyncing,
                                        isCloud: server.isCloudTransferActive
                                    )
                                )
                                .frame(height: 10)
                        }
                    }
                    .animation(.easeOut(duration: 0.14), value: filledSegments)
                    .animation(.easeInOut(duration: 0.65), value: server.isCloudTransferActive)
                    .animation(.easeInOut(duration: 0.3), value: isProcessing)
                    .padding(.horizontal, 20)
                    .padding(.top, 12)

                    // Divider
                    Rectangle()
                        .fill(Color.black.opacity(0.09))
                        .frame(height: 1)
                        .padding(.horizontal, 10)
                        .padding(.top, 10)

                    // Footer stats row + Cancel button
                    HStack {
                        if isProcessing {
                            Text("File sharing will start once processing is done")
                                .font(.system(size: 11.5, weight: .medium))
                                .foregroundColor(Color(red: 0.0, green: 122.0 / 255.0, blue: 1.0))
                                .lineLimit(1)
                            Spacer()
                        } else {
                            Text("Speed: \(speedText)")
                            Spacer()
                            Text("Status: \(stateText)")
                            Spacer()
                        }
                        let canCancel = isSyncing || isPaused || server.isCloudTransferActive
                        Button(action: {
                            if isPaused {
                                server.selectPausedTransferOption("cancel")
                            } else {
                                server.cancelCurrentTransfer()
                            }
                        }) {
                            HStack(spacing: 4) {
                                Image(systemName: canCancel ? "xmark.circle.fill" : "xmark.circle")
                                    .font(.system(size: 11, weight: .semibold))
                                Text("Cancel")
                                    .font(.system(size: 12, weight: .semibold))
                            }
                            .foregroundColor(
                                canCancel
                                    ? Color(red: 0.85, green: 0.19, blue: 0.15)
                                    : Color(hex: "463E3E").opacity(0.35)
                            )
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(
                                Capsule()
                                    .fill(
                                        canCancel
                                            ? Color(red: 0.85, green: 0.19, blue: 0.15).opacity(0.12)
                                            : Color.black.opacity(0.05)
                                    )
                            )
                            .overlay(
                                Capsule()
                                    .strokeBorder(
                                        canCancel
                                            ? Color(red: 0.85, green: 0.19, blue: 0.15).opacity(0.25)
                                            : Color.black.opacity(0.06),
                                        lineWidth: 0.75
                                    )
                            )
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
                        .disabled(!canCancel)
                        .help(canCancel ? "Cancel current transfer" : "No active transfer")
                    }
                    .font(.system(size: 13, weight: .medium))
                    .foregroundColor(Color(hex: "463E3E").opacity(0.85))
                    .padding(.horizontal, 13)
                    .padding(.top, 6)
                    .padding(.bottom, 12)
                }
            }
            .frame(width: 530, height: 130)
            .blur(radius: isPaused ? 12 : 0)
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .allowsHitTesting(!isPaused)

            if isPaused {
                // Figma node 315:552 (groupdisconnect) layered ABOVE the blurred transfer card
                ZStack {
                    Color(hex: "8AACE6").opacity(0.25)

                    VStack(spacing: 14) {
                        Text("Would you like to continue the file transfer using Internet?")
                            .font(.system(size: 19, weight: .medium))
                            .foregroundColor(.black)
                            .multilineTextAlignment(.center)
                            .lineLimit(2)
                            .frame(maxWidth: 455)

                        HStack(spacing: 0) {
                            Button(action: { server.selectPausedTransferOption("later_on_wifi") }) {
                                ZStack {
                                    Image("paused_later_button")
                                        .resizable()
                                        .frame(width: 140, height: 40)
                                    Text("Later on WiFi")
                                        .font(.system(size: 16, weight: .medium))
                                        .foregroundColor(.black)
                                }
                                .frame(width: 140, height: 40)
                                .contentShape(Capsule())
                            }
                            .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))

                            Spacer()

                            Button(action: { server.selectPausedTransferOption("continue_cloud") }) {
                                Text("Continue")
                                    .font(.system(size: 16, weight: .medium))
                                    .foregroundColor(.white)
                                    .frame(width: 120, height: 38)
                                    .background(Color(red: 0.0, green: 122.0 / 255.0, blue: 1.0))
                                    .clipShape(Capsule())
                                    .contentShape(Capsule())
                            }
                            .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
                        }
                        .padding(.horizontal, 58)
                    }
                    .padding(.vertical, 12)
                }
                .frame(width: 530, height: 130)
                .background(.ultraThinMaterial)
                .environment(\.colorScheme, .light)
                .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.45), lineWidth: 1)
                )
                .overlay(alignment: .topTrailing) {
                    Button(action: { server.selectPausedTransferOption("cancel") }) {
                        Image(systemName: "xmark")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundColor(.black.opacity(0.55))
                            .frame(width: 22, height: 22)
                            .background(Color.black.opacity(0.07), in: Circle())
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.90, hoverOpacity: 0.80))
                    .help("Cancel transfer")
                    .padding(.top, 10)
                    .padding(.trailing, 12)
                }
                .overlay(alignment: .bottom) {
                    if let notice = server.transferChoiceNotice, !notice.isEmpty {
                        Text(notice)
                            .font(.system(size: 10, weight: .medium))
                            .foregroundColor(.black.opacity(0.68))
                            .lineLimit(1)
                            .padding(.bottom, 4)
                    }
                }
                .transition(.opacity)
            }
        }
        .frame(width: 530, height: 130)
        .animation(.spring(response: 0.3, dampingFraction: 0.9), value: isPaused)
    }

    private func segmentColor(
        at i: Int,
        filledCount: Int,
        isProcessing: Bool,
        isSyncing: Bool,
        isCloud: Bool
    ) -> Color {
        let baseColor: Color
        if isProcessing {
            baseColor = Color(red: 0.04, green: 0.52, blue: 1.0) // Blue while processing
        } else if isCloud {
            // Smooth gradient from Cloudflare #F38020 to #FAAD3F across segments
            let t = Double(i) / Double(max(1, totalSegments - 1))
            let r = 0.953 + (0.980 - 0.953) * t
            let g = 0.502 + (0.678 - 0.502) * t
            let b = 0.125 + (0.247 - 0.125) * t
            baseColor = Color(red: r, green: g, blue: b)
        } else if isSyncing {
            baseColor = Color(red: 0.204, green: 0.780, blue: 0.349) // Green during local transfer
        } else {
            baseColor = Color(red: 0.04, green: 0.52, blue: 1.0)
        }
        return i < filledCount ? baseColor : baseColor.opacity(0.22)
    }
}

// MARK: - Device Info Card (w=170, h=150)

private struct NHSDeviceCard: View {
    let deviceName: String
    @ObservedObject var wakeupReceiver = WakeupReceiver.shared

    var body: some View {
        let battery = wakeupReceiver.lastPing?.battery

        InnerGlassCard {
            VStack(spacing: 0) {
                Spacer()
                // Phone icon (34×34 as in Figma)
                Image(systemName: "iphone")
                    .font(.system(size: 28, weight: .light))
                    .foregroundColor(Color(hex: "10449F"))

                Spacer().frame(height: 10)

                // Device name
                Text(deviceName.isEmpty ? "No Device" : deviceName)
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(Color(hex: "10449F"))
                    .lineLimit(1)
                    .minimumScaleFactor(0.6)
                    .padding(.horizontal, 10)

                Spacer().frame(height: 14)

                // Battery chip
                HStack(spacing: 7) {
                    if let b = battery {
                        NHSChip(icon: batterySymbol(for: b), label: "\(b)%")
                    } else {
                        NHSChip(icon: "battery.0", label: "--%")
                    }
                }

                Spacer()
            }
            .frame(maxWidth: .infinity)
        }
        .frame(width: 170, height: 150)
    }

    private func batterySymbol(for level: Int) -> String {
        switch level {
        case 88...: return "battery.100"
        case 63..<88: return "battery.75"
        case 38..<63: return "battery.50"
        case 13..<38: return "battery.25"
        default: return "battery.0"
        }
    }
}

private struct NHSChip: View {
    let icon: String
    let label: String

    var body: some View {
        HStack(spacing: 3) {
            Image(systemName: icon)
                .font(.system(size: 9))
                .contentTransition(.symbolEffect(.replace))
                .animation(ClipSyncMotion.snappy, value: icon)
            Text(label)
                .font(.system(size: 11, weight: .medium))
                .monospacedDigit()
                .contentTransition(.numericText())
                .animation(ClipSyncMotion.snappy, value: label)
        }
        .foregroundColor(.black)
        .padding(.horizontal, 7)
        .padding(.vertical, 4)
        .background(Color.white.opacity(0.65))
        .cornerRadius(12)
    }
}

// MARK: - Sync Actions Card (w=170, h=180)
// Figma shows: icon box (30×30) + text label, NO toggle, with separators.
// Each row is 60px tall (3×60 = 180px total).

private struct NHSSyncCard: View {
    @ObservedObject private var settingsStore = MacSettingsStore.shared

    var body: some View {
        let canToggle = settingsStore.sessionState.canEditSharedSettings || WakeupReceiver.shared.isAndroidSubscribed
        InnerGlassCard {
            VStack(spacing: 0) {
                // Fixed inverted bindings: syncAndroidToMac (syncToMac) = Android → Mac.
                NHSSyncRow(icon: "square.and.arrow.down",
                           label: "Sync from\nAndroid",
                           isOn: settingsStore.sharedSettings.a2m,
                           enabled: canToggle) { next in
                    if !settingsStore.toggleHomeSyncSetting({ $0.a2m = next }) {
                        NotificationCenter.default.post(name: .openSettingsTab, object: nil)
                    }
                }
                    .frame(height: 60)

                Rectangle()
                    .fill(Color.black.opacity(0.1))
                    .frame(height: 0.5)
                    .padding(.horizontal, 10)

                // Fixed inverted bindings: syncMacToAndroid (syncFromMac) = Mac → Android.
                NHSSyncRow(icon: "square.and.arrow.up",
                           label: "Sync to\nAndroid",
                           isOn: settingsStore.sharedSettings.m2a,
                           enabled: canToggle) { next in
                    if !settingsStore.toggleHomeSyncSetting({ $0.m2a = next }) {
                        NotificationCenter.default.post(name: .openSettingsTab, object: nil)
                    }
                }
                    .frame(height: 60)

                Rectangle()
                    .fill(Color.black.opacity(0.1))
                    .frame(height: 0.5)
                    .padding(.horizontal, 10)

                NHSSyncRow(icon: "checkmark.message",
                           label: "Sync OTPs",
                           isOn: settingsStore.sharedSettings.otp,
                           enabled: canToggle) { next in
                    if !settingsStore.toggleHomeSyncSetting({ $0.otp = next }) {
                        NotificationCenter.default.post(name: .openSettingsTab, object: nil)
                    }
                }
                    .frame(height: 60)
            }
            .frame(maxWidth: .infinity)
        }
        .frame(width: 170, height: 180)
    }
}

private struct NHSSyncRow: View {
    let icon: String
    let label: String
    let isOn: Bool
    let enabled: Bool
    let onToggle: (Bool) -> Void

    var body: some View {
        HStack(spacing: 0) {
            // 26×26 icon box
            ZStack {
                RoundedRectangle(cornerRadius: 8, style: .continuous)
                    .fill(Color(red: 0.659, green: 0.686, blue: 0.871).opacity(0.6))
                    .frame(width: 26, height: 26)
                Image(systemName: icon)
                    .font(.system(size: 11))
                    .foregroundColor(.black)
            }
            .opacity(isOn ? 1.0 : 0.55)

            Spacer(minLength: 0)
            
            Text(label)
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(.black)
                .multilineTextAlignment(.center)
                .lineLimit(2)
                .minimumScaleFactor(0.85)
                .lineSpacing(1)
                .opacity(isOn ? 1.0 : 0.55)

            Spacer(minLength: 0)

            Toggle(label.replacingOccurrences(of: "\n", with: " "), isOn: Binding(get: { isOn }, set: onToggle))
                .toggleStyle(.switch)
                .labelsHidden()
                .controlSize(.small)
                .disabled(!enabled)
                .environment(\.colorScheme, .light)
        }
        .padding(.horizontal, 10)
        .opacity(enabled ? 1.0 : 0.45)
        .animation(ClipSyncMotion.snappy, value: isOn)
        .animation(ClipSyncMotion.snappy, value: enabled)
    }
}

// MARK: - Quick Action Card

private struct NHSQuickActionCard: View {
    let iconName: String
    let title: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            InnerGlassCard {
                VStack(spacing: 10) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 8, style: .continuous)
                            .fill(Color(red: 0.659, green: 0.686, blue: 0.871).opacity(0.6))
                            .frame(width: 40, height: 40)
                        Image(systemName: iconName)
                            .font(.system(size: 18))
                            .foregroundColor(.black)
                    }
                    Text(title)
                        .font(.system(size: 14, weight: .medium))
                        .foregroundColor(.black)
                        .lineLimit(1)
                }
            }
            .frame(width: 110, height: 100)
        }
        .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverScale: 1.03, pressedOpacity: 0.94))
    }
}

// MARK: - RePair Button

private struct NHSRePairButton: View {
    let action: () -> Void
    @State private var isHovered = false

    var body: some View {
        Button(action: action) {
            ZStack {
                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .fill(Color.black.opacity(0.1))
                    .overlay(
                        RoundedRectangle(cornerRadius: 24, style: .continuous)
                            .stroke(Color.white.opacity(0.1), lineWidth: 1)
                    )

                HStack(spacing: 6) {
                    if isHovered {
                        if #available(macOS 14.0, *) {
                            Image(systemName: "qrcode")
                                .font(.system(size: 24))
                                .symbolEffect(.variableColor.iterative, options: .nonRepeating)
                                .transition(.scale.combined(with: .opacity))
                        } else {
                            Image(systemName: "qrcode")
                                .font(.system(size: 24))
                        }
                    }
                    Text("RePair")
                        .font(.system(size: 18, weight: .bold))
                }
                .foregroundColor(.black)
            }
        }
        .buttonStyle(TactileButtonStyle(pressedScale: 0.94, hoverScale: 1.12, pressedOpacity: 0.92))
        .onHover { hovering in
            withAnimation(.spring(response: 0.3, dampingFraction: 0.65)) {
                isHovered = hovering
            }
        }
    }
}



// MARK: - Clipboard History Embed (w=345, h=230)

private enum NHSClipboardCardTab: CaseIterable, Equatable, Hashable {
    case queuedFiles
    case clipboardHistory
}

private struct NHSClipboardHistoryCard: View {
    @ObservedObject private var clipboardManager = ClipboardManager.shared
    @ObservedObject private var server = ClipSyncServer.shared
    @Binding var showResetConfirm: Bool
    @State private var selectedTab: NHSClipboardCardTab = .queuedFiles

    var body: some View {
        InnerGlassCard {
            VStack(spacing: 0) {
                clipboardTabPicker
                    .padding(.horizontal, 15)
                    .padding(.top, 10)

                Divider()
                    .background(Color.black.opacity(0.1))
                    .padding(.horizontal, 15)
                    .padding(.top, 7)

                ZStack {
                    if selectedTab == .queuedFiles {
                        NHSQueuedFilesContent(server: server)
                            .transition(.opacity)
                    } else {
                        NHSClipboardHistoryContent(
                            clipboardManager: clipboardManager,
                            showResetConfirm: $showResetConfirm
                        )
                        .transition(.opacity)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .clipped()
                .animation(.easeOut(duration: 0.2), value: selectedTab)
            }
        }
        .frame(width: 345, height: 230)
    }

    @ViewBuilder
    private var clipboardTabPicker: some View {
        let picker = Picker(
            "Dashboard Section",
            selection: $selectedTab
        ) {
            Text("Queued Files (\(server.queuedFileEntries.count))")
                .tag(NHSClipboardCardTab.queuedFiles)
            Text("Clipboard History")
                .tag(NHSClipboardCardTab.clipboardHistory)
        }
        .labelsHidden()
        .controlSize(.extraLarge)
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
}

private struct NHSQueuedFilesContent: View {
    @ObservedObject var server: ClipSyncServer

    var body: some View {
        let entries = server.queuedFileEntries

        Group {
            if entries.isEmpty {
                Text("No files in queue")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(.black.opacity(0.5))
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .transition(.opacity)
            } else {
                VStack(spacing: 0) {
                    ScrollView(showsIndicators: false) {
                        VStack(spacing: 0) {
                            ForEach(Array(entries.enumerated()), id: \.element.id) { index, entry in
                                NHSQueuedFileRow(item: entry) {
                                    server.toggleQueuedTransfer(entry.id)
                                }
                                .frame(height: 45)
                                .transition(.opacity.combined(with: .move(edge: .top)))

                                if index < entries.count - 1 {
                                    Divider()
                                        .background(Color.black.opacity(0.08))
                                }
                            }
                        }
                        .animation(ClipSyncMotion.snappy, value: entries.map(\.id))
                    }

                    HStack(spacing: 8) {
                        Spacer()
                        Button(action: server.clearQueuedFiles) {
                            Text("Clear Queue")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Capsule().fill(Color.red.opacity(0.78)))
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.90))

                        Button(action: server.toggleOutboundQueuePause) {
                            Text(server.isOutboundQueuePaused ? "Resume All" : "Pause All")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundColor(.black)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Capsule().fill(Color.white.opacity(0.76)))
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
                    }
                    .frame(height: 31, alignment: .bottom)
                }
                .padding(.horizontal, 15)
                .padding(.bottom, 7)
                .transition(.opacity)
            }
        }
        .animation(ClipSyncMotion.smooth, value: entries.isEmpty)
        .alert(
            "Could Not Clear Queue",
            isPresented: Binding(
                get: { server.queueActionError != nil },
                set: { isPresented in
                    if !isPresented {
                        server.queueActionError = nil
                    }
                }
            )
        ) {
            Button("OK", role: .cancel) {
                server.queueActionError = nil
            }
        } message: {
            Text(server.queueActionError ?? "")
        }
    }
}

private struct NHSQueuedFileRow: View {
    let item: QueuedFileEntry
    let onStatusTap: () -> Void

    var body: some View {
        HStack(spacing: 10) {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(Color.white.opacity(0.88))
                .overlay {
                    Image(systemName: "paperclip")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(Color(red: 0.16, green: 0.39, blue: 0.91))
                }
                .frame(width: 32, height: 32)

            VStack(alignment: .leading, spacing: 2) {
                Text(item.name)
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundColor(.black.opacity(0.82))
                    .lineLimit(1)
                    .truncationMode(.tail)

                Text("\(item.directionLabel) • \(item.timeAgo)")
                    .font(.system(size: 9, weight: .regular))
                    .foregroundColor(.black.opacity(0.48))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            HStack(spacing: 4) {
                if let progress = item.progress {
                    let pct = Int((progress * 100).rounded())
                    Text("\(pct)%")
                        .font(.system(size: 9, weight: .semibold))
                        .monospacedDigit()
                        .foregroundColor(Color(red: 0.12, green: 0.57, blue: 0.31))
                        .contentTransition(.numericText(value: Double(pct)))
                        .animation(ClipSyncMotion.snappy, value: pct)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(Color.white.opacity(0.92)))
                }

                Button(action: onStatusTap) {
                    Text(statusTitle)
                        .font(.system(size: 9, weight: .semibold))
                        .foregroundColor(statusForeground)
                        .contentTransition(.opacity)
                        .animation(ClipSyncMotion.snappy, value: item.status)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Capsule().fill(Color.white.opacity(0.92)))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.94, hoverOpacity: 0.90))
                .disabled(item.status == .queued || !item.allowsStatusToggle)
            }
        }
    }

    private var statusTitle: String {
        switch item.status {
        case .queued: return "Queued"
        case .sending: return item.directionLabel == "From Phone" ? "Receiving" : "Sending"
        case .paused: return "Paused"
        }
    }

    private var statusForeground: Color {
        switch item.status {
        case .queued: Color(red: 0.32, green: 0.39, blue: 0.49)
        case .sending: Color(red: 0.02, green: 0.46, blue: 0.98)
        case .paused: Color(red: 0.83, green: 0.48, blue: 0.04)
        }
    }
}

private struct NHSClipboardHistoryContent: View {
    @ObservedObject var clipboardManager: ClipboardManager
    @Binding var showResetConfirm: Bool
    @State private var hoveredClipboardItem: UUID? = nil

    var body: some View {
        ScrollView(showsIndicators: false) {
            VStack(alignment: .leading, spacing: 0) {
                if clipboardManager.history.isEmpty {
                    Text("No recent syncs")
                        .font(.system(size: 13))
                        .foregroundColor(.black.opacity(0.5))
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 20)
                } else {
                    ForEach(Array(clipboardManager.history.prefix(20)), id: \.id) { item in
                        ClipboardHistoryRow(
                            item: item,
                            isHovered: hoveredClipboardItem == item.id
                        )
                        .onHover { hovering in
                            withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) {
                                hoveredClipboardItem = hovering ? item.id : nil
                            }
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 12)

                        if item.id != clipboardManager.history.prefix(20).last?.id {
                            Divider()
                                .background(Color.white.opacity(0.2))
                                .padding(.horizontal, 16)
                        }
                    }
                }
            }
        }
        .overlay(alignment: .bottomTrailing) {
            HStack(spacing: 8) {
                Button { showResetConfirm = true } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "link.badge.minus")
                            .font(.system(size: 10, weight: .bold))
                        Text("Reset Pairing")
                            .font(.system(size: 11, weight: .bold))
                    }
                    .foregroundColor(.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Capsule().fill(Color.red.opacity(0.75)))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.90))

                Button { clipboardManager.clearHistory() } label: {
                    Text("Clear History")
                        .font(.system(size: 11, weight: .bold))
                        .foregroundColor(.black)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(Capsule().fill(Color.white.opacity(0.7)))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.92))
            }
            .padding(.trailing, 16)
            .padding(.bottom, 16)
        }
        .animation(ClipSyncMotion.smooth, value: clipboardManager.history.isEmpty)
    }
}

// MARK: - Nav Pill (Android LiquidGlassNavBar, exact animation)
// Sliding blue pill indicator + label expansion on active tab, matching
// the dampingRatio/stiffness values from AppFloatingToolbar.kt.

private struct NHSNavPill: View {
    let tabs: [MacNavigationTab]
    @Binding var selectedTab: MacNavigationTab

    @Namespace private var pillNamespace
    @State private var hoveredTab: MacNavigationTab? = nil

    var body: some View {
        HStack(spacing: 0) {
            ForEach(tabs, id: \.self) { tab in
                let isSelected = selectedTab == tab
                let isHovered = hoveredTab == tab && !isSelected

                Button {
                    withAnimation(ClipSyncMotion.smooth) {
                        selectedTab = tab
                    }
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: tab.iconName)
                            .font(.system(size: 16, weight: .medium))
                            .foregroundColor(isSelected
                                ? .white
                                : Color(red: 0.29, green: 0.306, blue: 0.412)) // #4A4E69 from Android

                        if isSelected {
                            Text(tab.title)
                                .font(.system(size: 14, weight: .semibold))
                                .foregroundColor(.white)
                                .fixedSize()
                                .transition(.opacity.combined(with: .scale(scale: 0.85,
                                                                            anchor: .leading)))
                        }
                    }
                    .padding(.horizontal, isSelected ? 20 : 16)
                    .frame(height: 48)
                    .background {
                        if isSelected {
                            // Sliding blue pill — Android #007AFF mapped to #4648D4
                            Capsule()
                                .fill(Color(red: 0.275, green: 0.282, blue: 0.831))
                                .matchedGeometryEffect(id: "NAV_PILL", in: pillNamespace)
                        } else if isHovered {
                            Capsule()
                                .fill(Color.black.opacity(0.06))
                        }
                    }
                    .contentShape(Capsule())
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.96, pressedOpacity: 0.94))
                .onHover { hovering in
                    withAnimation(ClipSyncMotion.snappy) {
                        hoveredTab = hovering ? tab : (hoveredTab == tab ? nil : hoveredTab)
                    }
                }
            }
        }
        .padding(8)
        // Pill container: rgba(255,255,255,0.6) background + white border from Figma
        .background(
            Capsule()
                .fill(Color.white.opacity(0.6))
                .shadow(color: Color(red: 0.275, green: 0.282, blue: 0.831).opacity(0.15),
                        radius: 24, x: 0, y: 8)
        )
        .overlay(
            Capsule()
                .stroke(Color.white.opacity(0.8), lineWidth: 1)
        )
    }
}

// MARK: - Preview

#Preview {
    NewHomeScreen()
}
