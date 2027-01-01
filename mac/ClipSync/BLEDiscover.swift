import SwiftUI
import CoreBluetooth
import Combine
import Lottie
import Shimmer

struct BLEDiscover: View {
    var onHandshakeComplete: (() -> Void)? = nil

    private enum NextDestination: Hashable {
        case connected
        case wifiConnect
    }

    @State private var isAnimating = false
    @State private var nextDestination: NextDestination? = nil
    @State private var didNavigate = false

    @ObservedObject private var pairingSession = BlePairingSessionManager.shared
    @Environment(\.presentationMode) var presentationMode

    private var isLocalOnlyMode: Bool {
        UserDefaults.standard.string(forKey: "sync_mode") == "local"
    }

    var body: some View {
        ZStack(alignment: .topLeading) {

            // 1. Mesh Background
            MeshBackground(shouldAnimate: false)
                .frame(width: 861.5, height: 920.15)
                .position(x: 338.9, y: 313.4)
                .ignoresSafeArea()

            Group {
                switch pairingSession.state {
                case .awaitingConfirmation(let sasCode, let androidName, let localConfirmed, let remoteConfirmed):
                    confirmationView(
                        sasCode: sasCode,
                        androidName: androidName,
                        localConfirmed: localConfirmed,
                        remoteConfirmed: remoteConfirmed
                    )
                case .paired:
                    completingView
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                case .failed(let reason):
                    failedView(reason: reason)
                        .transition(.opacity.combined(with: .scale(scale: 0.96)))
                default:
                    discoveringView
                        .transition(.opacity)
                }
            }
            .animation(ClipSyncMotion.smooth, value: pairingSession.state)
        }
        .frame(width: 590, height: 590)
        .onAppear {
            isAnimating = true
            didNavigate = false
            nextDestination = nil
            pairingSession.beginPairingSession()
            if !isLocalOnlyMode {
                RegionConfig.detectAndStoreRegionIfNeeded()
            }
        }
        .onDisappear {
            pairingSession.endPairingScreen()
        }
        .onChange(of: pairingSession.state) { _, newState in
            if case .paired(let syncMode) = newState {
                triggerNavigationIfNeeded(syncMode: syncMode)
            }
        }
        .navigationDestination(item: $nextDestination) { destination in
            switch destination {
            case .connected:
                ConnectedScreen()
            case .wifiConnect:
                WiFiConnect()
            }
        }
    }

    private func triggerNavigationIfNeeded(syncMode: String) {
        guard !didNavigate else { return }
        didNavigate = true
        onHandshakeComplete?()
        let target: NextDestination = (syncMode == "local") ? .wifiConnect : .connected
        nextDestination = target
        BlePairingLog.event(
            "PAIRING_NAVIGATION_TRIGGERED",
            state: pairingSession.state.diagnosticLabel,
            ok: true,
            error: "destination=\(target == .wifiConnect ? "WiFiConnect" : "ConnectedScreen")"
        )
    }

    private var completingView: some View {
        VStack(spacing: 16) {
            ProgressView()
                .scaleEffect(1.1)
                .tint(.white)
            Text("Pairing Complete")
                .font(.system(size: 26, weight: .bold))
                .foregroundColor(.white)
            Text("Opening next screen…")
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(Color(red: 0.14, green: 0.18, blue: 0.32))
        }
        .frame(width: 590, height: 590)
    }

    // MARK: - Discovering View

