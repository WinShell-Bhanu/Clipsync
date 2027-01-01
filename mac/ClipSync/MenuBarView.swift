// MenuBarView.swift
// Popover content shown when the user clicks the menu bar icon.
// V2 design: header with live transfer status + speed, last-synced items,
// sync-active toggle, send-file button, and footer actions.

import SwiftUI
import LocalAuthentication
import UniformTypeIdentifiers

// MARK: - MenuBarView

struct MenuBarView: View {
    @Environment(\.openWindow) var openWindow
    @ObservedObject private var pairingManager   = PairingManager.shared
    @ObservedObject private var clipboardManager = ClipboardManager.shared
    @ObservedObject private var pairingSession   = BlePairingSessionManager.shared
    @ObservedObject private var server           = ClipSyncServer.shared
    @ObservedObject private var settingsStore    = MacSettingsStore.shared

    private var isUltraFastTransfer: Bool {
        settingsStore.sharedSettings.uf != .off
    }

    /// Set to `true` in `#Preview` to show the full paired UI without a real device.
    var previewMode: Bool = false

    @State private var showingRePairBLE = false
    @State private var isAuthenticating = false

    @State private var showingUltraFastWarning = false

    #if DEBUG
    #endif

    var body: some View {
        VStack(spacing: 0) {
            if showingRePairBLE {
                rePairBLEView
                    .transition(.opacity.combined(with: .scale(scale: 0.97)))
            } else {
                mainView
                    .transition(.opacity.combined(with: .scale(scale: 0.97)))
            }
        }
        .animation(ClipSyncMotion.smooth, value: showingRePairBLE)
        .alert("Ultra Fast Transfer (Unencrypted)", isPresented: $showingUltraFastWarning) {
            Button("Cancel", role: .cancel) {}
            Button("Enable Once", role: .destructive) {
                _ = settingsStore.toggleHomeSyncSetting { $0.uf = .once }
            }
        } message: {
            Text("This will disable encryption for the next local Wi-Fi file transfer to maximize speed. Only use this on a trusted home Wi-Fi network.")
        }
    }

    // MARK: - Re-pair BLE View

    private var rePairBLEView: some View {
        VStack(spacing: 14) {
            switch pairingSession.state {
            case .awaitingConfirmation(let sasCode, let androidName, let localConfirmed, let remoteConfirmed):
                Text("Confirm Code")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(.primary)
                    .padding(.top, 18)

                Text(sasCode)
                    .font(.system(size: 26, weight: .bold, design: .monospaced))
                    .tracking(3)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Color.primary.opacity(0.08), in: RoundedRectangle(cornerRadius: 12, style: .continuous))

                Text(
                    localConfirmed && !remoteConfirmed
                        ? "Waiting for \(androidName)…"
                        : "Verify code matches \(androidName)"
                )
                .font(.system(size: 11))
                .foregroundColor(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 14)

                HStack(spacing: 8) {
                    Button("Cancel") {
                        pairingSession.cancelPairing()
                        withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) { showingRePairBLE = false }
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)

                    Button(localConfirmed ? "Confirmed" : "Confirm") {
                        pairingSession.confirmPairing()
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.small)
                    .disabled(localConfirmed)
                }
                .padding(.bottom, 18)

            case .failed(let reason):
                Text("Pairing Failed")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(.primary)
                    .padding(.top, 18)

                Text(reason)
                    .font(.system(size: 11))
                    .foregroundColor(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 16)

                HStack(spacing: 8) {
                    Button("Close") {
                        pairingSession.cancelPairing(sendReject: false)
                        withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) { showingRePairBLE = false }
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)

                    Button("Retry") {
                        pairingSession.beginPairingSession()
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.small)
                }
                .padding(.bottom, 18)

            default:
                Text("Ready to Pair")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(.primary)
                    .padding(.top, 20)

