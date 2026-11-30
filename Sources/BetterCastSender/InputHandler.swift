import Foundation
import CoreGraphics
import Cocoa

class InputHandler {
    static let shared = InputHandler()

    /// Every piece of mutable input state belongs to this serial queue. Callers can
    /// arrive on any thread (network callbacks, the main thread), but posted events must
    /// stay ordered: the stream is a sequence of down/move/up and reordering it would
    /// leave a button latched or a drag with no start.
    private let queue = DispatchQueue(label: "bettercast.input", qos: .userInteractive)

    // Per-connection display bounds for multi-display routing
    private var displayBoundsMap: [UUID: CGRect] = [:]

    // Fallback bounds if no connection-specific bounds found
    private var fallbackOrigin: CGPoint = .zero
    private var fallbackWidth: CGFloat = 1920
    private var fallbackHeight: CGFloat = 1080

    func updateDisplayBounds(bounds: CGRect, for connectionId: UUID) {
        queue.async { [weak self] in
            guard let self else { return }
            self.displayBoundsMap[connectionId] = bounds
            LogManager.shared.log("InputHandler: Updated bounds for connection \(connectionId.uuidString.prefix(8)): \(bounds)")
        }
    }

    func removeDisplayBounds(for connectionId: UUID) {
        queue.async { [weak self] in
            guard let self else { return }
            self.displayBoundsMap.removeValue(forKey: connectionId)
            self.connectionClosedLocked(connectionId)
        }
    }

    func getDisplayBounds(for connectionId: UUID) -> CGRect {
        // Read on the queue as well so a caller cannot see a dictionary mid-mutation.
        queue.sync { displayBoundsMap[connectionId] ?? .zero }
    }

    func removeAllDisplayBounds() {
        queue.async { [weak self] in
            guard let self else { return }
            // Release every connection that left state behind, not just those that
            // still have bounds: a device can disconnect after its bounds were dropped.
            var connections = Set(self.displayBoundsMap.keys)
            connections.formUnion(self.leftButtonDown)
            connections.formUnion(self.rightButtonDown)
            connections.formUnion(self.stylusStates.keys)
            connections.formUnion(self.lastPoint.keys)
            connections.formUnion(self.activeGestures.keys)
            for id in connections { self.connectionClosedLocked(id) }
            self.displayBoundsMap.removeAll()
        }
    }

    func checkAccessibility() {
        let options = [kAXTrustedCheckOptionPrompt.takeUnretainedValue() as String: true] as CFDictionary
        let trusted = AXIsProcessTrustedWithOptions(options)
        if trusted {
             LogManager.shared.log("InputHandler: Accessibility Permissions Granted. Direct Control Active.")
        } else {
             LogManager.shared.log("InputHandler: Accessibility Permissions MISSING. Mouse control will fail.")
             // macOS will show prompt automatically due to options
        }
    }
    
    private var logThrottle = 0

    func handle(event: InputEvent, for connectionId: UUID) {
        queue.async { [weak self] in
            self?.handleEvent(event, for: connectionId)
        }
    }

