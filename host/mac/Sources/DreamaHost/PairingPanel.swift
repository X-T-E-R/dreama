import AppKit
import DreamaHostCore

/// The pairing window on screen. Two states:
/// - waiting: pairing is open (「配对新头显…」) and no headset has asked yet; shows the time left and
///   a 停止配对 button;
/// - prompt: a headset asked; shows its name and the PIN, large, with a 拒绝 button.
/// This window is the only place the PIN ever appears (never in logs or the menu).
final class PairingPanel: NSObject, NSWindowDelegate {
    private enum Content: Equatable {
        case waiting
        case prompt(HostService.PairingPrompt)
    }

    private var panel: NSPanel?
    private var content: Content?
    private var waitingLabel: NSTextField?
    /// A prompt the user closed with the window button: not shown again (the per-second refresh
    /// would bring it back).
    private var dismissedPrompt: HostService.PairingPrompt?
    var shownPrompt: HostService.PairingPrompt? {
        if case let .prompt(p) = content { return p }
        return nil
    }
    var onReject: (() -> Void)?
    /// 停止配对, or the waiting window closed by the user.
    var onStop: (() -> Void)?

    /// "123456" → "123 456".
    static func spaced(_ pin: String) -> String {
        guard pin.count == 6 else { return pin }
        return "\(pin.prefix(3)) \(pin.suffix(3))"
    }

    /// "正在等待头显配对（还剩 1:42）".
    static func waitingText(_ window: HostService.PairingWindow, now: Date = Date()) -> String {
        guard let closesAt = window.closesAt else { return L10n.text(.statusPairingOpenNoDeadline) }
        return L10n.format(.statusPairingOpen, HostService.timeLeft(until: closesAt, now: now))
    }

    /// Shows or updates the waiting state (called every second for the countdown).
    func showWaiting(_ window: HostService.PairingWindow) {
        if content == .waiting, panel != nil {
            waitingLabel?.stringValue = Self.waitingText(window)
            return
        }
        close()
        content = .waiting

        let title = NSTextField(labelWithString: Self.waitingText(window))
        title.font = .monospacedDigitSystemFont(ofSize: 17, weight: .semibold)
        title.alignment = .center
        waitingLabel = title

        let help = NSTextField(wrappingLabelWithString: L10n.text(.pairingWaitingHelp))
        help.alignment = .center
        help.textColor = .secondaryLabelColor
        help.preferredMaxLayoutWidth = 320

        let stop = NSButton(title: L10n.text(.pairingStop), target: self, action: #selector(stopTapped))
        stop.bezelStyle = .rounded
        stop.keyEquivalent = "\u{1b}"

        present([title, help, stop], height: 160)
    }

    func show(_ prompt: HostService.PairingPrompt) {
        if content == .prompt(prompt), panel != nil { return }
        if dismissedPrompt == prompt { return }
        close()
        content = .prompt(prompt)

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

        present([title, pin, help, reject], height: 240)
    }

    private func present(_ views: [NSView], height: CGFloat) {
        let stack = NSStackView(views: views)
        stack.orientation = .vertical
        stack.alignment = .centerX
        stack.spacing = 14
        stack.edgeInsets = NSEdgeInsets(top: 24, left: 28, bottom: 20, right: 28)

        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 380, height: height),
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
        content = nil
        waitingLabel = nil
        guard let panel else { return }
        self.panel = nil
        panel.delegate = nil
        panel.close()
    }

    @objc private func rejectTapped() {
        close()
        onReject?()
    }

    @objc private func stopTapped() {
        close()
        onStop?()
    }

    // Closing the prompt is not a rejection: the request simply runs into its timeout. Closing the
    // waiting window stops pairing (otherwise the next refresh would bring it back).
    func windowWillClose(_ notification: Notification) {
        let wasWaiting = content == .waiting
        if case let .prompt(p) = content { dismissedPrompt = p }
        panel = nil
        content = nil
        waitingLabel = nil
        if wasWaiting { onStop?() }
    }
}
