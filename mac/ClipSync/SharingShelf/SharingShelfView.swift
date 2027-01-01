// SharingShelfView.swift
// Figma-matched ClipSync V3 Sharing Shelf UI (node 184:342, 300 × 258 pt).
// Uses exact supplied custom SVG icons, translucent glass card + detached
// Trash (30 × 30) and Share (62 × 30) pills, and pure black Share text.

import AppKit
import SwiftUI

struct SharingShelfView: View {
    @ObservedObject var coordinator: SharingShelfCoordinator
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private let cardWidth: CGFloat = 300
    private let cardHeight: CGFloat = 220
    private let dropZoneWidth: CGFloat = 276
    private let dropZoneHeight: CGFloat = 156

    private let headerTint = Color(red: 161.0 / 255.0, green: 154.0 / 255.0, blue: 159.0 / 255.0) // #A19A9F
    private let highlightStrokeColor = Color(red: 105.0 / 255.0, green: 120.0 / 255.0, blue: 255.0 / 255.0) // #6978FF

    private var hasStagedItems: Bool {
        !coordinator.stagedItems.isEmpty
    }

    private var isShelfVisible: Bool {
        coordinator.presentationState.isDisplayed
    }

    private var presentationScaleAnchor: UnitPoint {
        coordinator.placementAnchor == .belowCursor ? .top : .bottom
    }

    private var presentationAnimation: Animation? {
        switch coordinator.presentationState {
        case .hidden:
            return nil
        case .visible:
            return ShelfMotion.easeOut(
                duration: reduceMotion
                    ? ShelfMotion.reducedMotionFadeDuration
                    : ShelfMotion.shelfEnterDuration
            )
        case .dismissing(let duration):
            return ShelfMotion.easeOut(duration: duration)
        }
    }

    private var controlsTransition: AnyTransition {
        if reduceMotion {
            return .opacity
        }
        return .opacity
            .combined(with: .scale(scale: 0.94, anchor: .top))
            .combined(with: .offset(y: -6))
    }

    var body: some View {
        VStack(spacing: 8) {
            mainCard
            if hasStagedItems {
                bottomControls
                    .transition(controlsTransition)
                    .allowsHitTesting(hasStagedItems && !coordinator.isInteractionLockedForExit)
            }
        }
        .animation(
            ShelfMotion.easeOut(
                duration: hasStagedItems
                    ? ShelfMotion.controlsEnterDuration
                    : ShelfMotion.controlsExitDuration
            ),
            value: hasStagedItems
        )
        .frame(width: cardWidth, height: 258, alignment: .top)
        .scaleEffect(isShelfVisible || reduceMotion ? 1.0 : 0.95, anchor: presentationScaleAnchor)
        .opacity(isShelfVisible ? 1.0 : 0.0)
        .allowsHitTesting(!coordinator.isInteractionLockedForExit)
        .animation(presentationAnimation, value: coordinator.presentationState)
        .onHover { inside in
            coordinator.setPointerInside(inside)
        }
    }

    // MARK: - Main Card (300 × 220 pt)

    private var mainCard: some View {
        VStack(spacing: 0) {
            headerBar
                .frame(height: 48)

            dropZone
                .frame(width: dropZoneWidth, height: dropZoneHeight)
                .padding(.bottom, 16)
        }
        .frame(width: cardWidth, height: cardHeight, alignment: .top)
        .shelfGlassSurface(cornerRadius: 18)
    }

    private var headerBar: some View {
        ZStack {
            ShelfWindowDragHandle()

            HStack(spacing: 0) {
                Image("shelf_tray")
                    .resizable()
                    .scaledToFit()
                    .frame(width: 19, height: 19)
                    .padding(.leading, 12)

                Text(headerTitle)
                    .font(.custom("SF Pro Display", size: 16).weight(.medium))
                    .foregroundColor(headerTint)
                    .lineLimit(1)
                    .padding(.leading, 6)

                Spacer(minLength: 8)

                Button(action: { coordinator.togglePin() }) {
                    ZStack {
                        Image("shelf_pin_unpinned")
                            .resizable()
                            .scaledToFit()
                            .frame(width: 14, height: 20)
                            .opacity(coordinator.isPinned ? 0 : 1)
                            .scaleEffect(coordinator.isPinned && !reduceMotion ? 0.90 : 1.0)

                        Image("shelf_pin_pinned")
                            .resizable()
                            .scaledToFit()
                            .frame(width: 14, height: 20)
                            .opacity(coordinator.isPinned ? 1 : 0)
                            .scaleEffect(coordinator.isPinned || reduceMotion ? 1.0 : 0.90)
                    }
                    .animation(ShelfMotion.easeOut(duration: ShelfMotion.pinToggleDuration), value: coordinator.isPinned)
                    .frame(width: 24, height: 24)
                    .contentShape(Rectangle())
                }
                .buttonStyle(ShelfPressButtonStyle(pressedScale: 0.94))
                .help(coordinator.isPinned ? "Unpin Shelf" : "Pin Shelf")
                .padding(.trailing, 15)

                Button(action: { coordinator.dismiss(clearItems: false) }) {
                    Image("shelf_close")
                        .resizable()
                        .scaledToFit()
                        .frame(width: 21, height: 21)
                        .frame(width: 24, height: 24)
                        .contentShape(Rectangle())
                }
                .buttonStyle(ShelfPressButtonStyle(pressedScale: 0.94))
                .help("Close Shelf")
                .padding(.trailing, 11)
            }
        }
    }

