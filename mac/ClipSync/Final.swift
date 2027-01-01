// Final.swift (FinalScreen)
// Onboarding permissions screen shown after the connected animation.
// Requests Accessibility and Notification permissions; Network Access is always enabled.
// Polls permission state every 1 second so toggles update live without a relaunch.
// "Finish Setup" calls PairingManager.shared.completeSetup() to transition to NewHomeScreen.

import SwiftUI
import AppKit
import UserNotifications


// MARK: - FinalScreen

struct FinalScreen: View {
    
    @ObservedObject private var settingsStore = MacSettingsStore.shared

    @State private var showNetworkIcon = false
    @State private var showNotificationIcon = false
    @State private var showShelfIcon = false
    
    
    @State private var titleOpacity: Double = 0
    @State private var titleOffset: CGFloat = -30
    @State private var subtitleOpacity: Double = 0
    @State private var subtitleOffset: CGFloat = -20
    @State private var cardsOpacity: Double = 0
    @State private var cardsOffset: CGFloat = 50
    @State private var buttonOpacity: Double = 0
    @State private var buttonScale: CGFloat = 0.8
    
    
    
    @State private var isNotificationsGranted = false
    @AppStorage("PreferredFileStorageLocation") private var storageLocation: String = ""
    
    @State private var notificationIntent = false
    
    
    @State private var permissionTimer: Timer?
    @State private var navigateToDashboard = false
    
#if DEBUG
#endif
    