                Image(systemName: "dot.radiowaves.left.and.right")
                    .font(.system(size: 36))
                    .foregroundColor(.accentColor)
                    .symbolEffect(.variableColor.iterative, options: .repeating)

                Text("Open ClipSync on Android and tap Connect.")
                    .font(.system(size: 12))
                    .foregroundColor(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 18)

                Button("Cancel") {
                    pairingSession.cancelPairing(sendReject: false)
                    withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) { showingRePairBLE = false }
                }
                .buttonStyle(.bordered)
                .controlSize(.small)
                .padding(.bottom, 20)
            }
        }
        .frame(width: 280)
        .background(EffectView(material: .menu, blendingMode: .behindWindow))
        .onAppear {
            pairingSession.beginPairingSession()
        }
        .onDisappear {
            pairingSession.endPairingScreen()
        }
        .onChange(of: pairingSession.state) { _, newState in
            if case .paired = newState {
                BlePairingLog.event(
                    "PAIRING_NAVIGATION_TRIGGERED",
                    state: newState.diagnosticLabel,
                    ok: true,
                    error: "destination=MenuBarView.mainView"
                )
                PairingManager.shared.completeSetup()
                withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) { showingRePairBLE = false }
            }
        }
    }

    // MARK: - Main View

    private var mainView: some View {
        VStack(spacing: 0) {

            // Header: status dot, device name, and subtitle
            HStack(spacing: 12) {
                Circle()
                    .fill(statusColor)
                    .frame(width: 8, height: 8)
                    .shadow(color: statusColor.opacity(0.5), radius: 4)
                    .animation(ClipSyncMotion.snappy, value: statusColor)

                VStack(alignment: .leading, spacing: 2) {
                    Text(isPaired ? deviceDisplayName : "Not Connected")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(.primary)

                    if server.isTransferPaused {
                        Text("Paused")
                            .font(.system(size: 11, weight: .medium))
                            .foregroundColor(.orange)
                    } else if server.isProcessingFile {
                        let pct = Int(server.processingFileProgress * 100)
                        Text(server.processingIsIndeterminate ? "Processing…" : "Processing • \(pct)%")
                            .font(.system(size: 11, weight: .medium))
                            .foregroundColor(Color(red: 0.0, green: 122.0 / 255.0, blue: 1.0))
                    } else if (isReceiving || server.isSendingFile) && !server.transferSpeedString.isEmpty {
                        Text(server.isSendingFile ? "Sending • " : "Receiving • ")
                            .font(.system(size: 11))
                            .foregroundColor(.secondary)
                        + Text(server.transferSpeedString)
                            .font(.system(size: 11))
                            .foregroundColor(server.isCloudTransferActive ? Self.cloudflareOrangeStart : Self.transferGreen)
                    } else {
                        Text(statusSubtitle)
                            .font(.system(size: 11))
                            .foregroundColor(.secondary)
                    }
                }

                Spacer()
            }
            .padding(.horizontal, 16)
            .padding(.top, 16)

            // Live transfer banner (shown during processing, active send, receive, cloud, or paused)
            if server.isProcessingFile || isReceiving || server.isSendingFile || server.isTransferPaused || server.isCloudTransferActive {
                transferBanner
                    .transition(.move(edge: .top).combined(with: .opacity))
            }

            Divider()
                .padding(.horizontal, 16)
                .padding(.top, 12)
                .opacity(0.5)

            // Last synced items
            VStack(alignment: .leading, spacing: 8) {
                Text("LAST SYNCED")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundColor(.secondary)
                    .tracking(0.5)
                    .padding(.horizontal, 16)
                    .padding(.top, 12)

                if clipboardManager.history.isEmpty {
                    Text("Nothing synced yet")
                        .font(.system(size: 12))
                        .foregroundColor(.secondary)
                        .padding(.horizontal, 16)
                        .padding(.bottom, 4)
                } else {
                    VStack(spacing: 2) {
                        ForEach(clipboardManager.history.prefix(2)) { item in
                            let recentItem = RecentItem(
                                icon: item.isImage ? "photo" : (item.content.hasPrefix("http") ? "link" : "doc.text"),
                                label: item.isImage ? "Image" : item.content,
                                time: item.timeAgo
                            )
                            RecentItemRow(item: recentItem) {
                                if item.isFile || item.isImage {
                                    if let path = item.filePath {
                                        let fileUrl = URL(fileURLWithPath: path)
                                        var isDir: ObjCBool = false
                                        if FileManager.default.fileExists(atPath: fileUrl.path, isDirectory: &isDir) {
                                            NSWorkspace.shared.activateFileViewerSelecting([fileUrl])
                                            return
                                        }
                                    } else if item.direction == .received {
                                        let found = (try? MacSettingsStore.withResolvedDownloadDirectory { downloadsUrl -> Bool in
                                            let fileUrl = downloadsUrl.appendingPathComponent(item.content)
                                            var isDir: ObjCBool = false
                                            if FileManager.default.fileExists(atPath: fileUrl.path, isDirectory: &isDir) {
                                                NSWorkspace.shared.activateFileViewerSelecting([fileUrl])
                                                return true
                                            }
                                            return false
                                        }) ?? false
                                        if found { return }
                                    }
                                }
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.setString(item.content, forType: .string)
                            }
                        }
                    }
                }
            }

            Divider()
                .padding(.horizontal, 16)
                .padding(.top, 8)
                .opacity(0.5)

            // Sync active toggle
            HStack(spacing: 8) {
                Image(systemName: clipboardManager.isSyncPaused ? "pause.circle" : "bolt.fill")
                    .font(.system(size: 12))
                    .foregroundColor(.accentColor)
                    .frame(width: 16)
                    .contentTransition(.symbolEffect(.replace))
                    .animation(ClipSyncMotion.snappy, value: clipboardManager.isSyncPaused)

                Text(clipboardManager.isSyncPaused ? "Sync Paused" : "Sync Active")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(.primary)

                Spacer()

                Toggle("", isOn: Binding(
                    get: { !clipboardManager.isSyncPaused },
                    set: { _ in clipboardManager.toggleSync() }
                ))
                .toggleStyle(.switch)
                .controlSize(.small)
                .labelsHidden()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)

            // Ultra Fast toggle
            HStack(spacing: 8) {
                Image("ultrafast_speed")
                    .renderingMode(.template)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 14, height: 14)
                    .foregroundColor(isUltraFastTransfer ? .orange : .gray)
                    .frame(width: 16)
                    .animation(ClipSyncMotion.snappy, value: isUltraFastTransfer)

                Text("Ultra Fast Transfer")
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(.primary)

                Spacer()

                Toggle("", isOn: Binding(
                    get: { isUltraFastTransfer },
                    set: { newValue in
                        if newValue {
                            showingUltraFastWarning = true
                        } else {
                            _ = settingsStore.toggleHomeSyncSetting { $0.uf = .off }
                        }
                    }
                ))
                .toggleStyle(.switch)
                .controlSize(.small)
                .labelsHidden()
                .disabled(!(settingsStore.sessionState.canEditSharedSettings || WakeupReceiver.shared.isAndroidSubscribed))
            }
            .padding(.horizontal, 16)
            .padding(.bottom, 10)


            // Send file button
            if isPaired {
                sendFileButton
                    .padding(.horizontal, 16)
                    .padding(.bottom, 10)
            }

            Divider()
                .padding(.horizontal, 16)
                .opacity(0.5)

            // Footer actions
            HStack {
                Button(action: openDashboard) {
                    Label("Dashboard", systemImage: "square.grid.2x2")
                        .labelStyle(FooterLabelStyle())
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.80))

                Spacer()

                Button(action: authenticateUser) {
                    Label("Re-pair", systemImage: "qrcode")
                        .labelStyle(FooterLabelStyle())
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.80))
                .disabled(isAuthenticating)

                Spacer()

                Button(action: { NSApplication.shared.terminate(nil) }) {
                    Label("Quit", systemImage: "power")
                        .labelStyle(FooterLabelStyle(isDestructive: true))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.80))
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .frame(width: 280)
        .background(EffectView(material: .popover, blendingMode: .behindWindow))
        .animation(ClipSyncMotion.smooth, value: isReceiving)
        .animation(ClipSyncMotion.smooth, value: server.isProcessingFile)
        .animation(ClipSyncMotion.smooth, value: server.isSendingFile)
        .animation(ClipSyncMotion.smooth, value: server.isTransferPaused)
        .animation(ClipSyncMotion.smooth, value: server.isCloudTransferActive)
    }

    private static func formatByteProgress(done: Int64, total: Int64) -> String {
        if total >= 1_073_741_824 {
            let dGB = Double(done) / 1_073_741_824.0
            let tGB = Double(total) / 1_073_741_824.0
            return String(format: "%.2f / %.2f GB", dGB, tGB)
        }
        let dMB = Double(done) / 1_048_576.0
        let tMB = Double(total) / 1_048_576.0
        return String(format: "%.1f / %.1f MB", dMB, tMB)
    }

    private static let processingBlue = Color(red: 0.0, green: 122.0 / 255.0, blue: 1.0)
    private static let transferGreen = Color(red: 0.204, green: 0.780, blue: 0.349)
    private static let cloudflareOrangeStart = Color(red: 0.953, green: 0.502, blue: 0.125) // #F38020
    private static let cloudflareOrangeEnd = Color(red: 0.980, green: 0.678, blue: 0.247)   // #FAAD3F

    private struct TransferMeterBar: View {
        let progress: Double
        let isProcessing: Bool
        let isPaused: Bool
        let isCloud: Bool
        let indeterminate: Bool

        private var fillColors: [Color] {
            if isPaused {
                return [Color.orange, Color.orange]
            }
            if isProcessing {
                return [MenuBarView.processingBlue, MenuBarView.processingBlue]
            }
            if isCloud {
                return [MenuBarView.cloudflareOrangeStart, MenuBarView.cloudflareOrangeEnd]
            }
            return [MenuBarView.transferGreen, MenuBarView.transferGreen]
        }

        private var trackColor: Color {
            if isPaused { return Color.orange.opacity(0.18) }
            if isProcessing { return MenuBarView.processingBlue.opacity(0.18) }
            if isCloud { return MenuBarView.cloudflareOrangeStart.opacity(0.18) }
            return MenuBarView.transferGreen.opacity(0.18)
        }

        var body: some View {
            if indeterminate {
                ProgressView()
                    .progressViewStyle(.linear)
                    .tint(isProcessing ? MenuBarView.processingBlue : (isCloud ? MenuBarView.cloudflareOrangeStart : MenuBarView.transferGreen))
            } else {
                GeometryReader { geo in
                    let clamped = min(max(progress, 0.0), 1.0)
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(trackColor)
                            .frame(height: 5)
                        Capsule()
                            .fill(
                                LinearGradient(
                                    colors: fillColors,
                                    startPoint: .leading,
                                    endPoint: .trailing
                                )
                            )
                            .frame(width: max(clamped > 0 ? 5 : 0, geo.size.width * clamped), height: 5)
                            .animation(.easeOut(duration: 0.14), value: clamped)
                    }
                }
                .frame(height: 5)
                .animation(.easeInOut(duration: 0.65), value: isCloud)
                .animation(.easeInOut(duration: 0.3), value: isProcessing)
                .animation(.easeInOut(duration: 0.3), value: isPaused)
            }
        }
    }

    // MARK: - Transfer Banner (processing, receive & send progress + paused prompt)

    private var transferBanner: some View {
        let isPaused = server.isTransferPaused
        let isProcessing = server.isProcessingFile && !isPaused
        let isCloud = server.isCloudTransferActive && !isPaused && !isProcessing
        let isSending = isPaused ? (server.pausedTransferDirection == "send") : server.isSendingFile
        let iconName = isPaused ? "pause.circle.fill" : (isProcessing ? "gearshape.2.fill" : (isSending ? "arrow.up.circle.fill" : "arrow.down.circle.fill"))
        let iconColor: Color = isPaused ? .orange : (isProcessing ? Self.processingBlue : (isCloud ? Self.cloudflareOrangeStart : Self.transferGreen))
        let title = isProcessing
            ? (server.processingFileName ?? server.currentTransferFileName ?? "Processing file…")
            : (server.currentTransferFileName ?? (server.isCloudTransferActive ? (isSending ? "Sending via Internet…" : "Receiving via Internet…") : (isSending ? "Sending…" : "Receiving…")))
        let progress = isProcessing ? server.processingFileProgress : (isSending ? server.sendFileProgress : server.transferProgress)
        let pct = Int(min(max(progress, 0.0), 1.0) * 100)
        let totalBytes = isProcessing ? server.processingTotalBytes : server.transferTotalBytes
        let bytesDone = isProcessing
            ? (server.processingBytesDone > 0 ? server.processingBytesDone : Int64(Double(totalBytes) * server.processingFileProgress))
            : (isSending ? Int64(Double(totalBytes) * server.sendFileProgress) : server.bytesReceived)
        
        return VStack(spacing: 6) {
            HStack(spacing: 6) {
                Image(systemName: iconName)
                    .font(.system(size: 11))
                    .foregroundColor(iconColor)

                Text(title)
                    .font(.system(size: 11, weight: .medium))
                    .foregroundColor(.primary)
                    .lineLimit(1)
                    .truncationMode(.middle)

                Spacer()

                if isProcessing {
                    if server.processingIsIndeterminate {
                        Text("Processing…")
                            .font(.system(size: 10))
                            .foregroundColor(.secondary)
                    } else if totalBytes > 0 && server.processingBytesDone > 0 {
                        Text("\(pct)% • \(Self.formatByteProgress(done: bytesDone, total: totalBytes))")
                            .font(.system(size: 10).monospacedDigit())
                            .foregroundColor(.secondary)
                            .contentTransition(.numericText())
                            .animation(ClipSyncMotion.snappy, value: pct)
                    } else {
                        Text("\(pct)%")
                            .font(.system(size: 10).monospacedDigit())
                            .foregroundColor(.secondary)
                            .contentTransition(.numericText(value: Double(pct)))
                            .animation(ClipSyncMotion.snappy, value: pct)
                    }
                } else if totalBytes > 0 {
                    Text(Self.formatByteProgress(done: bytesDone, total: totalBytes))
                        .font(.system(size: 10).monospacedDigit())
                        .foregroundColor(.secondary)
                        .contentTransition(.numericText())
                        .animation(ClipSyncMotion.snappy, value: bytesDone)
                } else {
                    Text("\(pct)%")
                        .font(.system(size: 10).monospacedDigit())
                        .foregroundColor(.secondary)
                        .contentTransition(.numericText(value: Double(pct)))
                        .animation(ClipSyncMotion.snappy, value: pct)
                }

                Button(action: {
                    if isPaused {
                        server.selectPausedTransferOption("cancel")
                    } else if isProcessing {
                        server.cancelProcessing()
                        if server.activeCloudTransferId != nil {
                            server.cancelCurrentTransfer()
                        }
                    } else {
                        server.cancelCurrentTransfer()
                    }
                }) {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundColor(.secondary)
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.88, hoverOpacity: 0.80))
                .help(isProcessing ? "Cancel processing" : "Cancel transfer")
            }

            TransferMeterBar(
                progress: progress,
                isProcessing: isProcessing,
                isPaused: isPaused,
                isCloud: isCloud,
                indeterminate: isProcessing && server.processingIsIndeterminate
            )

            if isProcessing {
                Text("File sharing will start once processing is done")
                    .font(.system(size: 10))
                    .foregroundColor(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
            } else if isPaused {
                // Figma node 315:552 interruption prompt adapted to the menu-bar popover's width.
                VStack(spacing: 10) {
                    Text("Would you like to continue the file transfer using Internet?")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(.black)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)

                    HStack(spacing: 8) {
                        Button(action: { server.selectPausedTransferOption("later_on_wifi") }) {
                            ZStack {
                                Image("paused_later_button")
                                    .resizable()
                                    .frame(height: 30)
                                Text("Later on WiFi")
                                    .font(.system(size: 11, weight: .medium))
                                    .foregroundColor(.black)
                            }
                            .frame(maxWidth: .infinity, minHeight: 30)
                            .clipShape(Capsule())
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverOpacity: 0.92))

                        Button(action: { server.selectPausedTransferOption("continue_cloud") }) {
                            Text("Continue")
                                .font(.system(size: 11, weight: .medium))
                                .foregroundColor(.white)
                                .frame(maxWidth: .infinity, minHeight: 30)
                                .background(Color(red: 0.0, green: 122.0 / 255.0, blue: 1.0))
                                .clipShape(Capsule())
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverOpacity: 0.92))
                    }

                    if let notice = server.transferChoiceNotice, !notice.isEmpty {
                        Text(notice)
                            .font(.system(size: 10))
                            .foregroundColor(.black.opacity(0.68))
                            .multilineTextAlignment(.center)
                    }
                }
                .padding(12)
                .background(
                    RoundedRectangle(cornerRadius: 18, style: .continuous)
                        .fill(Color(red: 138.0 / 255.0, green: 172.0 / 255.0, blue: 230.0 / 255.0).opacity(0.25))
                        .overlay(
                            RoundedRectangle(cornerRadius: 18, style: .continuous)
                                .strokeBorder(Color.white.opacity(0.35), lineWidth: 1)
                        )
                )
                .padding(.top, 2)
                .transition(.opacity.combined(with: .scale(scale: 0.96)))
            } else if !server.pendingTransferNames.isEmpty {
                PendingTransferTray(fileNames: server.pendingTransferNames)
                    .padding(.top, 2)
                .transition(.opacity.combined(with: .scale(scale: 0.96)))
            } else if !isUltraFastTransfer {
                ShimmeringEncryptionBadge()
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, 10)
    }

    private struct PendingTransferTray: View {
        let fileNames: [String]

        var body: some View {
            VStack(alignment: .leading, spacing: 5) {
                Label("Pending on Wi‑Fi", systemImage: "tray.full.fill")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundColor(.orange)
                ForEach(fileNames.prefix(3), id: \.self) { name in
                    Text(name)
                        .font(.system(size: 10))
                        .foregroundColor(.secondary)
                        .lineLimit(1)
                }
                if fileNames.count > 3 {
                    Text("+ \(fileNames.count - 3) more")
                        .font(.system(size: 10))
                        .foregroundColor(.secondary)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(10)
            .background(Color.orange.opacity(0.10), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
    }

    // MARK: - Send File Button

    private var sendFileButton: some View {
        Group {
            if !server.isSendingFile && !server.isProcessingFile {
                Button(action: {
                    guard !previewMode else { return }
                    let panel = NSOpenPanel()
                    panel.allowsMultipleSelection = true
                    panel.canChooseFiles = true
                    panel.canChooseDirectories = false
                    panel.allowedContentTypes = [.item]
                    panel.title = "Choose files to send"
                    panel.center()
                    panel.makeKeyAndOrderFront(nil)
                    NSApp.activate(ignoringOtherApps: true)
                    if panel.runModal() == .OK {
                        server.sendFiles(urls: panel.urls)
                    }
                }) {

                    HStack(spacing: 8) {
                        Image(systemName: "arrow.up.doc.fill")
                            .font(.system(size: 12))
                            .foregroundColor(.accentColor)
                        Text("Send File to \(deviceDisplayName.components(separatedBy: " ").prefix(2).joined(separator: " "))")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundColor(.primary)
                            .lineLimit(1)
                        Spacer()
                        Image(systemName: "chevron.right")
                            .font(.system(size: 10))
                            .foregroundColor(.secondary)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(
                        RoundedRectangle(cornerRadius: 10)
                            .fill(Color.primary.opacity(0.05))
                            .overlay(
                                RoundedRectangle(cornerRadius: 10)
                                    .strokeBorder(Color.accentColor.opacity(0.25), lineWidth: 1)
                            )
                    )
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.97, hoverScale: 1.01, hoverOpacity: 0.94))
            }
        }
    }

    // MARK: - Preview helpers

    /// True when a real device is paired, OR when running in Canvas preview mode.
    private var isPaired: Bool { previewMode || pairingManager.isPaired }

    /// Device name shown in UI — uses a placeholder in preview.
    private var deviceDisplayName: String {
        previewMode ? "Bhanu's Pixel 8" : (pairingManager.pairedDeviceName.isEmpty ? "Android Device" : pairingManager.pairedDeviceName)
    }

    // MARK: - Computed Properties

    var isReceiving: Bool {
        server.transferProgress > 0 && server.transferProgress < 1.0 && !server.isTransferPaused
    }

    var statusColor: Color {
        if !isPaired { return .secondary }
        if server.isTransferPaused { return .orange }
        if server.isProcessingFile { return Self.processingBlue }
        if server.isCloudTransferActive { return Self.cloudflareOrangeStart }
        if server.isSendingFile || isReceiving { return Self.transferGreen }
        return clipboardManager.isSyncPaused ? .orange : .green
    }

    private static let relativeDateFormatter: RelativeDateTimeFormatter = {
        let formatter = RelativeDateTimeFormatter()
        formatter.unitsStyle = .short
        return formatter
    }()

    var statusSubtitle: String {
        if !isPaired { return "No device paired" }
        if server.isTransferPaused { return "Paused" }
        if server.isProcessingFile {
            let pct = Int(server.processingFileProgress * 100)
            return server.processingIsIndeterminate ? "Processing…" : "Processing • \(pct)%"
        }
        if isReceiving {
            let speed = server.transferSpeedString.isEmpty ? "" : " • \(server.transferSpeedString)"
            return "Receiving\(speed)"
        }
        if server.isSendingFile {
            let speed = server.transferSpeedString.isEmpty ? "" : " • \(server.transferSpeedString)"
            return "Sending\(speed)"
        }
        if clipboardManager.isSyncPaused { return "Sync is paused" }
        guard let date = clipboardManager.lastSyncedTime else { return "Connected • Ready" }
        return "Synced " + Self.relativeDateFormatter.localizedString(for: date, relativeTo: Date())
    }



    // MARK: - Actions

    func openDashboard() {
        if let window = NSApp.windows.first(where: { $0.identifier?.rawValue == "mainWindow" }) {
            window.makeKeyAndOrderFront(nil)
        } else {
            openWindow(id: "main")
        }
        NSApp.activate(ignoringOtherApps: true)
    }

    func authenticateUser() {
        if isAuthenticating { return }
        isAuthenticating = true

        let context = LAContext()
        var error: NSError?

        if context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) {
            context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: "Authenticate to re-pair") { success, _ in
                DispatchQueue.main.async {
                    self.isAuthenticating = false
                    if success { self.startRePair() }
                }
            }
        } else {
            DispatchQueue.main.async {
                self.isAuthenticating = false
                self.startRePair()
            }
        }
    }

    private func startRePair() {
        withAnimation(.spring(response: 0.3, dampingFraction: 1.0)) {
            pairingManager.clearPairing(
                onSuccess: { self.showingRePairBLE = true },
                onFailure: { _ in self.showingRePairBLE = true }
            )
        }
    }
}

// MARK: - Recent Item Model

struct RecentItem: Identifiable {
    let id    = UUID()
    let icon:  String
    let label: String
    let time:  String
}

// MARK: - Recent Item Row

struct RecentItemRow: View {
    let item:   RecentItem
    let action: () -> Void

    @State private var isHovering = false
    @State private var showCopied = false

    var body: some View {
        Button {
            action()
            withAnimation(ClipSyncMotion.snappy) { showCopied = true }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.1) {
                withAnimation(ClipSyncMotion.fastExit) { showCopied = false }
            }
        } label: {
            HStack(spacing: 10) {
                Image(systemName: showCopied ? "checkmark.circle.fill" : item.icon)
                    .font(.system(size: 12))
                    .foregroundColor(showCopied ? .green : .secondary)
                    .contentTransition(.symbolEffect(.replace))
                    .frame(width: 16)

                Text(item.label)
                    .font(.system(size: 12))
                    .foregroundColor(.primary)
                    .lineLimit(1)
                    .truncationMode(.tail)

                Spacer()

                Text(showCopied ? "Copied" : item.time)
                    .font(.system(size: 11, weight: showCopied ? .semibold : .regular))
                    .foregroundColor(showCopied ? .green : .secondary)
                    .contentTransition(.opacity)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background(
                Rectangle()
                    .fill(Color.primary.opacity(isHovering ? 0.06 : 0))
            )
            .animation(ClipSyncMotion.snappy, value: isHovering)
            .animation(ClipSyncMotion.snappy, value: showCopied)
        }
        .buttonStyle(TactileButtonStyle(pressedScale: 0.985, pressedOpacity: 0.85))
        .onHover { isHovering = $0 }
    }
}

// MARK: - Footer Label Style

struct FooterLabelStyle: LabelStyle {
    var isDestructive: Bool = false

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 4) {
            configuration.icon
                .font(.system(size: 10))
            configuration.title
                .font(.system(size: 11))
        }
        .foregroundColor(isDestructive ? .red : .secondary)
        .padding(.horizontal, 6)
        .padding(.vertical, 4)
        .contentShape(Rectangle())
    }
}

