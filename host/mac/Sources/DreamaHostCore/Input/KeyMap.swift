import CoreGraphics

/// Windows virtual-key codes (what the headset keyboard produces) → macOS virtual key codes
/// (`kVK_*`, US ANSI layout positions). Keys without a Mac counterpart map to nil and are dropped.
public enum KeyMap {
    public struct MacKey: Equatable, Sendable {
        public let code: CGKeyCode
        /// Extra flags real hardware sets for this key (arrows, function-row and keypad keys).
        public let flags: CGEventFlags
        /// The key is itself a modifier (its down/up changes the held modifiers).
        public let modifier: InputModifiers?

        init(_ code: CGKeyCode, flags: CGEventFlags = [], modifier: InputModifiers? = nil) {
            self.code = code
            self.flags = flags
            self.modifier = modifier
        }
    }

    public static func macKey(forWindowsVK vk: UInt16) -> MacKey? { table[vk] }

    static let fn: CGEventFlags = .maskSecondaryFn
    static let arrow: CGEventFlags = [.maskSecondaryFn, .maskNumericPad]
    static let pad: CGEventFlags = .maskNumericPad

    static let table: [UInt16: MacKey] = {
        var t: [UInt16: MacKey] = [:]
        // letters A–Z (0x41–0x5A)
        let letters: [CGKeyCode] = [0x00, 0x0B, 0x08, 0x02, 0x0E, 0x03, 0x05, 0x04, 0x22, 0x26, 0x28, 0x25, 0x2E,
                                    0x2D, 0x1F, 0x23, 0x0C, 0x0F, 0x01, 0x11, 0x20, 0x09, 0x0D, 0x07, 0x10, 0x06]
        for (i, code) in letters.enumerated() { t[UInt16(0x41 + i)] = MacKey(code) }
        // digits 0–9 (0x30–0x39)
        let digits: [CGKeyCode] = [0x1D, 0x12, 0x13, 0x14, 0x15, 0x17, 0x16, 0x1A, 0x1C, 0x19]
        for (i, code) in digits.enumerated() { t[UInt16(0x30 + i)] = MacKey(code) }
        // F1–F20 (0x70–0x83)
        let functions: [CGKeyCode] = [0x7A, 0x78, 0x63, 0x76, 0x60, 0x61, 0x62, 0x64, 0x65, 0x6D, 0x67, 0x6F,
                                      0x69, 0x6B, 0x71, 0x6A, 0x40, 0x4F, 0x50, 0x5A]
        for (i, code) in functions.enumerated() { t[UInt16(0x70 + i)] = MacKey(code, flags: fn) }
        // keypad 0–9 (0x60–0x69)
        let keypad: [CGKeyCode] = [0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5B, 0x5C]
        for (i, code) in keypad.enumerated() { t[UInt16(0x60 + i)] = MacKey(code, flags: pad) }

        t[0x08] = MacKey(0x33)                  // VK_BACK → Delete (backspace)
        t[0x09] = MacKey(0x30)                  // VK_TAB
        t[0x0C] = MacKey(0x47, flags: pad)      // VK_CLEAR → keypad Clear
        t[0x0D] = MacKey(0x24)                  // VK_RETURN
        t[0x10] = MacKey(0x38, modifier: .shift)    // VK_SHIFT
        t[0x11] = MacKey(0x3B, modifier: .control)  // VK_CONTROL
        t[0x12] = MacKey(0x3A, modifier: .option)   // VK_MENU (Alt)
        t[0x14] = MacKey(0x39)                  // VK_CAPITAL → Caps Lock
        t[0x1B] = MacKey(0x35)                  // VK_ESCAPE
        t[0x20] = MacKey(0x31)                  // VK_SPACE
        t[0x21] = MacKey(0x74, flags: fn)       // VK_PRIOR → Page Up
        t[0x22] = MacKey(0x79, flags: fn)       // VK_NEXT → Page Down
        t[0x23] = MacKey(0x77, flags: fn)       // VK_END
        t[0x24] = MacKey(0x73, flags: fn)       // VK_HOME
        t[0x25] = MacKey(0x7B, flags: arrow)    // VK_LEFT
        t[0x26] = MacKey(0x7E, flags: arrow)    // VK_UP
        t[0x27] = MacKey(0x7C, flags: arrow)    // VK_RIGHT
        t[0x28] = MacKey(0x7D, flags: arrow)    // VK_DOWN
        t[0x2D] = MacKey(0x72, flags: fn)       // VK_INSERT → Help (the Mac key in that position)
        t[0x2E] = MacKey(0x75, flags: fn)       // VK_DELETE → Forward Delete
        t[0x5B] = MacKey(0x37, modifier: .command)  // VK_LWIN → Command
        t[0x5C] = MacKey(0x36, modifier: .command)  // VK_RWIN → right Command
        t[0x6A] = MacKey(0x43, flags: pad)      // VK_MULTIPLY
        t[0x6B] = MacKey(0x45, flags: pad)      // VK_ADD
        t[0x6D] = MacKey(0x4E, flags: pad)      // VK_SUBTRACT
        t[0x6E] = MacKey(0x41, flags: pad)      // VK_DECIMAL
        t[0x6F] = MacKey(0x4B, flags: pad)      // VK_DIVIDE
        t[0xA0] = MacKey(0x38, modifier: .shift)    // VK_LSHIFT
        t[0xA1] = MacKey(0x3C, modifier: .shift)    // VK_RSHIFT
        t[0xA2] = MacKey(0x3B, modifier: .control)  // VK_LCONTROL
        t[0xA3] = MacKey(0x3E, modifier: .control)  // VK_RCONTROL
        t[0xA4] = MacKey(0x3A, modifier: .option)   // VK_LMENU
        t[0xA5] = MacKey(0x3D, modifier: .option)   // VK_RMENU
        // US-layout punctuation
        t[0xBA] = MacKey(0x29)                  // VK_OEM_1 ;:
        t[0xBB] = MacKey(0x18)                  // VK_OEM_PLUS =+
        t[0xBC] = MacKey(0x2B)                  // VK_OEM_COMMA ,<
        t[0xBD] = MacKey(0x1B)                  // VK_OEM_MINUS -_
        t[0xBE] = MacKey(0x2F)                  // VK_OEM_PERIOD .>
        t[0xBF] = MacKey(0x2C)                  // VK_OEM_2 /?
        t[0xC0] = MacKey(0x32)                  // VK_OEM_3 `~
        t[0xDB] = MacKey(0x21)                  // VK_OEM_4 [{
        t[0xDC] = MacKey(0x2A)                  // VK_OEM_5 \|
        t[0xDD] = MacKey(0x1E)                  // VK_OEM_6 ]}
        t[0xDE] = MacKey(0x27)                  // VK_OEM_7 '"
        t[0xE2] = MacKey(0x0A)                  // VK_OEM_102 → ISO section key
        return t
    }()
}
