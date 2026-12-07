import MiniTVCore
import SwiftUI

let programmeClock = Date.VerbatimFormatStyle(
    format: "\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits)",
    locale: .autoupdatingCurrent, timeZone: .autoupdatingCurrent, calendar: .autoupdatingCurrent)

enum PortraitPalette {
    static let page = Color(red: 13.0 / 255, green: 17.0 / 255, blue: 23.0 / 255)
    static let card = Color(red: 28.0 / 255, green: 34.0 / 255, blue: 43.0 / 255)
    static let dim = Color(red: 168.0 / 255, green: 176.0 / 255, blue: 186.0 / 255)
    static let secondary = Color(red: 140.0 / 255, green: 150.0 / 255, blue: 162.0 / 255)
    static let track = Color(red: 58.0 / 255, green: 65.0 / 255, blue: 75.0 / 255)
    static let groupSelection = Color(red: 24.0 / 255, green: 36.0 / 255, blue: 50.0 / 255)
    static let divider = Color.white.opacity(0.05)
    static let sheet = LinearGradient(
        colors: [Color(red: 26.0 / 255, green: 31.0 / 255, blue: 39.0 / 255),
                 Color(red: 18.0 / 255, green: 22.0 / 255, blue: 29.0 / 255)],
        startPoint: .top, endPoint: .bottom)
}

// Values shared by the horizontal overlays match the Android landscape resources.
enum LandscapePalette {
    static let text = Color(red: 244.0 / 255, green: 244.0 / 255, blue: 241.0 / 255)
    static let secondary = Color(red: 209.0 / 255, green: 209.0 / 255, blue: 202.0 / 255)
    static let shade = Color(red: 8.0 / 255, green: 10.0 / 255, blue: 11.0 / 255)
    static let handle = Color(red: 58.0 / 255, green: 66.0 / 255, blue: 76.0 / 255)

    static func side(_ edge: HorizontalEdge) -> LinearGradient {
        LinearGradient(stops: [.init(color: shade.opacity(0.40), location: 0),
                               .init(color: shade.opacity(0.33), location: 0.88),
                               .init(color: shade.opacity(0), location: 1)],
                       startPoint: edge == .leading ? .leading : .trailing,
                       endPoint: edge == .leading ? .trailing : .leading)
    }
}

struct PlaybackLoadingIndicator: View {
    let ringColor: Color
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var startedAt = Date.now

    var body: some View {
        ZStack {
            TimelineView(.animation(paused: reduceMotion)) { timeline in
                let elapsed = max(0, timeline.date.timeIntervalSince(startedAt))
                // The Android Material ring changes length every 1333 ms and rotates twice per 4444 ms.
                let phase = (elapsed / 1.333).truncatingRemainder(dividingBy: 1)
                let tail = reduceMotion ? 0 : 0.75 * trimProgress(phase * 2 - 1)
                let head = reduceMotion ? 0.75 : 0.75 * trimProgress(phase * 2)
                let rotation = reduceMotion ? -90 : -90 + phase * 90 + elapsed * 720 / 4.444
                Circle()
                    .trim(from: CGFloat(tail), to: CGFloat(head))
                    .stroke(ringColor, style: StrokeStyle(lineWidth: 3, lineCap: .square))
                    .frame(width: 27, height: 27)
                    .rotationEffect(.degrees(rotation))
            }
            Path { triangle in
                // The MiniTV launcher foreground has a 108-point viewport scaled here to 36.
                triangle.move(to: CGPoint(x: 43.0 / 3, y: 35.5 / 3))
                triangle.addLine(to: CGPoint(x: 43.0 / 3, y: 72.5 / 3))
                triangle.addLine(to: CGPoint(x: 25, y: 18))
                triangle.closeSubpath()
            }
            .fill(PlayerTheme.default.accent)
        }
        .frame(width: 36, height: 36)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("加载中")
        .allowsHitTesting(false)
    }

    // Invert the Material timing curve with control points (0.4, 0) and (0.2, 1).
    private func trimProgress(_ fraction: Double) -> Double {
        if fraction <= 0 { return 0 }
        if fraction >= 1 { return 1 }
        var lower = 0.0
        var upper = 1.0
        for _ in 0..<12 {
            let t = (lower + upper) / 2
            let inverse = 1 - t
            let x = 1.2 * inverse * inverse * t + 0.6 * inverse * t * t + t * t * t
            if x < fraction { lower = t } else { upper = t }
        }
        let t = (lower + upper) / 2
        return t * t * (3 - 2 * t)
    }
}

struct ChannelLogoView: View {
    let channel: Channel
    let width: CGFloat

    var body: some View {
        Group {
            if let url = channel.logo {
                ChannelLogoImage(url: url) { fallback }
            } else {
                fallback
            }
        }
        .frame(width: width, height: (width * 38 / 64).rounded())
        .accessibilityHidden(true)
    }

    private var fallback: some View {
        Text(String(channel.name.prefix(2)))
            .font(.system(size: 13, weight: .bold))
            .foregroundStyle(.tint)
    }
}

struct LandscapePanelHandle: View {
    let label: String
    var title: String? = nil
    var horizontal = false
    let close: () -> Void

    var body: some View {
        Button(action: close) {
            VStack(spacing: 2) {
                Capsule()
                    .fill(horizontal ? Color(white: 0.29) : LandscapePalette.handle)
                    .frame(width: horizontal ? 32 : 38, height: 4)
                if let title {
                    Text(title)
                        .font(.system(size: 18, weight: .bold))
                        .foregroundStyle(LandscapePalette.text)
                }
                Spacer(minLength: 0)
            }
            .frame(width: 96, height: 44)
            .padding(.top, horizontal ? 4 : 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(title.map { "\($0)，\(label)" } ?? label)
        .simultaneousGesture(DragGesture(minimumDistance: 16).onEnded { gesture in
            let offset = gesture.translation
            if offset.height >= 24 && offset.height > abs(offset.width) * 1.5 { close() }
        }, including: horizontal ? .none : .all)
    }
}

struct PortraitSheet<Content: View>: View {
    let label: String
    let close: () -> Void
    @ViewBuilder let content: () -> Content
    @GestureState(resetTransaction: Transaction(animation: .easeOut(duration: 0.18)))
    private var dragDistance: CGFloat = 0

    var body: some View {
        content()
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .background {
                PortraitPalette.sheet.opacity(0.4).ignoresSafeArea(edges: .bottom)
            }
            .overlay(alignment: .top) {
                Button(action: close) {
                    Capsule()
                        .fill(PortraitPalette.track)
                        .frame(width: 38, height: 4)
                        .padding(.top, 10)
                        .frame(width: 96, height: 44, alignment: .top)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(label)
                .simultaneousGesture(dismissDrag)
            }
            .offset(y: dragDistance)
            .accessibilityAction(.escape, close)
    }

    private var dismissDrag: some Gesture {
        DragGesture(minimumDistance: 8, coordinateSpace: .global)
            .updating($dragDistance) { drag, distance, _ in
                let movement = drag.translation
                distance = movement.height > abs(movement.width) ? movement.height : 0
            }
            .onEnded { drag in
                let movement = drag.translation
                guard movement.height > abs(movement.width) else { return }
                if movement.height >= 60 || drag.predictedEndTranslation.height >= 85 { close() }
            }
    }
}
