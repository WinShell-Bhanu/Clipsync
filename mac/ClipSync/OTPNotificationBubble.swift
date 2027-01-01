// OTPNotificationBubble.swift
// Floating semi-transparent bubble that appears below the menu bar icon when an OTP arrives.
// OTP digits are masked until the user hovers over them. Shows a Lottie tick animation
// and a shimmer effect. Auto-dismisses after ~5 seconds with a fade-out animation.

import SwiftUI

import Shimmer

// MARK: - OTPNotificationBubble

struct OTPNotificationBubble: View {
    let otpCode: String
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var opacity: Double = 0
    @State private var scale: CGFloat = 0.92
    @State private var offset: CGFloat = 8
    @State private var isHovering: Bool = false
    @State private var isShimmerActive: Bool = true
    @State private var appeared: Bool = false
    @State private var shimmerStopWork: DispatchWorkItem?
    @State private var dismissAnimWork: DispatchWorkItem?

    private let animationId = UUID()

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: "checkmark.circle.fill")
                .resizable()
                .scaledToFit()
                .foregroundColor(.green)
                .frame(width: 40, height: 40)
                .symbolEffect(.bounce, value: appeared)

            Text(isHovering ? otpCode : String(repeating: "*", count: otpCode.count))
                .font(.system(size: 20, weight: .bold, design: .rounded))
                .monospacedDigit()
                .foregroundColor(.primary)
                .contentTransition(.opacity)
                .frame(maxWidth: .infinity, alignment: .center)
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 8))
                .overlay(
                    RoundedRectangle(cornerRadius: 8)
                        .strokeBorder(Color.blue.opacity(isHovering ? 0.45 : 0.2), lineWidth: 1)
                )
                .onHover { hovering in
                    withAnimation(ClipSyncMotion.preferred(ClipSyncMotion.snappy, reduceMotion: reduceMotion)) {
                        isHovering = hovering
                    }
                }

            Text("OTP Copied Successfully")
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(.white.opacity(0.9))
                .shimmering(
                    active: isShimmerActive && !reduceMotion,
                    animation: .linear(duration: 3.5).delay(0).repeatForever(autoreverses: false)
                )
        }
        .padding(16)
        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .strokeBorder(.white.opacity(0.15), lineWidth: 0.5)
        )
        .shadow(color: Color.black.opacity(0.15), radius: 20, x: 0, y: 10)
        .opacity(opacity)
        .scaleEffect(reduceMotion ? 1.0 : scale)
        .offset(y: reduceMotion ? 0 : offset)
        .onAppear {
            appeared = true
            withAnimation(ClipSyncMotion.preferred(.spring(response: 0.36, dampingFraction: 0.82), reduceMotion: reduceMotion)) {
                opacity = 1
                scale = 1
                offset = 0
            }

            let shimmerWork = DispatchWorkItem {
                isShimmerActive = false
            }
            shimmerStopWork = shimmerWork
            DispatchQueue.main.asyncAfter(deadline: .now() + 4.5, execute: shimmerWork)

            let dismissWork = DispatchWorkItem {
                withAnimation(ClipSyncMotion.preferred(ClipSyncMotion.fastExit, reduceMotion: reduceMotion)) {
                    opacity = 0
                    scale = 0.94
                    offset = -8
                }
            }
            dismissAnimWork = dismissWork
            DispatchQueue.main.asyncAfter(deadline: .now() + 5.0, execute: dismissWork)
        }
        .onDisappear {
            shimmerStopWork?.cancel()
            shimmerStopWork = nil
            dismissAnimWork?.cancel()
            dismissAnimWork = nil
        }
    }
}


// MARK: - OTPBubbleWindow

/// Borderless NSWindow that positions the OTP bubble below the status bar button.
/// Auto-closes via a Timer after 5.5 seconds.
class OTPBubbleWindow: NSWindow {
    private var autoCloseTimer: Timer?


    init(otpCode: String, statusItemButton: NSStatusBarButton) {
        let buttonFrame = statusItemButton.window?.frame ?? .zero

        let bubbleWidth: CGFloat = 220
        let bubbleHeight: CGFloat = 140
        let screenFrame = NSScreen.main?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
        
        let xPosition = buttonFrame == .zero ? (screenFrame.maxX - bubbleWidth - 20) : buttonFrame.midX - (bubbleWidth / 2)
        let yPosition = buttonFrame == .zero ? (screenFrame.maxY - bubbleHeight - 20) : buttonFrame.minY - bubbleHeight - 8

        let contentRect = NSRect(
            x: xPosition,
            y: yPosition,
            width: bubbleWidth,
            height: bubbleHeight
        )

        super.init(
            contentRect: contentRect,
            styleMask: [.borderless],
            backing: .buffered,
            defer: false
        )

        self.isOpaque = false
        self.backgroundColor = .clear
        self.hasShadow = false
        self.level = .popUpMenu
        self.collectionBehavior = [.canJoinAllSpaces, .stationary]
        self.isMovable = false
        self.ignoresMouseEvents = false
        self.isReleasedWhenClosed = false

        let hostingView = NSHostingView(rootView: OTPNotificationBubble(otpCode: otpCode))
        hostingView.layer?.backgroundColor = NSColor.clear.cgColor
        self.contentView = hostingView

        self.autoCloseTimer = Timer.scheduledTimer(withTimeInterval: 5.5, repeats: false) { [weak self] _ in
            self?.cleanup()
        }
    }


    func cleanup() {
        let performClose = { [weak self] in
            guard let self = self else { return }

            self.autoCloseTimer?.invalidate()
            self.autoCloseTimer = nil
            self.contentView = nil
            self.orderOut(nil)
            self.close()
        }
        if Thread.isMainThread {
            performClose()
        } else {
            DispatchQueue.main.async(execute: performClose)
        }
    }

    override var canBecomeKey: Bool { false }
    override var canBecomeMain: Bool { false }


    deinit {
        autoCloseTimer?.invalidate()
        autoCloseTimer = nil
    }
}

#Preview {
    OTPNotificationBubble(otpCode: "123456")
        .frame(width: 220, height: 140)
        .padding()
        .background(Color.black)
}
