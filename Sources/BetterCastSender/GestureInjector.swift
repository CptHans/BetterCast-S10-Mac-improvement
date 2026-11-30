import CoreGraphics
import Foundation

/// Phase of a native trackpad gesture, as carried by `InputEvent.phase` and as macOS
/// expects it in the IOHIDEvent phase field (a bitfield: began 1, changed 2, ended 4,
/// cancelled 8).
enum GesturePhase: Int {
    case began = 1
    case changed = 2
    case ended = 4
    case cancelled = 8
}

/// Turns a receiver's magnify/rotate gesture stream into the native CGEvent type 29
/// gesture events macOS delivers to apps (NSEvent magnify / rotate).
///
/// Ported from CMST CC's `TrackpadInjector.magnify(delta:phase:)` and
/// `rotate(degrees:phase:)` (`/Users/captainhans/Projects/CMST CC/mac/CMSTCC/Sources/TrackpadInjector.swift`),
/// field for field, so both products produce identical gestures. Unlike CMST CC's dock
/// swipe these two need no private frameworks: plain CGEvent with private fields 55,
/// 110, 113, 114 and 132 is enough.
///
/// Everything here is stateless and safe to call from InputHandler's serial queue.
enum GestureInjector {
    /// Magnify: CGEvent type 29 with gesture kind 8 (zoom), magnitude in field 113.
    /// `delta` is the magnification step as a scale change (0.02 = +2 %).
    static func magnify(delta: Double, phase: GesturePhase) {
        guard let event = CGEvent(source: nil) else { return }
        event.type = CGEventType(rawValue: 29)!
        event.setIntegerValueField(CGEventField(rawValue: 110)!, value: 8)
        event.setIntegerValueField(CGEventField(rawValue: 132)!, value: Int64(ioHIDPhaseValue(phase)))
        event.setDoubleValueField(CGEventField(rawValue: 113)!, value: delta)
        event.post(tap: .cghidEventTap)
    }

    /// Rotate: CGEvent type 29 with gesture kind 5 (rotation), angle in field 114.
    /// `degrees` follows macOS: counter-clockwise positive.
    static func rotate(degrees: Double, phase: GesturePhase) {
        guard let event = CGEvent(source: nil) else { return }
        event.type = CGEventType(rawValue: 29)!
        event.setIntegerValueField(CGEventField(rawValue: 55)!, value: 29)
        event.setIntegerValueField(CGEventField(rawValue: 110)!, value: 5)
        event.setDoubleValueField(CGEventField(rawValue: 114)!, value: degrees)
        event.setIntegerValueField(CGEventField(rawValue: 132)!, value: Int64(ioHIDPhaseValue(phase)))
        event.post(tap: .cghidEventTap)
    }

    private static func ioHIDPhaseValue(_ phase: GesturePhase) -> UInt16 {
        UInt16(phase.rawValue)
    }
}
