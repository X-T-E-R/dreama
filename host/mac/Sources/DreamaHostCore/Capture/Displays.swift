import CoreGraphics

/// An online display, as CoreGraphics reports it (no Screen Recording permission needed).
public struct DisplayInfo: Equatable, Sendable {
    public let id: CGDirectDisplayID
    public let pixelWidth: Int
    public let pixelHeight: Int
    public let isMain: Bool
}

public enum DisplayCatalog {
    public static func online() -> [DisplayInfo] {
        var count: UInt32 = 0
        guard CGGetOnlineDisplayList(0, nil, &count) == .success, count > 0 else { return [] }
        var ids = [CGDirectDisplayID](repeating: 0, count: Int(count))
        guard CGGetOnlineDisplayList(count, &ids, &count) == .success else { return [] }
        let main = CGMainDisplayID()
        return ids.prefix(Int(count)).map { id in
            let size = pixelSize(of: id)
            return DisplayInfo(id: id, pixelWidth: size.width, pixelHeight: size.height, isMain: id == main)
        }
    }

    public static func info(for id: CGDirectDisplayID) -> DisplayInfo? {
        online().first { $0.id == id }
    }

    /// Native pixel size of the display's current mode.
    public static func pixelSize(of id: CGDirectDisplayID) -> (width: Int, height: Int) {
        if let mode = CGDisplayCopyDisplayMode(id) {
            return (mode.pixelWidth, mode.pixelHeight)
        }
        return (Int(CGDisplayPixelsWide(id)), Int(CGDisplayPixelsHigh(id)))
    }

    /// The display's rectangle in the global point coordinate space CGEvent uses (top-left origin).
    public static func bounds(of id: CGDirectDisplayID) -> CGRect { CGDisplayBounds(id) }

    /// The display to capture: `requested` if it is online, otherwise the main display.
    public static func resolve(_ requested: CGDirectDisplayID?) -> CGDirectDisplayID {
        if let requested, requested != 0, online().contains(where: { $0.id == requested }) { return requested }
        return CGMainDisplayID()
    }
}

/// Screen Recording permission.
///
/// `preflight()` never shows UI. `request()` may show the system dialog and must only be called
/// from the menu-bar app, on an explicit user action or the app bundle's first launch; never from
/// tests, headless mode or command-line tools.
public enum ScreenCapturePermission {
    public static func preflight() -> Bool { CGPreflightScreenCaptureAccess() }

    @discardableResult
    public static func request() -> Bool { CGRequestScreenCaptureAccess() }

    public static let settingsURLString =
        "x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture"
}
