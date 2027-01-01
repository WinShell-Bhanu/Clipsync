import SwiftUI
import CoreWLAN
import CoreBluetooth

struct MacDiagnosticConsole: View {
    @Environment(\.dismiss) var dismiss
    
    @State private var logLines: [String] = []
    @State private var isChecking = true
    @State private var diagnosticsTask: Task<Void, Never>? = nil
    
    let notificationCenter = NotificationCenter.default
    
    var body: some View {
        VStack(spacing: 0) {
            // Header
            HStack {
                Text("● ● ●")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundColor(Color.gray.opacity(0.8))
                Spacer()
                HStack(spacing: 6) {
                    if isChecking {
                        ProgressView()
                            .controlSize(.small)
                            .scaleEffect(0.7)
                            .colorInvert()
                            .transition(.scale(scale: 0.8).combined(with: .opacity))
                    }
                    Text("Diagnostic Console")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(.white)
                }
                .animation(ClipSyncMotion.snappy, value: isChecking)
                Spacer()
                Button(action: { dismiss() }) {
                    Image(systemName: "xmark.circle.fill")
                        .foregroundColor(.gray)
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.88, hoverOpacity: 0.80))
            }
            .padding()
            .background(Color.black)
            
            // Console body
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(logLines.indices, id: \.self) { i in
                            Text(logLines[i])
                                .font(.system(size: 13, design: .monospaced))
                                .foregroundColor(logLines[i].contains("✓") ? .green : (logLines[i].contains("✗") ? .red : (logLines[i].contains("!") ? .yellow : .green.opacity(0.8))))
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                    .padding()
                }
                .onChange(of: logLines.count) {
                    if logLines.count > 0 {
                        withAnimation(.easeOut(duration: 0.15)) {
                            proxy.scrollTo(logLines.count - 1, anchor: .bottom)
                        }
                    }
                }
            }
            .background(Color(white: 0.12))
            
            // Footer
            if !isChecking {
                HStack {
                    Spacer()
                    Button("Close") {
                        dismiss()
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.blue)
                    .padding()
                }
                .background(Color(white: 0.12))
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(ClipSyncMotion.smooth, value: isChecking)
        .frame(width: 500, height: 400)
        .cornerRadius(12)
        .onAppear {
            runDiagnostics()
        }
        .onDisappear {
            diagnosticsTask?.cancel()
            diagnosticsTask = nil
        }
        .onReceive(notificationCenter.publisher(for: NSNotification.Name("DiagnosticPingReceived"))) { _ in
            logLines.append("  ✓ Received BLE Ping from Android")
            logLines.append("  ✓ Sent BLE ACK to Android")
        }
        .onReceive(notificationCenter.publisher(for: NSNotification.Name("DiagnosticTCPPingReceived"))) { _ in
            logLines.append("  ✓ Received TCP Ping from Android on port \(ClipSyncServer.shared.dynamicPort)")
        }
    }
    
    private func runDiagnostics() {
        diagnosticsTask?.cancel()
        logLines.append("> Starting macOS Diagnostics...")

        diagnosticsTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            logLines.append("> Checking Bluetooth adapter...")

            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled else { return }
            if WakeupReceiver.shared.isReady {
                logLines.append("  ✓ Enabled and advertising")
            } else {
                logLines.append("  ✗ Bluetooth is off, denied, or not advertising")
            }

            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            logLines.append("> Checking Wi-Fi interface...")

            let wifiClient = CWWiFiClient.shared()
            let interface = wifiClient.interface()

            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled else { return }
            if let interface = interface, interface.powerOn() {
                let ssid = interface.ssid() ?? "Unknown Network"
                logLines.append("  ✓ Connected to \"\(ssid)\"")
            } else {
                logLines.append("  ✗ Wi-Fi adapter is powered off or missing")
            }

            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            logLines.append("> Checking TCP Server...")

            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled else { return }
            if ClipSyncServer.shared.isListening {
                logLines.append("  ✓ Listening on port \(ClipSyncServer.shared.dynamicPort)")
            } else {
                logLines.append("  ✗ Server not listening. Attempting restart...")
                ClipSyncServer.shared.start()
                if ClipSyncServer.shared.isListening {
                    logLines.append("  ✓ Server restarted")
                } else {
                    logLines.append("  ✗ Server failed to start")
                }
            }

            try? await Task.sleep(nanoseconds: 500_000_000)
            guard !Task.isCancelled else { return }
            logLines.append("> Waiting for active pings from Android...")
            logLines.append("  ! Open the ClipSync app on your Android and run Diagnostics")

            try? await Task.sleep(nanoseconds: 1_000_000_000)
            guard !Task.isCancelled else { return }
            isChecking = false
        }
    }
}