    private var discoveringView: some View {
        ZStack(alignment: .topLeading) {
            // Center Animation Area
            ZStack {
                Circle()
                    .stroke(Color.white.opacity(0.2), lineWidth: 1)
                    .frame(width: 222, height: 222)
                    .scaleEffect(isAnimating ? 1.05 : 0.95)
                    .opacity(isAnimating ? 0.3 : 1)
                    .animation(.easeInOut(duration: 2.0).repeatForever(autoreverses: true), value: isAnimating)

                Circle()
                    .stroke(Color.white.opacity(0.2), lineWidth: 1)
                    .frame(width: 175.4, height: 175.4)
                    .scaleEffect(isAnimating ? 1.1 : 0.9)
                    .opacity(isAnimating ? 0 : 1)
                    .animation(.easeOut(duration: 2.0).repeatForever(autoreverses: false).delay(0.5), value: isAnimating)

                Circle()
                    .stroke(Color.white.opacity(0.2), lineWidth: 1)
                    .frame(width: 126.1, height: 126.1)
                    .scaleEffect(isAnimating ? 1.2 : 0.8)
                    .opacity(isAnimating ? 0 : 1)
                    .animation(.easeOut(duration: 2.0).repeatForever(autoreverses: false), value: isAnimating)

                Circle()
                    .fill(Color.white.opacity(0.2))
                    .frame(width: 192, height: 192)
                    .blur(radius: 10)
                    .blendMode(.overlay)

                ZStack {
                    Circle()
                        .fill(Color.white.opacity(0.1))
                        .frame(width: 87.7, height: 87.7)
                        .shadow(color: Color(red: 0.125, green: 0.263, blue: 0.6).opacity(0.15), radius: 16, x: 0, y: 8)
                        .overlay(
                            Circle()
                                .stroke(Color.white.opacity(0.3), lineWidth: 1)
                        )

                    LottieView { try await DotLottieFile.named("Bluetooth") }
                        .playing(loopMode: .playOnce)
                        .resizable()
                        .frame(width: 64, height: 64)
                }
            }
            .position(x: 291.6, y: 159.0)

            Text("Mac is Discoverable")
                .font(.system(size: 40, weight: .bold))
                .tracking(-1.2)
                .foregroundColor(.white)
                .shadow(color: Color.black.opacity(0.2), radius: 10.7, x: 0, y: 4)
                .shadow(color: Color.white.opacity(0.22), radius: 11.6, x: 0, y: 0)
                .frame(width: 362, height: 48)
                .position(x: 295.0, y: 310.0)

            Text("Launch ClipSync on your Android device and\nstart a scan to bridge the gap.")
                .font(.system(size: 15, weight: .bold))
                .tracking(-0.45)
                .foregroundColor(Color(red: 0.216, green: 0.216, blue: 0.231))
                .multilineTextAlignment(.center)
                .lineSpacing(2)
                .frame(width: 450, height: 50)
                .position(x: 294.0, y: 357.0)

            ZStack {
                RoundedRectangle(cornerRadius: 24, style: .continuous)
                    .fill(Color.white.opacity(0.4))
                    .frame(width: 269, height: 62)

                Group {
                    if let _ = NSImage(named: "macbook_badge") {
                        Image("macbook_badge")
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                    } else {
                        Image(systemName: "laptopcomputer")
                            .font(.system(size: 24))
                            .foregroundColor(.black)
                    }
                }
                .frame(width: 60, height: 38)
                .position(x: 172.0 - 161.0 + 30.0, y: 422.0 - 410.0 + 19.0)

                Text("Broadcasting as")
                    .font(.system(size: 15, weight: .medium))
                    .tracking(-0.45)
                    .foregroundColor(Color(red: 0.0, green: 0.478, blue: 1.0))
                    .frame(width: 110, height: 20, alignment: .leading)
                    .position(x: 246.0 - 161.0 + 55.0, y: 422.0 - 410.0 + 10.0)

                Text(Host.current().localizedName ?? "Mac")
                    .font(.system(size: 16, weight: .medium))
                    .tracking(-0.48)
                    .foregroundColor(.black)
                    .shimmering(active: true, animation: .easeInOut(duration: 4.0).repeatForever(autoreverses: true), bandSize: 0.6)
                    .frame(width: 161, height: 20, alignment: .leading)
                    .position(x: 246.0 - 161.0 + 80.5, y: 441.0 - 410.0 + 10.0)
            }
            .frame(width: 269, height: 62)
            .position(x: 295.5, y: 441.0)

            Button(action: {
                pairingSession.cancelPairing(sendReject: false)
                presentationMode.wrappedValue.dismiss()
            }) {
                Text("CANCEL")
                    .font(.system(size: 16, weight: .bold))
                    .tracking(0.6)
                    .foregroundColor(Color(red: 0.725, green: 0.063, blue: 0.063))
                    .frame(width: 88, height: 32)
                    .background(
                        Capsule()
                            .fill(Color.white.opacity(0.45))
                            .shadow(color: Color.black.opacity(0.06), radius: 5, x: 0, y: 0)
                    )
                    .overlay(
                        Capsule()
                            .stroke(Color.white.opacity(0.37), lineWidth: 1)
                    )
            }
            .buttonStyle(TactileButtonStyle(pressedScale: 0.94, hoverOpacity: 0.90))
            .position(x: 295.0, y: 541.0)
        }
    }