    private var headerTitle: String {
        if coordinator.stagedItems.isEmpty {
            return "Shelf"
        }
        return "Shelf · \(coordinator.stagedItems.count)"
    }

    // MARK: - Main File Drop Zone (276 × 156 pt)

    private var dropZone: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(coordinator.isDropTargeted ? highlightStrokeColor.opacity(0.10) : Color.clear)

            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(style: StrokeStyle(lineWidth: 1.5, dash: [6, 5]))
                .foregroundStyle(
                    coordinator.isDropTargeted
                        ? AnyShapeStyle(highlightStrokeColor)
                        : AnyShapeStyle(.secondary.opacity(0.4))
                )

            VStack(spacing: 0) {
                if coordinator.isReceivingPromises && coordinator.stagedItems.isEmpty {
                    Spacer()
                    HStack(spacing: 8) {
                        ProgressView()
                            .controlSize(.small)
                        Text("Preparing files…")
                            .font(.custom("SF Pro Display", size: 12).weight(.medium))
                            .foregroundColor(headerTint)
                    }
                    .transition(.opacity)
                    Spacer()
                } else if hasStagedItems {
                    stagedItemsList
                        .transition(
                            reduceMotion
                                ? .opacity
                                : .opacity.combined(with: .scale(scale: 0.97, anchor: .top))
                        )
                } else {
                    Spacer()
                }
            }
            .animation(
                ShelfMotion.easeOut(
                    duration: hasStagedItems
                        ? ShelfMotion.itemTransitionDuration
                        : ShelfMotion.controlsExitDuration
                ),
                value: hasStagedItems
            )
            .animation(ShelfMotion.easeOut(duration: ShelfMotion.itemTransitionDuration), value: coordinator.isReceivingPromises)
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
        .scaleEffect(coordinator.isDropTargeted && !reduceMotion ? 1.012 : 1.0)
        .animation(ShelfMotion.easeOut(duration: ShelfMotion.dropTargetDuration), value: coordinator.isDropTargeted)
    }

    private var stagedItemsList: some View {
        ScrollView(.vertical, showsIndicators: false) {
            VStack(spacing: 6) {
                ForEach(coordinator.stagedItems) { item in
                    stagedItemRow(item)
                        .transition(
                            reduceMotion
                                ? .opacity
                                : .opacity.combined(with: .scale(scale: 0.97))
                        )
                }
                if coordinator.isReceivingPromises {
                    HStack(spacing: 6) {
                        ProgressView()
                            .controlSize(.small)
                        Text("Adding promised files…")
                            .font(.custom("SF Pro Display", size: 11).weight(.medium))
                            .foregroundColor(headerTint)
                    }
                    .padding(.vertical, 4)
                    .transition(.opacity)
                }
            }
            .padding(8)
            .animation(
                reduceMotion ? ShelfMotion.easeOut(duration: 0.14) : ShelfMotion.layoutSettle,
                value: coordinator.stagedItems.map(\.id)
            )
        }
    }

    private func stagedItemRow(_ item: SharingShelfItem) -> some View {
        HStack(spacing: 8) {
            Image(nsImage: item.icon)
                .resizable()
                .scaledToFit()
                .frame(width: 22, height: 22)

            VStack(alignment: .leading, spacing: 1) {
                Text(item.name)
                    .font(.custom("SF Pro Display", size: 12).weight(.medium))
                    .foregroundColor(.white.opacity(0.92))
                    .lineLimit(1)
                    .truncationMode(.middle)

                Text(item.formattedSubtitle)
                    .font(.custom("SF Pro Display", size: 10).weight(.regular))
                    .foregroundColor(headerTint)
                    .lineLimit(1)
            }

            Spacer(minLength: 4)

            Button(action: { coordinator.removeItem(item.id) }) {
                Image("shelf_close")
                    .resizable()
                    .scaledToFit()
                    .frame(width: 14, height: 14)
                    .opacity(0.85)
                    .frame(width: 20, height: 20)
                    .contentShape(Rectangle())
            }
            .buttonStyle(ShelfPressButtonStyle(pressedScale: 0.94))
            .help("Remove \(item.name)")
        }
        .padding(.horizontal, 8)
        .padding(.vertical, 5)
        .background(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(Color.white.opacity(0.08))
        )
    }

    // MARK: - Detached Bottom Action Controls (Figma 233:918 Trash + 233:935 Share)

    private var bottomControls: some View {
        HStack(spacing: 10) {
            Button(action: { coordinator.clearStagedItems() }) {
                Image("shelf_trash")
                    .renderingMode(.original)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 14, height: 17)
                    .frame(width: 30, height: 30)
                    .shelfGlassSurface(cornerRadius: 18)
                    .contentShape(Circle())
            }
            .buttonStyle(ShelfPressButtonStyle(pressedScale: 0.94))
            .help("Clear Shelf")

            Button(action: { coordinator.shareStagedItems() }) {
                Text("Share")
                    .font(.custom("SF Pro Display", size: 16).weight(.medium))
                    .foregroundColor(.black)
                    .frame(width: 62, height: 30)
                    .shelfGlassSurface(cornerRadius: 18)
                    .contentShape(Capsule())
            }
            .buttonStyle(ShelfPressButtonStyle(pressedScale: 0.96))
            .disabled(coordinator.isReceivingPromises)
            .opacity(coordinator.isReceivingPromises ? 0.45 : 1.0)
            .help("Send to paired Android device")
        }
    }
}