// MARK: - Visual Effect Background

struct EffectView: NSViewRepresentable {
    var material:     NSVisualEffectView.Material
    var blendingMode: NSVisualEffectView.BlendingMode

    func makeNSView(context: Context) -> NSVisualEffectView {
        let view = NSVisualEffectView()
        view.material     = material
        view.blendingMode = blendingMode
        view.state        = .active
        return view
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {
        nsView.material     = material
        nsView.blendingMode = blendingMode
    }
}

// MARK: - Shimmering Encryption Badge

struct ShimmeringEncryptionBadge: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isAnimating = false
    
    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: "lock.fill")
            Text("End to End Encrypted")
        }
        .font(.system(size: 13, weight: .medium))
        .foregroundColor(.gray)
        .frame(maxWidth: .infinity, alignment: .center)
        .overlay(
            LinearGradient(
                gradient: Gradient(colors: [.clear, Color.white.opacity(0.5), .clear]),
                startPoint: .leading,
                endPoint: .trailing
            )
            .rotationEffect(.degrees(30))
            .offset(x: isAnimating ? 250 : -250) // Increased offset since it spans infinity
            .mask(
                HStack(spacing: 4) {
                    Image(systemName: "lock.fill")
                    Text("End to End Encrypted")
                }
                .font(.system(size: 13, weight: .medium))
                .frame(maxWidth: .infinity, alignment: .center)
            )
        )
        .onAppear {
            guard !reduceMotion else { return }
            withAnimation(Animation.linear(duration: 2.5).repeatForever(autoreverses: false)) {
                isAnimating = true
            }
        }
        .onDisappear {
            isAnimating = false
        }
        .padding(.top, 2)
    }
}

#Preview {
    MenuBarView(previewMode: true)
}