    // MARK: - 6-Digit SAS Confirmation View

    private func confirmationView(
        sasCode: String,
        androidName: String,
        localConfirmed: Bool,
        remoteConfirmed: Bool
    ) -> some View {
        VStack(spacing: 20) {
            ZStack {
                Circle()
                    .fill(Color.white.opacity(0.28))
                    .frame(width: 72, height: 72)
                    .overlay(Circle().stroke(Color.white.opacity(0.45), lineWidth: 1))
                Image(systemName: "lock.shield.fill")
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundStyle(.white)
            }

            VStack(spacing: 6) {
                Text("Confirm Pairing Code")
                    .font(.system(size: 34, weight: .bold))
                    .tracking(-0.9)
                    .foregroundColor(.white)
                    .shadow(color: Color.black.opacity(0.18), radius: 8, x: 0, y: 3)

                Text("Make sure this code matches \(androidName)")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundColor(Color(red: 0.14, green: 0.18, blue: 0.32))
            }

            Text(sasCode)
                .font(.system(size: 46, weight: .bold, design: .monospaced))
                .tracking(6)
                .foregroundColor(Color(red: 0.10, green: 0.16, blue: 0.38))
                .padding(.horizontal, 36)
                .padding(.vertical, 20)
                .background(
                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .fill(Color.white.opacity(0.78))
                        .shadow(color: Color.black.opacity(0.12), radius: 16, x: 0, y: 6)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .stroke(Color.white.opacity(0.9), lineWidth: 1.5)
                )

            if localConfirmed && !remoteConfirmed {
                HStack(spacing: 8) {
                    ProgressView()
                        .scaleEffect(0.7)
                    Text("Waiting for \(androidName) to confirm…")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(Color(red: 0.14, green: 0.18, blue: 0.32))
                }
            } else if remoteConfirmed && !localConfirmed {
                Text("\(androidName) confirmed — tap Confirm & Pair to finish.")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(Color(red: 0.08, green: 0.42, blue: 0.22))
            }

            HStack(spacing: 14) {
                Button(action: {
                    pairingSession.cancelPairing()
                }) {
                    Text("Cancel")
                        .font(.system(size: 15, weight: .semibold))
                        .foregroundColor(Color(red: 0.725, green: 0.063, blue: 0.063))
                        .frame(width: 120, height: 42)
                        .background(Capsule().fill(Color.white.opacity(0.55)))
                        .overlay(Capsule().stroke(Color.white.opacity(0.7), lineWidth: 1))
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.90))

                Button(action: {
                    pairingSession.confirmPairing()
                }) {
                    HStack(spacing: 8) {
                        if localConfirmed {
                            ProgressView()
                                .scaleEffect(0.65)
                                .tint(.white)
                        }
                        Text(localConfirmed ? "Confirmed" : "Confirm & Pair")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundColor(.white)
                    }
                    .frame(width: 168, height: 42)
                    .background(Capsule().fill(Color(red: 0.22, green: 0.36, blue: 0.88).opacity(localConfirmed ? 0.65 : 1.0)))
                    .shadow(color: Color(red: 0.22, green: 0.36, blue: 0.88).opacity(0.32), radius: 10, x: 0, y: 4)
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
                .disabled(localConfirmed)
            }
            .padding(.top, 8)
        }
        .frame(width: 590, height: 590)
        .transition(.opacity.combined(with: .scale(scale: 0.96)))
    }

    // MARK: - Failed View

    private func failedView(reason: String) -> some View {
        VStack(spacing: 18) {
            Image(systemName: "exclamationmark.triangle.fill")
                .font(.system(size: 42))
                .foregroundColor(Color(red: 0.85, green: 0.22, blue: 0.20))

            Text("Pairing Failed")
                .font(.system(size: 30, weight: .bold))
                .foregroundColor(.white)

            Text(reason)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(Color(red: 0.16, green: 0.18, blue: 0.26))
                .multilineTextAlignment(.center)
                .padding(.horizontal, 60)

            Button(action: {
                didNavigate = false
                nextDestination = nil
                pairingSession.beginPairingSession()
            }) {
                Text("Try Again")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundColor(.white)
                    .frame(width: 150, height: 42)
                    .background(Capsule().fill(Color(red: 0.22, green: 0.36, blue: 0.88)))
            }
            .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
            .padding(.top, 6)
        }
        .frame(width: 590, height: 590)
    }
}

#Preview {
    BLEDiscover()
}