// MARK: - Motion Tokens & Press Feedback

private enum ShelfMotion {
    /// Strong UI ease-out matching cubic-bezier(0.23, 1, 0.32, 1)
    static func easeOut(duration: Double) -> Animation {
        .timingCurve(0.23, 1.0, 0.32, 1.0, duration: duration)
    }

    /// Critically damped Apple spring (no overshoot) for interruptible row reflow
    static let layoutSettle = Animation.spring(duration: 0.22, bounce: 0.0)

    static let shelfEnterDuration: Double = 0.20
    static let reducedMotionFadeDuration: Double = 0.16
    static let dropTargetDuration: Double = 0.15
    static let controlsEnterDuration: Double = 0.18
    static let controlsExitDuration: Double = 0.14
    static let itemTransitionDuration: Double = 0.18
    static let pinToggleDuration: Double = 0.14
    static let pressDownDuration: Double = 0.08
    static let pressReleaseDuration: Double = 0.14
}

private struct ShelfPressButtonStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    var pressedScale: CGFloat = 0.95

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? pressedScale : 1.0)
            .opacity(configuration.isPressed ? 0.82 : 1.0)
            .animation(
                ShelfMotion.easeOut(
                    duration: configuration.isPressed
                        ? ShelfMotion.pressDownDuration
                        : ShelfMotion.pressReleaseDuration
                ),
                value: configuration.isPressed
            )
    }
}

// MARK: - Shelf Glass Surface (Native macOS Liquid Glass + Classic HUD Fallback)

/// Classic AppKit `NSVisualEffectView` fallback used on macOS < 26 or when
/// Reduce Transparency is enabled. Configures `.hudWindow` + `.behindWindow`
/// and rounds the view's own layer with `.continuous` curve so the backdrop blur
/// never bleeds past the rounded corners.
private struct ShelfVisualEffectBackdrop: NSViewRepresentable {
    let cornerRadius: CGFloat

    func makeNSView(context: Context) -> NSVisualEffectView {
        let view = NSVisualEffectView()
        view.material = .hudWindow
        view.blendingMode = .behindWindow
        view.state = .active
        applyCornerMask(to: view)
        return view
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {
        applyCornerMask(to: nsView)
    }

    private func applyCornerMask(to view: NSVisualEffectView) {
        view.wantsLayer = true
        if view.layer?.cornerRadius != cornerRadius {
            view.layer?.cornerRadius = cornerRadius
        }
        view.layer?.cornerCurve = .continuous
        view.layer?.masksToBounds = true
    }
}

private struct ShelfGlassSurfaceModifier: ViewModifier {
    let cornerRadius: CGFloat

    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    func body(content: Content) -> some View {
        let shape = RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
        #if compiler(>=6.2)
        if #available(macOS 26.0, *), !reduceTransparency {
            content
                .background {
                    shape
                        .fill(Color.clear)
                        .glassEffect(.regular, in: shape)
                }
        } else {
            content
                .background(ShelfVisualEffectBackdrop(cornerRadius: cornerRadius))
                .clipShape(shape)
        }
        #else
        content
            .background(ShelfVisualEffectBackdrop(cornerRadius: cornerRadius))
            .clipShape(shape)
        #endif
    }
}

private extension View {
    func shelfGlassSurface(cornerRadius: CGFloat) -> some View {
        modifier(ShelfGlassSurfaceModifier(cornerRadius: cornerRadius))
    }
}
