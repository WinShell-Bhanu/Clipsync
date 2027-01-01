


// ClipSyncApp.swift
// App entry point. Registers defaults, boots Firebase, and starts clipboard sync
// if the Mac is already paired. Also owns the main SwiftUI window configuration.

import SwiftUI
import FirebaseCore
import FirebaseMessaging
import AppKit
import Combine
import IOKit.pwr_mgt
import UserNotifications


// MARK: - App Entry Point

@main
struct ClipSyncApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var appDelegate
    @ObservedObject private var pairingManager = PairingManager.shared

    /// Registers default preferences, migrates secrets to Keychain, initialises Firebase,
    /// and resumes clipboard sync/listening if a valid pairing was previously saved.
    init() {

        // M1: migrate legacy UserDefaults secrets to Keychain (idempotent, safe to call every launch)
        KeychainHelper.migrateFromUserDefaults(udKey: "encryption_key", keychainAccount: "encryption_key")
        KeychainHelper.migrateFromUserDefaults(udKey: "current_pairing_id", keychainAccount: "current_pairing_id")

        UserDefaults.standard.register(defaults: [
            "syncToMac": true,
            "syncFromMac": true,
            "sharingShelfEnabled": true
        ])

        #if SELF_COMPILED
        // Self-compiled builds default to Local-Only mode so users don't need
        // Firebase credentials (GoogleService-Info.plist) to run or archive locally.
        if UserDefaults.standard.string(forKey: "sync_mode") == nil {
            UserDefaults.standard.set("local", forKey: "sync_mode")
        }
        #endif

        let isLocalOnlyMode = UserDefaults.standard.string(forKey: "sync_mode") == "local"
        if !isLocalOnlyMode {
            _ = FirebaseManager.shared
        }
        PairingManager.shared.restorePairing()

        if PairingManager.shared.isPaired {
             ClipboardManager.shared.startMonitoring()
             if !isLocalOnlyMode {
                 ClipboardManager.shared.listenForAndroidClipboard()
             }
             // Start the always-on TCP server
             ClipSyncServer.shared.start()
        }
        // Always start BLE wakeup receiver — even unpaired, Android must be able
        // to find and connect to this GATT service during first-time pairing.
        WakeupReceiver.shared.start()
    }

    var body: some Scene {
        WindowGroup(id: "main") {
            ContentView()
                .background(WindowConfigurator { window in
                    window.identifier = NSUserInterfaceItemIdentifier("mainWindow")
                    window.titleVisibility = .hidden
                    window.titlebarAppearsTransparent = true
                    window.styleMask.insert(.fullSizeContentView)
                    window.isOpaque = false
                    window.backgroundColor = .clear
                    window.toolbar?.showsBaselineSeparator = false
                    window.isMovableByWindowBackground = true
                })
        }
        .windowStyle(.hiddenTitleBar)
        .handlesExternalEvents(matching: Set(arrayLiteral: "main"))
        .windowToolbarStyle(.unified)
        .windowResizability(.contentSize)
        .defaultSize(width: 590, height: 590)
        .commands {
            CommandGroup(replacing: .appSettings) {
                Button("Settings…") {
                    NotificationCenter.default.post(name: .openSettingsTab, object: nil)
                    if let win = NSApp.windows.first(where: { $0.identifier?.rawValue == "mainWindow" }) {
                        win.makeKeyAndOrderFront(nil)
                    }
                    NSApp.activate(ignoringOtherApps: true)
                }
                .keyboardShortcut(",", modifiers: .command)
            }
        }
    }
}


// MARK: - Window Configuration

/// Applies NSWindow styling (transparent title bar, vibrancy, movable by background)
/// to the SwiftUI window on first layout via an invisible NSView bridge.
private struct WindowConfigurator: NSViewRepresentable {
    let configure: (NSWindow) -> Void

    init(_ configure: @escaping (NSWindow) -> Void) {
        self.configure = configure
    }

    func makeNSView(context: Context) -> NSView {
        let view = NSView(frame: .zero)
        DispatchQueue.main.async { [weak view] in
            if let win = view?.window { configure(win) }
        }
        return view
    }


    func updateNSView(_ nsView: NSView, context: Context) {
        DispatchQueue.main.async { [weak nsView] in
            if let win = nsView?.window { configure(win) }
        }
    }
}




// MARK: - AppDelegate

/// Wires up FCM messaging, push notifications, the menu bar status item, and
/// the OTP popover. Also manages the Dock icon visibility based on paired state.
class AppDelegate: NSObject, NSApplicationDelegate, MessagingDelegate, UNUserNotificationCenterDelegate, OTPNotificationDelegate {

    // MARK: - Properties

    var statusItem: NSStatusItem?
    var popover: NSPopover?
    var cancellables = Set<AnyCancellable>()
    var assertionID: IOPMAssertionID = 0
    var globalEventMonitor: Any?

    // MARK: - Lifecycle

