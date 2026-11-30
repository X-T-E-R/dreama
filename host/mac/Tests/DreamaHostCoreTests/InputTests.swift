import CoreGraphics
import XCTest
@testable import DreamaHostCore

final class KeyMapTests: XCTestCase {
    func code(_ vk: UInt16) -> CGKeyCode? { KeyMap.macKey(forWindowsVK: vk)?.code }

    func testLettersAndDigitsUseANSIPositions() {
        XCTAssertEqual(code(0x41), 0x00) // A
        XCTAssertEqual(code(0x53), 0x01) // S
        XCTAssertEqual(code(0x5A), 0x06) // Z
        XCTAssertEqual(code(0x51), 0x0C) // Q
        XCTAssertEqual(code(0x30), 0x1D) // 0
        XCTAssertEqual(code(0x31), 0x12) // 1
        XCTAssertEqual(code(0x39), 0x19) // 9
        for vk in UInt16(0x41)...0x5A { XCTAssertNotNil(code(vk), "letter \(vk)") }
        for vk in UInt16(0x30)...0x39 { XCTAssertNotNil(code(vk), "digit \(vk)") }
        // all distinct
        let letterCodes = Set((UInt16(0x41)...0x5A).compactMap(code))
        XCTAssertEqual(letterCodes.count, 26)
    }

    func testFunctionKeysCarryFnFlag() {
        XCTAssertEqual(code(0x70), 0x7A) // F1
        XCTAssertEqual(code(0x7B), 0x6F) // F12
        for vk in UInt16(0x70)...0x7B {
            XCTAssertTrue(KeyMap.macKey(forWindowsVK: vk)!.flags.contains(.maskSecondaryFn), "F\(vk - 0x6F)")
        }
    }

    func testArrowsAndNavigation() {
        XCTAssertEqual(code(0x25), 0x7B) // left
        XCTAssertEqual(code(0x26), 0x7E) // up
        XCTAssertEqual(code(0x27), 0x7C) // right
        XCTAssertEqual(code(0x28), 0x7D) // down
        XCTAssertTrue(KeyMap.macKey(forWindowsVK: 0x25)!.flags.contains([.maskSecondaryFn, .maskNumericPad]))
        XCTAssertEqual(code(0x24), 0x73) // home
        XCTAssertEqual(code(0x23), 0x77) // end
        XCTAssertEqual(code(0x21), 0x74) // page up
        XCTAssertEqual(code(0x22), 0x79) // page down
        XCTAssertEqual(code(0x2E), 0x75) // delete (forward)
    }

    func testEditingKeys() {
        XCTAssertEqual(code(0x08), 0x33) // backspace → delete
        XCTAssertEqual(code(0x09), 0x30) // tab
        XCTAssertEqual(code(0x0D), 0x24) // return
        XCTAssertEqual(code(0x1B), 0x35) // escape
        XCTAssertEqual(code(0x20), 0x31) // space
    }

    func testUSPunctuation() {
        XCTAssertEqual(code(0xBA), 0x29) // ;
        XCTAssertEqual(code(0xBB), 0x18) // =
        XCTAssertEqual(code(0xBC), 0x2B) // ,
        XCTAssertEqual(code(0xBD), 0x1B) // -
        XCTAssertEqual(code(0xBE), 0x2F) // .
        XCTAssertEqual(code(0xBF), 0x2C) // /
        XCTAssertEqual(code(0xC0), 0x32) // `
        XCTAssertEqual(code(0xDB), 0x21) // [
        XCTAssertEqual(code(0xDC), 0x2A) // backslash
        XCTAssertEqual(code(0xDD), 0x1E) // ]
        XCTAssertEqual(code(0xDE), 0x27) // '
    }

    func testModifierKeys() {
        XCTAssertEqual(KeyMap.macKey(forWindowsVK: 0x10)?.modifier, .shift)
        XCTAssertEqual(KeyMap.macKey(forWindowsVK: 0x11)?.modifier, .control)
        XCTAssertEqual(KeyMap.macKey(forWindowsVK: 0x12)?.modifier, .option)   // Alt → Option
        XCTAssertEqual(KeyMap.macKey(forWindowsVK: 0x5B)?.modifier, .command)  // Win → Command
        XCTAssertEqual(code(0x5B), 0x37)
        XCTAssertEqual(code(0x12), 0x3A)
    }

