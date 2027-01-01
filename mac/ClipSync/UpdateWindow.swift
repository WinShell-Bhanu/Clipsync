import SwiftUI
import AppKit

struct UpdateWindow: View {
    @ObservedObject private var updateManager = MacUpdateManager.shared
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var upToDateAppeared = false

    private var stateKey: String {
        if updateManager.isDownloadComplete { return "ready" }
        if updateManager.isDownloading { return "downloading" }
        if updateManager.updateAvailable != nil { return "available" }
        if updateManager.isUpToDate { return "upToDate" }
        if updateManager.updateError != nil { return "error" }
        return "loading"
    }

    private var headerIconName: String {
        switch stateKey {
        case "ready": return "arrow.down.circle.fill"
        case "downloading": return "arrow.down.circle"
        case "available": return "sparkles"
        case "upToDate": return "checkmark.seal.fill"
        case "error": return "exclamationmark.triangle.fill"
        default: return "arrow.triangle.2.circlepath.circle.fill"
        }
    }

    private var headerIconColor: Color {
        switch stateKey {
        case "upToDate": return .green
        case "error": return .orange
        default: return .accentColor
        }
    }

    var body: some View {
        VStack(spacing: 20) {

            // Header Image/Icon
            Image(systemName: headerIconName)
                .font(.system(size: 60))
                .foregroundColor(headerIconColor)
                .contentTransition(.symbolEffect(.replace))
                .padding(.top, 20)
                .animation(ClipSyncMotion.preferred(ClipSyncMotion.smooth, reduceMotion: reduceMotion), value: stateKey)

            ZStack {
                if updateManager.isDownloadComplete {
                    // STATE 3: Ready to Install
                    readyToInstallView
                        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                } else if updateManager.isDownloading {
                    // STATE 2: Downloading
                    downloadingView
                        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                } else if let release = updateManager.updateAvailable {
                    // STATE 1: Info (Download & Install)
                    infoView(release: release)
                        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                } else if updateManager.isUpToDate {
                    // STATE: Already up to date
                    upToDateView
                        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                } else if updateManager.updateError != nil {
                    // STATE Error
                    errorView
                        .transition(reduceMotion ? .opacity : .opacity.combined(with: .scale(scale: 0.96)))
                } else {
                    // Loading or up to date
                    loadingView
                        .transition(.opacity)
                }
            }
            .animation(ClipSyncMotion.preferred(ClipSyncMotion.smooth, reduceMotion: reduceMotion), value: stateKey)
        }
        .padding(30)
        .frame(width: 400, height: 450)
        .background(EffectView(material: .windowBackground, blendingMode: .behindWindow))
    }
    
    // MARK: - State Views
    
