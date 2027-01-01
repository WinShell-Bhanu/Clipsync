import SwiftUI

struct SplashScreen: View {
    var onGetStarted: (() -> Void)? = nil
    private let frameSize: CGFloat = 590

    @State private var progress: CGFloat = 0.0
    @State private var showLanding = false
    @State private var revealTask: Task<Void, Never>? = nil

    var body: some View {
        ZStack {

            Color.black
                .opacity(0.95)
                .ignoresSafeArea()


            MeshBackground(
                introProgress: progress,
                shouldAnimate: false
            )
            .frame(width: frameSize, height: frameSize)


            if showLanding {
                LandingScreenAnimatedContent(onGetStarted: onGetStarted)
                    .transition(AnyTransition.opacity.combined(with: .scale(scale: 0.98)))
            }
        }
        .frame(width: frameSize, height: frameSize)
        .onAppear {
            withAnimation(.easeInOut(duration: 1.8)) {
                progress = 1.0
            }

            revealTask?.cancel()
            revealTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: 1_600_000_000)
                guard !Task.isCancelled else { return }
                withAnimation(.easeInOut(duration: 0.6)) {
                    showLanding = true
                }
            }
        }
        .onDisappear {
            revealTask?.cancel()
            revealTask = nil
        }
    }
}


struct LandingScreenAnimatedContent: View {
    var onGetStarted: (() -> Void)? = nil
    @State private var showTitle = false
    @State private var showLogo = false
    @State private var showButton = false
    @State private var showFooter = false

    var body: some View {
        ZStack {

            if showTitle {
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
                .transition(.move(edge: .top).combined(with: .opacity))
            }


            if showLogo {
                Image("logo")
                    .resizable()
                    .aspectRatio(contentMode: .fit)
                    .frame(width: 175, height: 165)
                    .offset(y: -20)
                    .transition(.scale(scale: 0.92).combined(with: .opacity))
            }


            if showButton {
                Button(action: { onGetStarted?() }) {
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
                        )
                }
                .buttonStyle(TactileButtonStyle(pressedScale: 0.96, hoverScale: 1.02))
                .offset(y: 150)
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }


            if showFooter {
                VStack(spacing: 15) {
                    Button(action: {  }) {
                        Text("Learn More")
                            .font(.custom("SF Pro", size: 14))
                            .fontWeight(.medium)
                            .foregroundColor(Color(red: 0.216, green: 0.341, blue: 0.620))
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.75))

                    Button(action: {  }) {
                        Text("About")
                            .font(.custom("SF Pro", size: 14))
                            .fontWeight(.medium)
                            .foregroundColor(Color(red: 0.216, green: 0.341, blue: 0.620))
                    }
                    .buttonStyle(TactileButtonStyle(pressedScale: 0.95, hoverOpacity: 0.75))
                }
                .offset(y: 245)
                .transition(.opacity)
            }
        }
        .frame(width: 590, height: 590)
        .onAppear {
            withAnimation(.easeOut(duration: 0.5).delay(0.1)) { showTitle = true }
            withAnimation(.spring(response: 0.6, dampingFraction: 0.75).delay(0.25)) { showLogo = true }
            withAnimation(.spring(response: 0.55, dampingFraction: 0.8).delay(0.4)) { showButton = true }
            withAnimation(.easeOut(duration: 0.4).delay(0.55)) { showFooter = true }
        }
    }
}

#Preview {
    SplashScreen()
        .frame(width: 590, height: 590)
}