    func testUnknownKeysAreDropped() {
        XCTAssertNil(KeyMap.macKey(forWindowsVK: 0x00))
        XCTAssertNil(KeyMap.macKey(forWindowsVK: 0xFF))
        XCTAssertNil(KeyMap.macKey(forWindowsVK: 0xE5)) // IME process key
    }

    func testModifierFlags() {
        let all: InputModifiers = [.control, .shift, .option, .command]
        XCTAssertEqual(all.cgFlags, [.maskControl, .maskShift, .maskAlternate, .maskCommand])
        XCTAssertEqual(InputModifiers(rawValue: 0xff).rawValue, 0x0f)
    }
}

final class PointerMathTests: XCTestCase {
    let display = CGRect(x: 0, y: 0, width: 1512, height: 982)

    func testAbsoluteMapping() {
        XCTAssertEqual(PointerMapper.point(x: 0, y: 0, in: display), CGPoint(x: 0, y: 0))
        XCTAssertEqual(PointerMapper.point(x: 65535, y: 65535, in: display), CGPoint(x: 1511, y: 981))
        XCTAssertEqual(PointerMapper.point(x: 32768, y: 32768, in: display), CGPoint(x: 756, y: 491))
    }

    func testAbsoluteMappingOnSecondaryDisplay() {
        // a display left of and above the main one (negative global coordinates)
        let secondary = CGRect(x: -2560, y: -1440, width: 2560, height: 1440)
        XCTAssertEqual(PointerMapper.point(x: 0, y: 0, in: secondary), CGPoint(x: -2560, y: -1440))
        XCTAssertEqual(PointerMapper.point(x: 65535, y: 65535, in: secondary), CGPoint(x: -1, y: -1))
    }

    func testClamp() {
        XCTAssertEqual(PointerMapper.clamp(CGPoint(x: -10, y: 5000), to: display), CGPoint(x: 0, y: 981))
    }

    func testScrollWholeNotchesUseLines() {
        var s = ScrollConverter()
        XCTAssertEqual(s.convert(dx: 0, dy: 120), .init(units: .line, vertical: 1, horizontal: 0))
        XCTAssertEqual(s.convert(dx: 0, dy: -240), .init(units: .line, vertical: -2, horizontal: 0))
        // dx > 0 = right; CGEvent wheel 2 positive = left
        XCTAssertEqual(s.convert(dx: 120, dy: 0), .init(units: .line, vertical: 0, horizontal: -1))
        XCTAssertNil(s.convert(dx: 0, dy: 0))
    }

    func testScrollFractionsUsePixelsWithRemainder() {
        var s = ScrollConverter(pixelsPerNotch: 40)
        // 30/120 of a notch = 10 px
        XCTAssertEqual(s.convert(dx: 0, dy: 30), .init(units: .pixel, vertical: 10, horizontal: 0))
        // 4/120 × 40 = 1.33 px: 1 now, remainder carried
        XCTAssertEqual(s.convert(dx: 0, dy: 4), .init(units: .pixel, vertical: 1, horizontal: 0))
        XCTAssertEqual(s.convert(dx: 0, dy: 4), .init(units: .pixel, vertical: 1, horizontal: 0))
        XCTAssertTrue((1...2).contains(s.convert(dx: 0, dy: 4)?.vertical ?? 0)) // 1.33 + carried 0.67 (float)
        // tiny amount below a pixel: nothing yet
        var t = ScrollConverter(pixelsPerNotch: 40)
        XCTAssertNil(t.convert(dx: 0, dy: 1))
        // the sum over many small steps equals the total
        var u = ScrollConverter(pixelsPerNotch: 40)
        var total: Int32 = 0
        for _ in 0..<120 { total += u.convert(dx: 0, dy: 1)?.vertical ?? 0 }
        XCTAssertEqual(total, 40)
    }

    func testClickCounter() {
        var c = ClickCounter(intervalNs: 500_000_000, radius: 4)
        let p = CGPoint(x: 100, y: 100)
        XCTAssertEqual(c.down(button: 0, at: 1_000_000_000, point: p), 1)
        XCTAssertEqual(c.down(button: 0, at: 1_300_000_000, point: p), 2)
        XCTAssertEqual(c.down(button: 0, at: 1_600_000_000, point: CGPoint(x: 102, y: 99)), 3)
        XCTAssertEqual(c.current(button: 0), 3)
        XCTAssertEqual(c.down(button: 0, at: 2_500_000_000, point: p), 1) // too late
        XCTAssertEqual(c.down(button: 0, at: 2_600_000_000, point: CGPoint(x: 120, y: 100)), 1) // moved
        XCTAssertEqual(c.down(button: 1, at: 2_700_000_000, point: CGPoint(x: 120, y: 100)), 1) // other button
    }
}