    var body: some View {
        ZStack(alignment: .topLeading) {
    
            MeshBackground(shouldAnimate: false)
                .ignoresSafeArea(.all)
            
            
            Text("Almost there. Just Need a few\npermissions")
                .font(.custom("SF Pro Display", size: 40))
                .fontWeight(.bold)
                .kerning(-1.2)
                .lineSpacing(4)
                .foregroundColor(.white)
                .padding(.top, 70)
                .offset(x: 70, y: 40 + titleOffset)
                .opacity(titleOpacity)
            
            
            RoundedRectangle(cornerRadius: 20, style: .continuous)
                .fill(Color.white.opacity(0.15))
                .frame(width: 520, height: 590)
                .shadow(color: Color.black.opacity(0.1), radius: 10, x: 0, y: 4)
                .offset(x: 90, y: 230 + cardsOffset)
                .opacity(cardsOpacity)
            
            
            Text("To keep ClipSync working smoothly, allow these\npermissions")
                .font(.custom("SF Pro", size: 24))
                .fontWeight(.medium)
                .kerning(-0.66)
                .foregroundColor(Color(red: 0.125, green: 0.263, blue: 0.600))
                .multilineTextAlignment(.center)
                .offset(x: 110, y: 250 + subtitleOffset)
                .opacity(subtitleOpacity)
            
            
            
            HStack(spacing: 10) {
                if showNetworkIcon {
                    if #available(macOS 15.0, *) {
                        Image(systemName: "folder.badge.plus")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 0.204, green: 0.780, blue: 0.349))
                            .symbolEffect(.bounce.down.byLayer, options: .repeat(.periodic(delay: 2.0)))
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    } else {
                        Image(systemName: "folder.badge.plus")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 0.204, green: 0.780, blue: 0.349))
                            .symbolEffect(.variableColor.iterative, options: .repeating)
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                
                VStack(alignment: .leading, spacing: 3) {
                    Text("File Storage Location")
                        .font(.custom("SF Pro", size: 15))
                        .fontWeight(.medium)
                        .foregroundColor(.black)
                    
                    Text(storageLocation.isEmpty ? "Select where received files will be saved." : storageLocation)
                        .font(.custom("SF Pro Display", size: 12))
                        .foregroundColor(Color(red: 0.314, green: 0.286, blue: 0.286))
                        .lineLimit(2)
                        .truncationMode(.middle)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                
                Button("Choose...") {
                    let panel = NSOpenPanel()
                    panel.canChooseDirectories = true
                    panel.canChooseFiles = false
                    panel.allowsMultipleSelection = false
                    panel.title = "Select Download Folder"
                    
                    if panel.runModal() == .OK, let url = panel.url {
                        MacSettingsStore.shared.saveCustomDownloadFolder(url)
                        storageLocation = url.path
                    }
                }
                .fixedSize()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(width: 480, height: 70)
            .background(
                RoundedRectangle(cornerRadius: 32, style: .continuous)
                    .fill(Color.white.opacity(0.6))
            )
            .offset(x: 105, y: 325 + cardsOffset)
            .opacity(cardsOpacity)
            
            
            HStack(spacing: 10) {
                if showNotificationIcon {
                    if #available(macOS 15.0, *) {
                        Image(systemName: "bell.badge")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 1.0, green: 0.231, blue: 0.188))
                            .symbolEffect(.wiggle.byLayer, options: .repeat(.periodic(delay: 2.0)))
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    } else {
                        Image(systemName: "bell.badge")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 1.0, green: 0.231, blue: 0.188))
                            .symbolEffect(.variableColor.iterative, options: .repeating)
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                
                VStack(alignment: .leading, spacing: 3) {
                    Text("Notifications")
                        .font(.custom("SF Pro", size: 15))
                        .fontWeight(.medium)
                        .foregroundColor(.black)
                    
                    Text("So we can let you know if sync is paused, or when new updates and features arrive.")
                        .font(.custom("SF Pro Display", size: 12))
                        .foregroundColor(Color(red: 0.314, green: 0.286, blue: 0.286))
                        .lineLimit(2)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                
                Toggle("", isOn: Binding(
                    get: { isNotificationsGranted || notificationIntent },
                    set: { newValue in
                        if newValue && !isNotificationsGranted {
                            notificationIntent = true
                            requestNotificationPermission()
                        } else if !newValue && isNotificationsGranted {
                            openNotificationSettings()
                        }
                    }
                ))
                .labelsHidden()
                .toggleStyle(.switch)
                .fixedSize()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(width: 480, height: 70)
            .background(
                RoundedRectangle(cornerRadius: 32, style: .continuous)
                    .fill(Color.white.opacity(0.6))
            )
            .offset(x: 105, y: 415 + cardsOffset)
            .opacity(cardsOpacity)
            
            
            HStack(spacing: 10) {
                if showShelfIcon {
                    if #available(macOS 15.0, *) {
                        Image(systemName: "tray.and.arrow.down.fill")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 0.345, green: 0.337, blue: 0.839))
                            .symbolEffect(.bounce.up.byLayer, options: .repeat(.periodic(delay: 2.0)))
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    } else {
                        Image(systemName: "tray.and.arrow.down.fill")
                            .font(.system(size: 26, weight: .medium))
                            .foregroundStyle(Color(red: 0.345, green: 0.337, blue: 0.839))
                            .symbolEffect(.variableColor.iterative, options: .repeating)
                            .frame(width: 30)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
                
                VStack(alignment: .leading, spacing: 3) {
                    Text("Sharing Shelf")
                        .font(.custom("SF Pro", size: 15))
                        .fontWeight(.medium)
                        .foregroundColor(.black)
                    
                    Text("Drag and wiggle files anywhere to drop them on the floating shelf and send to your phone.")
                        .font(.custom("SF Pro Display", size: 12))
                        .foregroundColor(Color(red: 0.314, green: 0.286, blue: 0.286))
                        .lineLimit(2)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                
                Toggle("", isOn: Binding(
                    get: { settingsStore.sharingShelfEnabled },
                    set: { settingsStore.setSharingShelfEnabled($0) }
                ))
                .labelsHidden()
                .toggleStyle(.switch)
                .environment(\.colorScheme, .light)
                .fixedSize()
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .frame(width: 480, height: 70)
            .background(
                RoundedRectangle(cornerRadius: 32, style: .continuous)
                    .fill(Color.white.opacity(0.6))
            )
            .offset(x: 105, y: 505 + cardsOffset)
            .opacity(cardsOpacity)
            
            
            Button(action: {
                print("Finish Setup tapped")
                PairingManager.shared.completeSetup()
                navigateToDashboard = true
            }) {
                Text("Finish Setup")
                    .font(.custom("SF Pro", size: 17))
                    .fontWeight(.semibold)
                    .foregroundColor(.black)
                    .frame(width: 132, height: 42)
                    .background(RoundedRectangle(cornerRadius: 21).fill(Color.white.opacity(0.8)))
            }
            .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
            .offset(x: 270, y: 605)
            .scaleEffect(buttonScale)
            .opacity(buttonOpacity)
        }
        .frame(width: 590, height: 590)
        .ignoresSafeArea()
        .onAppear {
            startAnimations()
            checkSystemPermissions()
            startPolling()
        }
        .onDisappear {
            permissionTimer?.invalidate()
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            checkSystemPermissions()
        }
        .navigationDestination(isPresented: $navigateToDashboard) {
            NewHomeScreen()
                .navigationBarBackButtonHidden(true)
        }
    }
    
    
    
    // MARK: - Animations & Permissions

    /// Staggers spring animations for title, subtitle, permission cards, and the finish button.
    private func startAnimations() {

        withAnimation(.spring(response: 0.4, dampingFraction: 1.0)) {
            titleOpacity = 1
            titleOffset = 0
        }

        withAnimation(.spring(response: 0.4, dampingFraction: 1.0).delay(0.1)) {
            subtitleOpacity = 1
            subtitleOffset = 0
        }

        withAnimation(.spring(response: 0.4, dampingFraction: 1.0).delay(0.2)) {
            cardsOpacity = 1
            cardsOffset = 0
        }

        withAnimation(.spring(response: 0.4, dampingFraction: 1.0).delay(0.4)) {
            buttonOpacity = 1
            buttonScale = 1.0
        }


        DispatchQueue.main.asyncAfter(deadline: .now() + 0.6) { withAnimation { showNetworkIcon = true } }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { withAnimation { showNotificationIcon = true } }
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { withAnimation { showShelfIcon = true } }
    }


    /// Reads UNNotificationSettings to refresh notification toggle state.
    private func checkSystemPermissions() {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            DispatchQueue.main.async {
                let noteGranted = (settings.authorizationStatus == .authorized)
                if self.isNotificationsGranted != noteGranted {
                    self.notificationIntent = false
                    withAnimation { self.isNotificationsGranted = noteGranted }
                }
            }
        }
    }


    /// Starts a 1-second repeating timer so permission toggles update in real time.
    private func startPolling() {
        permissionTimer?.invalidate()
        permissionTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { _ in
            checkSystemPermissions()
        }
    }


    /// Shows the system notification permission dialog on first request; opens Settings if already denied.
    private func requestNotificationPermission() {
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            DispatchQueue.main.async {
                if settings.authorizationStatus == .notDetermined {
                    // First time — show the system permission dialog
                    UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .badge, .sound]) { granted, _ in
                        DispatchQueue.main.async {
                            withAnimation { isNotificationsGranted = granted }
                            if !granted { notificationIntent = false }
                        }
                    }
                } else {
                    // Already denied or restricted — open Settings so user can enable manually
                    openNotificationSettings()
                    notificationIntent = false
                }
            }
        }
    }


    /// Deep-links into System Settings > Notifications.
    private func openNotificationSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.notifications") {
            NSWorkspace.shared.open(url)
        }
    }
}

#Preview {
    FinalScreen()
        .frame(width: 590, height: 590)
}
