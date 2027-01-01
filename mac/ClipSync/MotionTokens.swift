import SwiftUI

enum ClipSyncMotion {
    static let snappy = Animation.spring(response: 0.22, dampingFraction: 0.92)
    static let smooth = Animation.spring(response: 0.30, dampingFraction: 1.0)
    static let gentle = Animation.spring(response: 0.38, dampingFraction: 0.90)
    static let celebration = Animation.spring(response: 0.42, dampingFraction: 0.72)
    static let fastExit = Animation.easeOut(duration: 0.16)
    static let reduced = Animation.easeOut(duration: 0.14)

    static func preferred(_ animation: Animation, reduceMotion: Bool) -> Animation {
        reduceMotion ? reduced : animation
    }
}

struct TactileButtonStyle: ButtonStyle {
    var pressedScale: CGFloat = 0.96
    var hoverScale: CGFloat = 1.0
    var pressedOpacity: Double = 0.88
    var hoverOpacity: Double = 1.0

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled
    @State private var isHovered = false

    func makeBody(configuration: Configuration) -> some View {
        let activePress = configuration.isPressed && isEnabled
        let activeHover = isHovered && isEnabled && !activePress
        let scale: CGFloat = reduceMotion
            ? 1.0
            : (activePress ? pressedScale : (activeHover ? hoverScale : 1.0))
        let opacity: Double = activePress ? pressedOpacity : (activeHover ? hoverOpacity : 1.0)

        configuration.label
            .scaleEffect(scale)
            .opacity(opacity)
            .animation(
                reduceMotion
                    ? ClipSyncMotion.reduced
                    : .interactiveSpring(response: 0.18, dampingFraction: 0.82),
                value: activePress
            )
            .animation(
                reduceMotion ? ClipSyncMotion.reduced : ClipSyncMotion.snappy,
                value: activeHover
            )
            .onHover { hovering in
                isHovered = hovering
            }
    }
}

extension View {
    func clipSyncBannerTransition(reduceMotion: Bool) -> AnyTransition {
        if reduceMotion {
            return .opacity
        }
        return .move(edge: .top).combined(with: .opacity)
    }

    func clipSyncModalTransition(reduceMotion: Bool) -> AnyTransition {
        if reduceMotion {
            return .opacity
        }
        return .scale(scale: 0.95).combined(with: .opacity)
    }
}
