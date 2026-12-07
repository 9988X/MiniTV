import MiniTVCore
import SwiftUI

// Values shared by the horizontal overlays match the Android landscape resources.
enum LandscapePalette {
    static let text = Color(red: 244.0 / 255, green: 244.0 / 255, blue: 241.0 / 255)
    static let secondary = Color(red: 209.0 / 255, green: 209.0 / 255, blue: 202.0 / 255)
    static let shade = Color(red: 8.0 / 255, green: 10.0 / 255, blue: 11.0 / 255)
    static let handle = Color(red: 58.0 / 255, green: 66.0 / 255, blue: 76.0 / 255)
    static let clock = Date.VerbatimFormatStyle(format: "\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits)",
                                                locale: .autoupdatingCurrent, timeZone: .autoupdatingCurrent, calendar: .autoupdatingCurrent)

    static func side(_ edge: HorizontalEdge) -> LinearGradient {
        LinearGradient(stops: [.init(color: shade.opacity(0.40), location: 0),
                               .init(color: shade.opacity(0.33), location: 0.88),
                               .init(color: shade.opacity(0), location: 1)],
                       startPoint: edge == .leading ? .leading : .trailing,
                       endPoint: edge == .leading ? .trailing : .leading)
    }
}

struct LandscapeChannelLogo: View {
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