    /// Boots FCM, notification permissions, builds the popover, and starts
    /// observing pairing state to show/hide the menu bar icon.
    func applicationDidFinishLaunching(_ notification: Notification) {
        // Listen for update notifications globally so background checks or pushes can trigger the UI
        NotificationCenter.default.publisher(for: .showUpdateDialog)
            .receive(on: DispatchQueue.main)
            .sink { _ in
                UpdateWindowController.shared.showWindow()
            }
            .store(in: &cancellables)
        
        // Automatically check for updates silently in the background (when enabled in Settings)
        if MacSettingsStore.autoCheckUpdatesOnLaunchEnabled {
            DispatchQueue.main.asyncAfter(deadline: .now() + 3.0) {
                MacUpdateManager.shared.checkForUpdate(manual: false)
            }
        }
        
        let isLocalOnlyMode = UserDefaults.standard.string(forKey: "sync_mode") == "local"

        if !isLocalOnlyMode {
            // Set FCM delegate
            Messaging.messaging().delegate = self
        }
        
        UNUserNotificationCenter.current().delegate = self
        
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound]) { granted, error in
            // Handle notification permission result
        }
        
        if !isLocalOnlyMode {
            NSApplication.shared.registerForRemoteNotifications()
        }

        let pop = NSPopover()
        pop.contentSize = NSSize(width: 280, height: 400)
        pop.behavior = .transient
        let hostingController = NSHostingController(rootView: MenuBarView())
        pop.contentViewController = hostingController
        self.popover = pop

        // Force view load to eliminate first-click lag
        _ = hostingController.view

        // Listen for clicks outside the app to close the popover
        globalEventMonitor = NSEvent.addGlobalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown]) { [weak self] event in
            if self?.popover?.isShown == true {
                self?.popover?.performClose(event)
            }
        }


        OTPNotificationManager.shared.delegate = self

        SharingShelfCoordinator.shared.onBeforeSummon = { [weak self] in
            if self?.popover?.isShown == true {
                self?.popover?.performClose(nil)
            }
        }

        PairingManager.shared.$isPaired
            .combineLatest(PairingManager.shared.$isSetupComplete)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] paired, _ in
                self?.updateMenuBarState(show: paired)
                self?.updateDockPolicy()
                SharingShelfCoordinator.shared.syncMonitoringState()


                if paired && !MacSettingsStore.isFullOfflineModeEnabled {
                    FirebaseManager.shared.ensureAnonymousAuth()
                    CloudTransferCoordinator.shared.startMonitoringIfPaired()
                } else {
                    CloudTransferCoordinator.shared.stopMonitoring()
                }

                if paired && UserDefaults.standard.string(forKey: "sync_mode") != "local" {
                    OTPNotificationManager.shared.startListening()
                } else {
                    OTPNotificationManager.shared.stopListening()
                }
            }
            .store(in: &cancellables)
            
        // Observe transfer state (local + cloud + pre-transfer processing) to prevent sleep
        Publishers.CombineLatest4(
            ClipSyncServer.shared.$hasActiveClient,
            ClipSyncServer.shared.$isSendingFile,
            ClipSyncServer.shared.$isCloudTransferActive,
            ClipSyncServer.shared.$isProcessingFile
        )
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _, _, _, _ in
                self?.syncKeepAwakeAssertion()
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: .dockPolicyPreferenceChanged)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.updateDockPolicy()
            }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: .keepAwakePreferenceChanged)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                self?.syncKeepAwakeAssertion()
            }
            .store(in: &cancellables)
    }

    private func syncKeepAwakeAssertion() {
        let transferActive = ClipSyncServer.shared.hasActiveClient
            || ClipSyncServer.shared.isSendingFile
            || ClipSyncServer.shared.isCloudTransferActive
            || ClipSyncServer.shared.isProcessingFile
        if transferActive && MacSettingsStore.keepAwakeDuringTransfersEnabled {
            preventAppSleep()
        } else {
            allowAppSleep()
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        if let monitor = globalEventMonitor {
            NSEvent.removeMonitor(monitor)
            globalEventMonitor = nil
        }
        allowAppSleep()
        MacSettingsStore.shared.onAppWillTerminate()
        OTPNotificationManager.shared.stopListening()
        SharingShelfCoordinator.shared.shutdown()
    }

    // MARK: - Dock & Menu Bar

    /// Respects user's Dock icon preference when paired; always shows Dock when unpaired (onboarding).
    func updateDockPolicy() {
        let showDockWhenPaired = UserDefaults.standard.bool(forKey: MacSettingsStore.showDockIconKey)
        let mainWindow = NSApp.windows.first { $0.identifier?.rawValue == "mainWindow" }
        let wasVisible = mainWindow?.isVisible == true

        if PairingManager.shared.isPaired && PairingManager.shared.isSetupComplete && !showDockWhenPaired {
            if NSApp.activationPolicy() != .accessory {
                NSApp.setActivationPolicy(.accessory)
            }
        } else {
            if NSApp.activationPolicy() != .regular {
                NSApp.setActivationPolicy(.regular)
            }
            if !PairingManager.shared.isPaired {
                DispatchQueue.main.async {
                    NSApp.activate(ignoringOtherApps: true)
                }
            }
        }

        if wasVisible, let win = mainWindow {
            DispatchQueue.main.async {
                win.makeKeyAndOrderFront(nil)
            }
        }
    }


    /// Creates the NSStatusItem when paired, removes it when unpaired.
    func updateMenuBarState(show: Bool) {
        if show {
            if statusItem == nil {
                let newItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
                if let button = newItem.button {
                    button.image = NSImage(systemSymbolName: "doc.on.clipboard", accessibilityDescription: "ClipSync")
                    button.action = #selector(togglePopover(_:))
                }
                statusItem = newItem
            }
        } else {
            if let item = statusItem {
                NSStatusBar.system.removeStatusItem(item)
                statusItem = nil
            }
        }
    }


    /// If a recent OTP exists, re-shows its bubble; otherwise toggles the settings popover.
    @objc func togglePopover(_ sender: AnyObject?) {


        if OTPNotificationManager.shared.hasRecentOTP {
            OTPNotificationManager.shared.reshowLastBubble()
            return
        }

        guard let button = statusItem?.button, let popover = popover else { return }

        if popover.isShown {
            popover.performClose(sender)
        } else {
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
            NSApp.activate(ignoringOtherApps: true)
        }
    }


    /// Uses IOPMAssertion to prevent the system from idle-sleeping while ClipSync is monitoring.
    func preventAppSleep() {
        if assertionID != 0 { return } // Already preventing sleep

        let reason = "ClipSync active file transfer" as CFString
        var newID: IOPMAssertionID = 0
        let success = IOPMAssertionCreateWithName(
            kIOPMAssertionTypePreventUserIdleSystemSleep as CFString,
            IOPMAssertionLevel(kIOPMAssertionLevelOn),
            reason,
            &newID
        )

        if success == kIOReturnSuccess {
            assertionID = newID
        } else {
            assertionID = 0
        }
    }

    func allowAppSleep() {
        if assertionID != 0 {
            IOPMAssertionRelease(assertionID)
            assertionID = 0
        }
    }


    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        return false
    }

    deinit {
        if let monitor = globalEventMonitor {
            NSEvent.removeMonitor(monitor)
            globalEventMonitor = nil
        }
        NotificationCenter.default.removeObserver(self)
        if assertionID != 0 {
            IOPMAssertionRelease(assertionID)
        }
    }
    
    
    // MARK: - MessagingDelegate

    /// Receives the refreshed FCM token and stores it in Firestore.
    /// C3 fix: removed all_devices topic subscription — it's a phishing vector.
    func messaging(_ messaging: Messaging, didReceiveRegistrationToken fcmToken: String?) {
        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else {
            return
        }
        guard let token = fcmToken else { return }
        
        // Store token in Firestore
        Task {
            await FCMTokenManager.shared.storeFCMToken(token: token)
        }
    }

    /// Hands the APNs device token to Firebase so it can map it to the FCM token.
    /// M8 fix: no longer logs the raw APNs token hex in cleartext.
    func application(_ application: NSApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else { return }
        Messaging.messaging().apnsToken = deviceToken
    }

    func application(_ application: NSApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        // Handle failure silently in production
    }
    
    /// Handles incoming push notifications while the app is running.
    func application(_ application: NSApplication, didReceiveRemoteNotification userInfo: [String : Any]) {
        guard let type = userInfo["type"] as? String else { return }
        if type == "wake_up" {
            // Fetch latest clipboard immediately
            ClipboardManager.shared.pullClipboard()
        } else if type == "cloud_transfer_update" {
            let transferId = userInfo["transferId"] as? String
            let action = userInfo["action"] as? String
            CloudTransferCoordinator.shared.handlePushWakeup(transferId: transferId, action: action)
        }
    }
    
    // MARK: - UNUserNotificationCenterDelegate

    /// Ensures banners and sounds appear even while the app is in the foreground.
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        // Show notification even when app is in foreground
        completionHandler([.banner, .sound, .badge])
    }

    /// Handles a notification tap: if it's an update notification, saves the
    /// update info and fires `.showUpdateDialog` so NewHomeScreen can present the alert.
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let userInfo = response.notification.request.content.userInfo
        
        if let type = userInfo["type"] as? String {
            if type == "update" {
                let version = userInfo["version"] as? String ?? "Unknown"
                let downloadUrl = userInfo["downloadUrl"] as? String ?? ""
                let releaseNotes = userInfo["releaseNotes"] as? String ?? "New update available!"
                
                UpdateNotificationManager.shared.savePendingUpdate(
                    version: version,
                    downloadUrl: downloadUrl,
                    releaseNotes: releaseNotes
                )
                
                NotificationCenter.default.post(name: .showUpdateDialog, object: nil)
            } else if type == "file" {
                if let path = userInfo["path"] as? String {
                    let url = URL(fileURLWithPath: path)
                    NSWorkspace.shared.selectFile(url.path, inFileViewerRootedAtPath: "")
                }
            }
        }
        
        completionHandler()
    }
}


// MARK: - Notification Names

extension Notification.Name {
    static let showUpdateDialog = Notification.Name("showUpdateDialog")
}