final class CGEventInjectorTests: XCTestCase {
    final class Recorder {
        var events: [CGEvent] = []
        var types: [CGEventType] { events.map(\.type) }
    }

    func makeInjector(trusted: Bool = true) -> (CGEventInjector, Recorder) {
        let recorder = Recorder()
        var now: UInt64 = 1_000_000_000
        let injector = CGEventInjector(displayID: 1, post: { recorder.events.append($0) }, isTrusted: { trusted },
                                       bounds: { _ in CGRect(x: 0, y: 0, width: 1920, height: 1080) },
                                       clock: { now += 10_000_000; return now })
        return (injector, recorder)
    }

    func testAbsoluteMoveAndDrag() {
        let (inj, rec) = makeInjector()
        inj.handle(.pointerMove(x: 0, y: 0))
        inj.handle(.button(0, down: true))
        inj.handle(.pointerMove(x: 32768, y: 32768))
        inj.handle(.button(0, down: false))
        inj.handle(.pointerMove(x: 65535, y: 65535))
        XCTAssertEqual(rec.types, [.mouseMoved, .leftMouseDown, .leftMouseDragged, .leftMouseUp, .mouseMoved])
        XCTAssertEqual(rec.events[2].location, CGPoint(x: 960, y: 540))
        XCTAssertEqual(rec.events[2].getIntegerValueField(.mouseEventDeltaX), 960)
        XCTAssertEqual(rec.events[3].location, CGPoint(x: 960, y: 540))
        XCTAssertEqual(rec.events[4].location, CGPoint(x: 1919, y: 1079))
    }

    func testRelativeMoveIsClampedAndCarriesDelta() {
        let (inj, rec) = makeInjector()
        inj.handle(.pointerMove(x: 0, y: 0))
        inj.handle(.pointerMoveRel(dx: -5, dy: 7))
        XCTAssertEqual(rec.events.last?.location, CGPoint(x: 0, y: 7))
        XCTAssertEqual(rec.events.last?.getIntegerValueField(.mouseEventDeltaX), -5)
        XCTAssertEqual(rec.events.last?.getIntegerValueField(.mouseEventDeltaY), 7)
    }

    func testRightAndMiddleButtons() {
        let (inj, rec) = makeInjector()
        inj.handle(.pointerMove(x: 100, y: 100))
        inj.handle(.button(1, down: true))
        inj.handle(.pointerMoveRel(dx: 3, dy: 0))
        inj.handle(.button(1, down: false))
        inj.handle(.button(2, down: true))
        inj.handle(.button(2, down: false))
        inj.handle(.button(7, down: true)) // unknown button: dropped
        XCTAssertEqual(rec.types, [.mouseMoved, .rightMouseDown, .rightMouseDragged, .rightMouseUp,
                                   .otherMouseDown, .otherMouseUp])
        XCTAssertEqual(rec.events[4].getIntegerValueField(.mouseEventButtonNumber), 2)
    }

    func testDoubleClickState() {
        let (inj, rec) = makeInjector()
        inj.handle(.pointerMove(x: 100, y: 100))
        for down in [true, false, true, false] { inj.handle(.button(0, down: down)) }
        let states = rec.events.dropFirst().map { $0.getIntegerValueField(.mouseEventClickState) }
        XCTAssertEqual(states, [1, 1, 2, 2])
    }

    func testKeysWithModifiers() {
        let (inj, rec) = makeInjector()
        inj.handle(.key(vk: 0x43, down: true, modifiers: [.command])) // Cmd+C
        inj.handle(.key(vk: 0x43, down: false, modifiers: [.command]))
        XCTAssertEqual(rec.types, [.keyDown, .keyUp])
        XCTAssertEqual(rec.events[0].getIntegerValueField(.keyboardEventKeycode), 0x08)
        XCTAssertTrue(rec.events[0].flags.contains(.maskCommand))
        inj.handle(.key(vk: 0xFF, down: true, modifiers: [])) // unknown → dropped
        XCTAssertEqual(rec.events.count, 2)
    }