    private func infoView(release: MacUpdateManager.GithubRelease) -> some View {
        VStack(spacing: 16) {
            Text("Update Available!")
                .font(.title2)
                .fontWeight(.bold)
            
            Text("Version \(release.version) is now available.")
                .font(.headline)
                .foregroundColor(.secondary)
            
            ScrollView {
                Text(release.releaseNotes)
                    .font(.body)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
            }
            .background(Color.black.opacity(0.05))
            .cornerRadius(10)
            .frame(height: 150)
            
            Spacer()
            
            HStack(spacing: 16) {
                Button(action: {
                    UpdateWindowController.shared.closeWindow()
                }) {
                    Text("Remind Me Later")
                        .frame(width: 130)
                }
                .controlSize(.large)
                
                Button(action: {
                    updateManager.startDownload(release: release)
                }) {
                    Text("Download & Install")
                        .frame(width: 140)
                        .fontWeight(.medium)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            }
        }
    }
    
    private var downloadingView: some View {
        VStack(spacing: 20) {
            Text("Downloading Update...")
                .font(.title2)
                .fontWeight(.bold)
            
            ProgressView(value: updateManager.downloadProgress, total: 1.0)
                .progressViewStyle(.linear)
                .frame(width: 250)
                .padding(.top, 20)
            
            let pct = Int(updateManager.downloadProgress * 100)
            Text("\(pct)%")
                .font(.subheadline)
                .monospacedDigit()
                .foregroundColor(.secondary)
                .contentTransition(.numericText(value: Double(pct)))
                .animation(ClipSyncMotion.snappy, value: pct)
            
            Spacer()
        }
        .padding(.top, 30)
    }
    
    private var readyToInstallView: some View {
        VStack(spacing: 16) {
            Text("Ready to Install")
                .font(.title2)
                .fontWeight(.bold)
            
            Text("The update has been downloaded and extracted successfully. The app must restart to complete the installation.")
                .font(.body)
                .multilineTextAlignment(.center)
                .foregroundColor(.secondary)
                .padding(.horizontal, 20)
            
            Spacer()
            
            HStack(spacing: 16) {
                Button(action: {
                    updateManager.cancelInstall()
                    UpdateWindowController.shared.closeWindow()
                }) {
                    Text("Cancel")
                        .frame(width: 130)
                }
                .controlSize(.large)
                
                Button(action: {
                    updateManager.executeInstall()
                }) {
                    Text("Install & Relaunch")
                        .frame(width: 140)
                        .fontWeight(.bold)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            }
        }
        .padding(.top, 20)
    }
    
    private var errorView: some View {
        VStack(spacing: 16) {
            Text("Update Failed")
                .font(.title2)
                .fontWeight(.bold)
                .foregroundColor(.red)
            
            Text(updateManager.updateError ?? "Unknown error occurred.")
                .font(.body)
                .multilineTextAlignment(.center)
                .padding()
            
            Spacer()
            
            HStack(spacing: 12) {
                Button("Close") {
                    UpdateWindowController.shared.closeWindow()
                }
                .controlSize(.large)

                Button("Retry") {
                    updateManager.checkForUpdate(manual: true)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            }
        }
    }
    
    private var loadingView: some View {
        VStack(spacing: 20) {
            ProgressView()
                .scaleEffect(1.5)
            Text("Checking for updates...")
                .font(.headline)
                .foregroundColor(.secondary)
        }
        .padding(.top, 50)
    }
    
    private var upToDateView: some View {
        VStack(spacing: 16) {
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 44))
                .foregroundColor(.green)
                .symbolEffect(.bounce, value: upToDateAppeared)
                .onAppear { upToDateAppeared = true }
            
            Text("You're Up to Date!")
                .font(.title2)
                .fontWeight(.bold)
            
            Text("ClipSync is running the latest version. No update is needed.")
                .font(.body)
                .foregroundColor(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 20)
            
            Spacer()
            
            Button("Close") {
                UpdateWindowController.shared.closeWindow()
            }
            .controlSize(.large)
        }
        .padding(.top, 10)
    }
}

// MARK: - Window Controller

class UpdateWindowController: NSObject, NSWindowDelegate {
    static let shared = UpdateWindowController()
    private var window: NSWindow?
    
    func showWindow() {
        if let window = window, window.isVisible {
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            return
        }
        
        let updateView = UpdateWindow()
        let hostingController = NSHostingController(rootView: updateView)
        
        let newWindow = NSWindow(
            contentRect: NSRect(x: 0, y: 0, width: 400, height: 450),
            styleMask: [.titled, .closable, .fullSizeContentView],
            backing: .buffered,
            defer: false
        )
        
        newWindow.title = "ClipSync Updater"
        newWindow.titlebarAppearsTransparent = true
        newWindow.isMovableByWindowBackground = true
        newWindow.isReleasedWhenClosed = false
        newWindow.delegate = self
        newWindow.contentViewController = hostingController
        newWindow.center()
        
        self.window = newWindow
        newWindow.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
    }
    
    func closeWindow() {
        window?.close()
        window = nil
    }

    func windowWillClose(_ notification: Notification) {
        if (notification.object as? NSWindow) === window {
            window = nil
        }
    }
}
