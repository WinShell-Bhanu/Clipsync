// LandingScreen.swift
// Welcome / onboarding screen shown when no pairing exists.
// Displays the app logo, tagline, and a "Get Started" button that navigates
// to QRGenScreen. Background animation can be paused while SplashScreen is visible.

import Foundation
import SwiftUI
import AppKit

// MARK: - LandingScreen

struct LandingScreen: View {

    @State private var navigateToSyncMode = false
    var isBackgroundPaused: Bool = false

    #if DEBUG
    #endif

    var body: some View {
        NavigationStack {
            GeometryReader { geometry in
                ZStack {

                    MeshBackground(shouldAnimate: !isBackgroundPaused)
                        .ignoresSafeArea()


                    ZStack {

                        VStack(spacing: 8) {
                            Text("ClipSync")
                                .font(.custom("SF Pro Display", size: 64))
                                .fontWeight(.bold)
                                .kerning(-3)
                                .foregroundColor(.white)

                            Text("ReImagined the Apple Way")
                                .font(.custom("SF Pro Display", size: 28))
                                .fontWeight(.semibold)
                                .kerning(-1)
                                .multilineTextAlignment(.center)
                                .foregroundStyle(
                                    LinearGradient(
                                        colors: [
                                            Color(red: 0.643, green: 0.537, blue: 0.839),
                                            Color(red: 0.314, green: 0.200, blue: 0.812)
                                        ],
                                        startPoint: .leading,
                                        endPoint: .trailing
                                    )
                                )
                        }
                        .offset(y: -220)


                        Image("logo")
                            .resizable()
                            .aspectRatio(contentMode: .fit)
                            .frame(width: 175, height: 165)
                            .offset(y: -20)


                        Button(action: {
                            navigateToSyncMode = true
                        }) {
                            Text("Get Started")
                                .font(.custom("SF Pro Display", size: 20))
                                .fontWeight(.medium)
                                .foregroundColor(Color(red: 0.38, green: 0.498, blue: 0.612))
                                .frame(width: 161, height: 49)
                                .background(
                                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                                        .fill(.ultraThinMaterial)
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 24, style: .continuous)
                                                .fill(Color.white.opacity(0.8))
                                        )
                                        .overlay(
                                            LinearGradient(
                                                colors: [
                                                    Color.white.opacity(0.35),
                                                    Color.white.opacity(0.12),
                                                    Color.white.opacity(0.02),
                                                    Color.white.opacity(0.20)
                                                ],
                                                startPoint: .topLeading,
                                                endPoint: .bottomTrailing
                                            )
                                        )
                                        .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                                )
                                .overlay(
                                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                                        .strokeBorder(
                                            LinearGradient(
                                                colors: [
                                                    Color.white.opacity(0.55),
                                                    Color.white.opacity(0.15)
                                                ],
                                                startPoint: .top,
                                                endPoint: .bottom
                                            ),
                                            lineWidth: 1.0
                                        )
                                )
                                .shadow(color: Color.black.opacity(0.12), radius: 10, x: 0, y: 6)
                        }
                        .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
                        .offset(y: 170)


                        VStack(spacing: 25) {
                            Button(action: {
                            }) {
                                Text("Learn More")
                                    .font(.custom("SF Pro", size: 14))
                                    .fontWeight(.medium)
                                    .foregroundColor(Color(red: 0.216, green: 0.341, blue: 0.620))
                            }
                            .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.75))

                            Button(action: {
                            }) {
                                Text("About")
                                    .font(.custom("SF Pro", size: 14))
                                    .fontWeight(.medium)
                                    .foregroundColor(Color(red: 0.216, green: 0.341, blue: 0.620))
                            }
                            .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.75))
                        }
                        .offset(y: 255)
                    }
                    .frame(width: 590, height: 590)
                    .position(x: geometry.size.width / 2, y: geometry.size.height / 2)
                }
            }
            .toolbar(.hidden)
            .navigationDestination(isPresented: $navigateToSyncMode) {
                SyncMode()
            }
        }
        .frame(width: 590, height: 590)
    }
}

#Preview {
    LandingScreen()
        .frame(width: 590, height: 590)
}