    func testModifierKeysAndModifiersMessage() {
        let (inj, rec) = makeInjector()
        inj.handle(.key(vk: 0x10, down: true, modifiers: [])) // shift down
        inj.handle(.key(vk: 0x41, down: true, modifiers: []))
        XCTAssertEqual(rec.types, [.flagsChanged, .keyDown])
        XCTAssertTrue(rec.events[0].flags.contains(.maskShift))
        XCTAssertTrue(rec.events[1].flags.contains(.maskShift))
        inj.handle(.key(vk: 0x10, down: false, modifiers: []))
        XCTAssertFalse(rec.events.last!.flags.contains(.maskShift))

        rec.events.removeAll()
        inj.handle(.modifiers([.control, .option]))
        XCTAssertEqual(rec.types, [.flagsChanged, .flagsChanged])
        XCTAssertTrue(rec.events[1].flags.contains([.maskControl, .maskAlternate]))
        inj.handle(.modifiers([]))
        XCTAssertEqual(rec.events.count, 4)
        XCTAssertTrue(rec.events[3].flags.isDisjoint(with: [.maskControl, .maskAlternate, .maskShift, .maskCommand]))
    }

    func testTextIsSentInChunksWithoutFlags() {
        let (inj, rec) = makeInjector()
        inj.handle(.modifiers([.command]))
        rec.events.removeAll()
        let text = String(repeating: "中", count: 25)
        inj.handle(.text(text))
        XCTAssertEqual(rec.types, [.keyDown, .keyUp, .keyDown, .keyUp])
        XCTAssertTrue(rec.events.allSatisfy { $0.flags.isDisjoint(with: .maskCommand) })
        var length = 0
        var buffer = [UniChar](repeating: 0, count: 32)
        rec.events[0].keyboardGetUnicodeString(maxStringLength: 32, actualStringLength: &length, unicodeString: &buffer)
        XCTAssertEqual(length, 20)
    }

    func testChunksNeverSplitSurrogatePairs() {
        let text = String(repeating: "a", count: 19) + "😀" + "b"
        let chunks = CGEventInjector.chunks(text, limit: 20)
        XCTAssertEqual(chunks.map(\.count), [19, 3])
        XCTAssertEqual(String(utf16CodeUnits: chunks.flatMap { $0 }, count: chunks.flatMap { $0 }.count), text)
    }

    func testReleaseAllLiftsEverything() {
        let (inj, rec) = makeInjector()
        inj.handle(.pointerMove(x: 10, y: 10))
        inj.handle(.button(0, down: true))
        inj.handle(.key(vk: 0x41, down: true, modifiers: []))
        inj.handle(.key(vk: 0x11, down: true, modifiers: [])) // ctrl held
        inj.handle(.modifiers([.command]))
        rec.events.removeAll()
        inj.releaseAll()
        XCTAssertTrue(rec.types.contains(.leftMouseUp))
        XCTAssertTrue(rec.types.contains(.keyUp))
        XCTAssertTrue(rec.types.contains(.flagsChanged))
        XCTAssertTrue(rec.events.last!.flags.isDisjoint(with: [.maskControl, .maskCommand]))
        // nothing left to release
        rec.events.removeAll()
        inj.releaseAll()
        XCTAssertTrue(rec.events.isEmpty)
        // a move after release is a plain move, not a drag
        inj.handle(.pointerMoveRel(dx: 1, dy: 1))
        XCTAssertEqual(rec.types, [.mouseMoved])
    }

    func testUntrustedInputIsDropped() {
        let (inj, rec) = makeInjector(trusted: false)
        inj.handle(.pointerMove(x: 10, y: 10))
        inj.handle(.key(vk: 0x41, down: true, modifiers: []))
        XCTAssertTrue(rec.events.isEmpty)
        XCTAssertEqual(inj.droppedUntrusted, 2)
    }

    func testScrollEvent() {
        let (inj, rec) = makeInjector()
        inj.handle(.scroll(dx: 0, dy: 120))
        XCTAssertEqual(rec.types, [.scrollWheel])
        XCTAssertEqual(rec.events[0].getIntegerValueField(.scrollWheelEventDeltaAxis1), 1)
        XCTAssertEqual(rec.events[0].getIntegerValueField(.scrollWheelEventIsContinuous), 0)
    }
}
