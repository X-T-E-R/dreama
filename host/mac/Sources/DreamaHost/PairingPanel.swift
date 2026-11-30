import AppKit
import DreamaHostCore

/// The pairing prompt: the requesting headset's name and the PIN, large, with a 拒绝 button.
/// This window is the only place the PIN ever appears (never in logs or the menu).
final class PairingPanel: NSObject, NSWindowDelegate {
    private var panel: NSPanel?
    private(set) var shownPrompt: HostService.PairingPrompt?
    var onReject: (() -> Void)?

    /// "123456" → "123 456".
    static func spaced(_ pin: String) -> String {
        guard pin.count == 6 else { return pin }
        return "\(pin.prefix(3)) \(pin.suffix(3))"
    }

    func show(_ prompt: HostService.PairingPrompt) {
        if shownPrompt == prompt, panel != nil { return }
        close()
        shownPrompt = prompt

        let title = NSTextField(labelWithString: L10n.format(.pairingTitle, prompt.deviceName))
        title.font = .systemFont(ofSize: 17, weight: .semibold)
        title.alignment = .center

        let pin = NSTextField(labelWithString: Self.spaced(prompt.pin))
        pin.font = .monospacedDigitSystemFont(ofSize: 56, weight: .bold)
        pin.alignment = .center
        pin.isSelectable = false
        pin.setAccessibilityLabel(L10n.format(.pairingPrompt, prompt.deviceName, Self.spaced(prompt.pin)))

        let help = NSTextField(wrappingLabelWithString: L10n.text(.pairingHelp))
        help.alignment = .center
        help.textColor = .secondaryLabelColor
        help.preferredMaxLayoutWidth = 320

        let reject = NSButton(title: L10n.text(.pairingReject), target: self, action: #selector(rejectTapped))
        reject.bezelStyle = .rounded
        reject.keyEquivalent = "\u{1b}"

        let stack = NSStackView(views: [title, pin, help, reject])
        stack.orientation = .vertical
        stack.alignment = .centerX
        stack.spacing = 14
        stack.edgeInsets = NSEdgeInsets(top: 24, left: 28, bottom: 20, right: 28)

        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 380, height: 240),
                            styleMask: [.titled, .closable], backing: .buffered, defer: false)
        panel.title = L10n.text(.appName)
        panel.contentView = stack
        panel.level = .floating
        panel.isReleasedWhenClosed = false
        panel.hidesOnDeactivate = false
        panel.delegate = self
        panel.center()
        self.panel = panel
        NSApp.activate(ignoringOtherApps: true)
        panel.makeKeyAndOrderFront(nil)
    }

    func close() {
        shownPrompt = nil
        guard let panel else { return }
        self.panel = nil
        panel.delegate = nil
        panel.close()
    }

    @objc private func rejectTapped() {
        close()
        onReject?()
    }

    // Closing the window is not a rejection: the request simply runs into its timeout.
    func windowWillClose(_ notification: Notification) {
        panel = nil
    }
}