    private func handleEvent(_ event: InputEvent, for connectionId: UUID) {
        let bounds: CGRect
        let usingFallback: Bool
        if let b = displayBoundsMap[connectionId] {
            bounds = b
            usingFallback = false
        } else {
            bounds = CGRect(origin: fallbackOrigin, size: CGSize(width: fallbackWidth, height: fallbackHeight))
            usingFallback = true
        }

        let x = bounds.origin.x + (CGFloat(event.x) * bounds.width)
        let y = bounds.origin.y + (CGFloat(event.y) * bounds.height)
        let point = CGPoint(x: x, y: y)
        // Remembered so a disconnect can lift a button where the user actually left it
        // rather than wherever the pointer happens to be now.
        lastPoint[connectionId] = point

        // Log every 60th mouse event to avoid spam
        if event.type == .mouseMove {
            logThrottle += 1
            if logThrottle % 60 == 1 {
                LogManager.shared.log("InputHandler: move → (\(Int(x)),\(Int(y))) bounds=\(bounds) fallback=\(usingFallback) conn=\(connectionId.uuidString.prefix(8))")
            }
        }
        
        // Stylus events take a different route entirely: macOS only reports pressure and
        // tilt to apps when the event carries tablet fields, so a Pencil stroke has to be
        // posted as tablet input rather than as a mouse move that happens to know its
        // pressure. Drawing apps then pick it up with no per-app work.
        if let pressure = event.pressure {
            handleTablet(event: event, point: point, pressure: pressure, connectionId: connectionId)
            return
        }

        switch event.type {
        case .mouseMove:
            // A move with the button held is a DRAG, and macOS will not treat it as one
            // unless it is posted as .leftMouseDragged. Posting .mouseMoved throughout
            // meant text never selected, sliders never followed the finger, and nothing
            // could be dragged across the desktop — the pointer simply travelled while
            // the button sat down. Which button is held decides the event type.
            if leftButtonDown.contains(connectionId) {
                if logThrottle % 60 == 1 {
                    LogManager.shared.log("InputHandler: dragging (button held) → (\(Int(x)),\(Int(y)))")
                }
                postMouseEvent(type: .leftMouseDragged, point: point, button: .left)
            } else if rightButtonDown.contains(connectionId) {
                postMouseEvent(type: .rightMouseDragged, point: point, button: .right)
            } else {
                postMouseEvent(type: .mouseMoved, point: point, button: .left) // Button ignored for move
            }
        case .leftMouseDown:
            LogManager.shared.log("InputHandler: leftDown → (\(Int(x)),\(Int(y))) bounds=\(bounds) fallback=\(usingFallback) clicks=\(event.clickCount ?? 1)")
            leftButtonDown.insert(connectionId)
            postMouseEvent(type: .leftMouseDown, point: point, button: .left, clickCount: event.clickCount ?? 1)
        case .leftMouseUp:
            let wasDown = leftButtonDown.remove(connectionId) != nil
            // Logged as the pair to leftDown: an up that never arrives would latch the
            // button and turn every later move into a drag, which looks from the outside
            // like input dying altogether.
            LogManager.shared.log("InputHandler: leftUp → (\(Int(x)),\(Int(y))) wasDown=\(wasDown)")
            postMouseEvent(type: .leftMouseUp, point: point, button: .left, clickCount: event.clickCount ?? 1)
        case .rightMouseDown:
            LogManager.shared.log("InputHandler: rightDown → (\(Int(x)),\(Int(y))) bounds=\(bounds) fallback=\(usingFallback)")
            rightButtonDown.insert(connectionId)
            postMouseEvent(type: .rightMouseDown, point: point, button: .right, clickCount: event.clickCount ?? 1)
        case .rightMouseUp:
            rightButtonDown.remove(connectionId)
            postMouseEvent(type: .rightMouseUp, point: point, button: .right, clickCount: event.clickCount ?? 1)
        case .keyDown:
            postKeyboardEvent(keyCode: event.keyCode, keyDown: true)
        case .keyUp:
            postKeyboardEvent(keyCode: event.keyCode, keyDown: false)
        case .scrollWheel:
            // A phase field marks a native trackpad gesture; without it the receiver is
            // older and the legacy keyCode mapping below still applies.
            if let rawPhase = event.phase {
                handleNativeGesture(event: event, rawPhase: rawPhase, point: point, connectionId: connectionId)
                break
            }
            switch event.keyCode {
            case 1:
                // Pinch-to-zoom: simulate Cmd+scroll (standard zoom gesture for most apps)
                if let scrollEvent = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 1, wheel1: Int32(event.deltaY), wheel2: 0, wheel3: 0) {
                    scrollEvent.flags = .maskCommand
                    scrollEvent.post(tap: .cghidEventTap)
                }
            case 2:
                // Rotation: simulate as horizontal scroll with Ctrl (app-dependent)
                if let scrollEvent = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2, wheel1: 0, wheel2: Int32(event.deltaX), wheel3: 0) {
                    scrollEvent.flags = .maskControl
                    scrollEvent.post(tap: .cghidEventTap)
                }
            case 3:
                // Smart zoom: simulate Ctrl+scroll-up as a zoom toggle
                if let scrollEvent = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 1, wheel1: 5, wheel2: 0, wheel3: 0) {
                    scrollEvent.flags = .maskCommand
                    scrollEvent.post(tap: .cghidEventTap)
                }
            default:
                // Normal two-finger scroll, in whichever direction this Mac scrolls.
                //
                // Synthesized scroll events bypass the flip macOS applies to a real
                // trackpad, so "Natural scrolling" was ignored and two fingers always
                // scrolled the classic way. On a Mac left at the default that is simply
                // backwards, and it is the one gesture that felt unlike the trackpad
                // sitting next to it. The receiver sends classic-oriented deltas, so
                // natural scrolling is the case that needs inverting.
                let direction: Int32 = naturalScrolling ? -1 : 1
                if let scrollEvent = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 2,
                                             wheel1: direction * Int32(event.deltaY),
                                             wheel2: direction * Int32(event.deltaX),
                                             wheel3: 0) {
                    scrollEvent.post(tap: .cghidEventTap)
                }
            }
        case .command:
            break // Handled by NetworkClient
        }
    }
    
    /// Whether this Mac is set to "Natural scrolling" (System Settings > Trackpad).
    ///
    /// The key only exists once someone has changed it, and the shipping default is on,
    /// so an absent value means natural. Read fresh rather than cached: changing the
    /// setting should take effect on the next gesture, not the next launch.
    private var naturalScrolling: Bool {
        UserDefaults.standard.object(forKey: "com.apple.swipescrolldirection") as? Bool ?? true
    }

    /// Which connections are holding a button down, so a move can be posted as a drag.
    /// Per connection, because several devices drive their own displays at once.
    private var leftButtonDown: Set<UUID> = []
    private var rightButtonDown: Set<UUID> = []

    // MARK: - Native gestures

    private enum NativeGesture {
        case magnify
        case rotate
    }

    /// The magnify or rotate gesture each connection currently has open, so a disconnect
    /// can cancel it. One gesture at a time per connection.
    private var activeGestures: [UUID: NativeGesture] = [:]

    /// A receiver-side native gesture step: `phase` is present only on these events.
    ///
    /// On `began` the pointer is moved to the gesture centroid first, so the window under
    /// the fingers gets the gesture rather than whatever window the cursor happened to be
    /// over. Then each step is posted as a CGEvent type 29 gesture (see GestureInjector).
    private func handleNativeGesture(event: InputEvent, rawPhase: Int, point: CGPoint, connectionId: UUID) {
        guard let phase = GesturePhase(rawValue: rawPhase) else {
            LogManager.shared.log("InputHandler: gesture with unknown phase \(rawPhase) keyCode=\(event.keyCode) — ignored")
            return
        }

        let gesture: NativeGesture
        switch event.keyCode {
        case 1: gesture = .magnify
        case 2: gesture = .rotate
        default:
            // A phase on any other keyCode has no native meaning; keeping the legacy
            // mapping would inject a plain scroll into the middle of a gesture.
            LogManager.shared.log("InputHandler: gesture with unknown keyCode \(event.keyCode) phase=\(rawPhase) — ignored")
            return
        }

        // The receiver promises one gesture at a time, but a missed end would leave the
        // previous kind open in the app. Cancel a different open gesture before starting.
        if let active = activeGestures[connectionId], active != gesture {
            cancelGesture(active, connectionId: connectionId, reason: "replaced by the other gesture")
        }

        switch phase {
        case .began:
            postMouseEvent(type: .mouseMoved, point: point, button: .left)
            activeGestures[connectionId] = gesture
        case .changed:
            // Tolerate a lost `began`: still post, and track so a disconnect cancels it.
            if activeGestures[connectionId] == nil {
                activeGestures[connectionId] = gesture
            }
        case .ended, .cancelled:
            activeGestures[connectionId] = nil
        }

        switch gesture {
        case .magnify:
            GestureInjector.magnify(delta: event.deltaY, phase: phase)
        case .rotate:
            GestureInjector.rotate(degrees: event.deltaX, phase: phase)
        }
    }

    /// End an open gesture with the cancelled phase, so apps do not keep waiting for a
    /// gesture that will never finish. No position is needed: gesture events carry none.
    private func cancelGesture(_ gesture: NativeGesture, connectionId: UUID, reason: String) {
        activeGestures.removeValue(forKey: connectionId)
        LogManager.shared.log("InputHandler: cancelling active gesture for conn=\(connectionId.uuidString.prefix(8)) (\(reason))")
        switch gesture {
        case .magnify:
            GestureInjector.magnify(delta: 0, phase: .cancelled)
        case .rotate:
            GestureInjector.rotate(degrees: 0, phase: .cancelled)
        }
    }

    /// Last point each connection posted, used to release its buttons on disconnect.
    private var lastPoint: [UUID: CGPoint] = [:]

    // MARK: - Stylus

    // A synthetic tablet, deliberately not impersonating a real vendor so it is
    // obvious in logs where these events came from. macOS never looks these up; they
    // exist so apps can tell one pointing device from another.
    private let tabletVendorID: Int64 = 0x0BC0      // "BC"
    private let tabletProductID: Int64 = 0x0001
    private let tabletDeviceID: Int64 = 1
    /// Advertises pressure and tilt so apps enable their pressure-aware paths.
    /// 0x05C7 does not include rotation (0x0010); these synthetic events never set it.
    private let tabletCapabilityMask: Int64 = 0x05C7

    private enum StylusPointerType: Equatable {
        case pen
        case eraser

        var proximityValue: Int64 {
            self == .eraser ? Int64(NX_TABLET_POINTER_ERASER) : Int64(NX_TABLET_POINTER_PEN)
        }
    }

    private enum StylusButton: Equatable {
        case none
        case left
        case right
    }

    private struct StylusState {
        var inProximity = false
        var pointerType: StylusPointerType = .pen
        var buttonDown: StylusButton = .none
    }

    /// Proximity, current tool and held button, per connection. Two tablets can point
    /// at two displays at once, so this cannot be global.
    private var stylusStates: [UUID: StylusState] = [:]

    private func handleTablet(event: InputEvent, point: CGPoint, pressure: Double, connectionId: UUID) {
        var state = stylusStates[connectionId] ?? StylusState()
        let pointerType: StylusPointerType = (event.eraser == true) ? .eraser : .pen

        // Apps ignore tablet data until the pointer is announced as in range. A tool
        // change needs a fresh ENTER, otherwise the app keeps drawing with the old tool.
        if !state.inProximity {
            postProximity(entering: true, pointerType: pointerType)
            state.inProximity = true
            state.pointerType = pointerType
        } else if state.pointerType != pointerType {
            postProximity(entering: false, pointerType: state.pointerType)
            postProximity(entering: true, pointerType: pointerType)
            state.pointerType = pointerType
        }

        let cgType: CGEventType
        let button: CGMouseButton
        var pointButtons: Int64 = 0
        switch event.type {
        case .leftMouseDown:
            state.buttonDown = .left
            leftButtonDown.insert(connectionId)
            cgType = .leftMouseDown
            button = .left
            pointButtons = 1
        case .rightMouseDown:
            state.buttonDown = .right
            rightButtonDown.insert(connectionId)
            cgType = .rightMouseDown
            button = .right
            pointButtons = 2
        case .leftMouseUp:
            state.buttonDown = .none
            leftButtonDown.remove(connectionId)
            cgType = .leftMouseUp
            button = .left
        case .rightMouseUp:
            state.buttonDown = .none
            rightButtonDown.remove(connectionId)
            cgType = .rightMouseUp
            button = .right
        default:
            // Contact with the glass is a drag; hovering above it is a bare move.
            switch state.buttonDown {
            case .left:
                cgType = .leftMouseDragged
                button = .left
                pointButtons = 1
            case .right:
                cgType = .rightMouseDragged
                button = .right
                pointButtons = 2
            case .none:
                cgType = .mouseMoved
                button = .left
            }
        }

        // Tilt is the pencil's lean flattened onto the screen's axes. Upright means no
        // lean on either axis, so cos(altitude) scales it and azimuth points it.
        let altitude = event.altitude ?? (.pi / 2)
        let azimuth = event.azimuth ?? 0
        let lean = cos(altitude)

        let isDownOrUp = event.type == .leftMouseDown || event.type == .leftMouseUp
            || event.type == .rightMouseDown || event.type == .rightMouseUp
        postStylusMouseEvent(type: cgType, point: point, pressure: pressure, button: button,
                             pointButtons: pointButtons,
                             tiltX: cos(azimuth) * lean, tiltY: sin(azimuth) * lean,
                             clickCount: isDownOrUp ? (event.clickCount ?? 1) : nil)

        // Receivers that report hover say exactly when the pen leaves range. Older
        // receivers only have "tip up", so keep that as the legacy end of proximity.
        if event.inRange == false {
            if state.inProximity {
                postProximity(entering: false, pointerType: state.pointerType)
                state.inProximity = false
            }
        } else if event.inRange == nil && event.type == .leftMouseUp {
            if state.inProximity {
                postProximity(entering: false, pointerType: state.pointerType)
                state.inProximity = false
            }
        }

        stylusStates[connectionId] = state
    }

    /// Tell macOS the stylus has come into or gone out of range.
    private func postProximity(entering: Bool, pointerType: StylusPointerType) {
        guard let ev = CGEvent(source: nil) else { return }
        ev.type = .tabletProximity
        ev.setIntegerValueField(.tabletProximityEventVendorID, value: tabletVendorID)
        ev.setIntegerValueField(.tabletProximityEventTabletID, value: tabletProductID)
        ev.setIntegerValueField(.tabletProximityEventDeviceID, value: tabletDeviceID)
        ev.setIntegerValueField(.tabletProximityEventSystemTabletID, value: 0)
        ev.setIntegerValueField(.tabletProximityEventPointerType, value: pointerType.proximityValue)
        ev.setIntegerValueField(.tabletProximityEventCapabilityMask, value: tabletCapabilityMask)
        ev.setIntegerValueField(.tabletProximityEventEnterProximity, value: entering ? 1 : 0)
        ev.post(tap: .cghidEventTap)
    }

    /// A tablet-shaped mouse event. Both pressure fields are set: AppKit derives
    /// NSEvent.pressure from .mouseEventPressure, and leaving it out made every stroke
    /// report 1.0 even though the tablet point pressure was correct. Tablet apps also
    /// read the button mask, which mouse events alone do not populate.
    private func postStylusMouseEvent(type: CGEventType, point: CGPoint, pressure: Double,
                                      button: CGMouseButton, pointButtons: Int64,
                                      tiltX: Double, tiltY: Double, clickCount: Int?) {
        guard let ev = CGEvent(mouseEventSource: nil, mouseType: type,
                               mouseCursorPosition: point, mouseButton: button) else { return }
        ev.setIntegerValueField(.mouseEventSubtype, value: Int64(CGEventMouseSubtype.tabletPoint.rawValue))
        ev.setDoubleValueField(.mouseEventPressure, value: pressure)
        ev.setDoubleValueField(.tabletEventPointPressure, value: pressure)
        ev.setIntegerValueField(.tabletEventPointButtons, value: pointButtons)
        ev.setDoubleValueField(.tabletEventTiltX, value: tiltX)
        ev.setDoubleValueField(.tabletEventTiltY, value: tiltY)
        ev.setIntegerValueField(.tabletEventDeviceID, value: tabletDeviceID)
        if let clickCount {
            ev.setIntegerValueField(.mouseEventClickState, value: Int64(clickCount))
        }
        ev.post(tap: .cghidEventTap)
    }

    /// Drop a connection's input state. A device that vanishes mid-stroke would
    /// otherwise leave its button latched down, so every later move on that connection
    /// would post as a drag with no way to release it.
    func connectionClosed(_ connectionId: UUID) {
        queue.async { [weak self] in
            self?.connectionClosedLocked(connectionId)
        }
    }

    private func connectionClosedLocked(_ connectionId: UUID) {
        let point = lastPoint[connectionId] ?? currentCursorPoint()

        // A connection that vanishes mid-pinch would otherwise leave the app in gesture
        // mode forever, waiting for a changed/ended that never comes.
        if let gesture = activeGestures[connectionId] {
            cancelGesture(gesture, connectionId: connectionId, reason: "connection closed")
        }

        if let state = stylusStates.removeValue(forKey: connectionId) {
            if state.buttonDown != .none {
                let cgType: CGEventType = state.buttonDown == .right ? .rightMouseUp : .leftMouseUp
                let button: CGMouseButton = state.buttonDown == .right ? .right : .left
                postStylusMouseEvent(type: cgType, point: point, pressure: 0, button: button,
                                     pointButtons: 0, tiltX: 0, tiltY: 0, clickCount: 1)
                leftButtonDown.remove(connectionId)
                rightButtonDown.remove(connectionId)
            }
            // Leaving a stylus in range after its device has gone keeps apps in a
            // pressure-aware mode with nothing driving it.
            if state.inProximity {
                postProximity(entering: false, pointerType: state.pointerType)
            }
        }

        // Any held button left by a finger event.
        if leftButtonDown.remove(connectionId) != nil {
            postMouseEvent(type: .leftMouseUp, point: point, button: .left)
        }
        if rightButtonDown.remove(connectionId) != nil {
            postMouseEvent(type: .rightMouseUp, point: point, button: .right)
        }

        lastPoint.removeValue(forKey: connectionId)
    }

    private func currentCursorPoint() -> CGPoint {
        CGEvent(source: nil)?.location ?? .zero
    }

    private func postMouseEvent(type: CGEventType, point: CGPoint, button: CGMouseButton, clickCount: Int = 1) {
        guard let event = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: point, mouseButton: button) else { return }
        if clickCount > 1 {
            event.setIntegerValueField(.mouseEventClickState, value: Int64(clickCount))
        }
        event.post(tap: .cghidEventTap)
    }
    
    private func postKeyboardEvent(keyCode: UInt16, keyDown: Bool) {
        guard let event = CGEvent(keyboardEventSource: nil, virtualKey: CGKeyCode(keyCode), keyDown: keyDown) else { return }
        event.post(tap: .cghidEventTap)
    }

    /// Post a single Ctrl+Arrow keyboard chord for trackpad-style desktop gestures
    /// (Mission Control / App Exposé / switch space). keyCode is the BetterCast
    /// command code (600..603), not the raw macOS virtual key.
    func postTrackpadShortcut(keyCode: UInt16) {
        queue.async { [weak self] in
            self?.postTrackpadShortcutLocked(keyCode: keyCode)
        }
    }

    private func postTrackpadShortcutLocked(keyCode: UInt16) {
        let virtualKey: CGKeyCode
        let label: String
        switch keyCode {
        case 600: virtualKey = 0x7E; label = "Mission Control (Ctrl+Up)"
        case 601: virtualKey = 0x7D; label = "App Exposé (Ctrl+Down)"
        case 602: virtualKey = 0x7B; label = "Switch space left (Ctrl+Left)"
        case 603: virtualKey = 0x7C; label = "Switch space right (Ctrl+Right)"
        default: return
        }
        LogManager.shared.log("InputHandler: trackpad shortcut → \(label)")
        if let down = CGEvent(keyboardEventSource: nil, virtualKey: virtualKey, keyDown: true) {
            down.flags = .maskControl
            down.post(tap: .cghidEventTap)
        }
        if let up = CGEvent(keyboardEventSource: nil, virtualKey: virtualKey, keyDown: false) {
            up.flags = .maskControl
            up.post(tap: .cghidEventTap)
        }
    }
}
