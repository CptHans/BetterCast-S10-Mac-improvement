import Foundation
import IOKit
import IOKit.usb
import IOUSBHost
import Network

// MARK: - AOA v2 constants

/// Android Open Accessory control requests (AOA v2).
private enum AOARequest {
    static let getProtocol: UInt8 = 51
    static let sendString: UInt8 = 52
    static let start: UInt8 = 53

    static let vendorHostToDevice: UInt8 = 0x40
    static let vendorDeviceToHost: UInt8 = 0xC0
}

/// The identity the accessory re-enumerates with. Same order as the SEND_STRING
/// indices: manufacturer, model, description, version, URI, serial.
private let aoaIdentityStrings = [
    "CMST",
    "BetterCast",
    "BetterCast USB tunnel",
    "1",
    "https://git.cmst.hu/hans/bettercast",
    AOATunnel.accessorySerial,
]

/// Accessory mode VIDs/PIDs. 0x2D00 is accessory only, 0x2D01 keeps adb alive on
/// its own interface.
private let aoaVendorID = 0x18D1
private let aoaProductIDs: Set<Int> = [0x2D00, 0x2D01]

/// Legacy USB device user client + device interface UUIDs. The macros in
/// IOUSBLib.h are not importable into Swift, so the UUIDs are spelled out.
private let aoaDeviceUserClientUUID = CFUUIDCreateFromString(nil, "9DC7B780-9EC0-11D4-A54F-000A27052861" as CFString)!
private let aoaPlugInUUID = CFUUIDCreateFromString(nil, "C244E858-109C-11D4-91D4-0050E4C6426F" as CFString)!
private let aoaDeviceInterfaceUUID = CFUUIDCreateFromString(nil, "5C8187D0-9EF3-11D4-8B45-000A27052861" as CFString)!

/// `kIOMessageServiceIsTerminated` is a macro; its value is iokit_common_msg(0x010).
private let aoaServiceTerminatedMessage: UInt32 = 0xE000_0010

/// One frame on the bulk pipes: [0xBC magic][type][4 bytes BE length][payload].
enum AOAFrameType: UInt8 {
    case open = 0x01
    case data = 0x02
    case close = 0x03
    case ping = 0x04
    case pong = 0x05
    case hello = 0x06
}

/// Resynchronising frame parser for the inbound bulk stream.
///
/// The Tab can start reading (or writing) in the middle of a message, so the
/// parser never treats a bad header as fatal: it drops one byte, rescans, and
/// reports how many bytes the episode skipped. A header is valid only with the
/// 0xBC magic, a known type, and a length that fits the type.
struct AOAFrameParser {

    struct Frame {
        let type: AOAFrameType
        let payload: Data
    }

    /// First header byte of every v2 frame.
    static let magic: UInt8 = 0xBC
    static let headerSize = 6
    /// Largest DATA payload that fits one accessory request (6 + 16 378 = 16 384).
    static let maxDataPayload = 16_378

    /// Bytes not yet consumed, starting at `cursor`. Compacted on append.
    private var buffer: [UInt8] = []
    private var cursor = 0
    private var skipped = 0

    var bufferedByteCount: Int { buffer.count - cursor }

    mutating func reset() {
        buffer.removeAll(keepingCapacity: true)
        cursor = 0
        skipped = 0
    }

    mutating func append(_ bytes: Data) {
        compact()
        buffer.append(contentsOf: bytes)
    }

    mutating func append(_ bytes: UnsafeRawBufferPointer) {
        compact()
        buffer.append(contentsOf: bytes)
    }

    /// Returns the next complete frame, or nil when more bytes are needed.
    /// Invalid bytes are dropped one at a time and counted for `takeSkippedBytes`.
    mutating func next() -> Frame? {
        while true {
            let available = buffer.count - cursor
            guard available >= Self.headerSize else { return nil }

            let typeByte = buffer[cursor + 1]
            let length = (Int(buffer[cursor + 2]) << 24)
                | (Int(buffer[cursor + 3]) << 16)
                | (Int(buffer[cursor + 4]) << 8)
                | Int(buffer[cursor + 5])

            guard buffer[cursor] == Self.magic,
                  let type = AOAFrameType(rawValue: typeByte),
                  Self.isValid(length: length, for: type) else {
                cursor += 1
                skipped += 1
                continue
            }
            guard available >= Self.headerSize + length else { return nil }

            let start = cursor + Self.headerSize
            let payload = Data(buffer[start..<(start + length)])
            cursor = start + length
            return Frame(type: type, payload: payload)
        }
    }

    /// Bytes dropped since the last call; zero afterwards. One call per resync
    /// episode, made once a valid frame has been parsed.
    mutating func takeSkippedBytes() -> Int {
        let count = skipped
        skipped = 0
        return count
    }

    static func isValid(length: Int, for type: AOAFrameType) -> Bool {
        switch type {
        case .open, .close, .hello:
            return length == 0
        case .ping, .pong:
            return length == 8
        case .data:
            return length >= 1 && length <= maxDataPayload
        }
    }

    private mutating func compact() {
        if cursor > 0 {
            buffer.removeFirst(cursor)
            cursor = 0
        }
    }
}

/// Matching-notification callback; C function pointers cannot capture context.
private func aoaMatchingCallback(_ refcon: UnsafeMutableRawPointer?, _ iterator: io_iterator_t) {
    guard let refcon else {
        var service = IOIteratorNext(iterator)
        while service != 0 {
            IOObjectRelease(service)
            service = IOIteratorNext(iterator)
        }
        return
    }
    Unmanaged<AOATunnel>.fromOpaque(refcon).takeUnretainedValue().handleMatchingNotification(iterator)
}

/// Bridges the stream to a cable-attached Android device over a raw USB bulk
/// channel (Android Open Accessory v2), replacing `adb forward`.
///
/// The sender dials 127.0.0.1:`aoaForwardPort` exactly like it dials the adb
/// forward port, so the transport above never learns the difference. The other
/// end is the receiver's AccessoryTunnel, which forwards the same bytes to its
/// local 51820 listener. See docs/cm/AOA.md for the wire contract.
///
/// Deliberately does not seize the device: adb must keep working alongside the
/// accessory interface (0x2D01), and the mode switch itself is done with plain
/// control requests on the default endpoint.
final class AOATunnel {

    static let shared = AOATunnel()

    /// Serial the accessory reports after the mode switch (SEND_STRING index 5).
    static let accessorySerial = "bc-aoa-1"

    /// Largest DATA payload that fits one accessory request (6-byte header).
    private static let maxDataPayload = AOAFrameParser.maxDataPayload
    private static let inboundTransferSize = 16_384
    private static let maxOutTransfersInFlight = 2
    private static let maxPendingClientWrites = 8
    private static let startupTimeout: TimeInterval = 8
    /// Client bytes held while waiting for the Tab's HELLO.
    private static let maxBufferedClientData = 4 * 1_048_576
    private static let fastPingInterval: TimeInterval = 0.5
    private static let slowPingInterval: TimeInterval = 2

    // MARK: - State (guarded by `lock`)

    private let lock = NSLock()
    private var ready = false
    private var running = false
    private var generation = 0

    private var listener: NWListener?
    private var client: NWConnection?
    private var hostInterface: IOUSBHostInterface?
    private var inboundPipe: IOUSBHostPipe?
    private var outboundPipe: IOUSBHostPipe?
    private var outboundMaxPacket = 512

    private var pingTimer: DispatchSourceTimer?
    private var lastRTTLogNs: UInt64 = 0

    /// True once a HELLO arrived since the interface was (re)opened. Until then
    /// no OPEN/DATA may go out and client bytes are buffered.
    private var helloReceived = false

    /// Re-enumeration wait state, used by the matching-notification callback.
    private var waitSemaphore: DispatchSemaphore?
    private var foundAccessoryService: io_service_t = 0

    var isReady: Bool {
        lock.lock()
        defer { lock.unlock() }
        return ready
    }

    // MARK: - Queues

    private let bringUpQueue = DispatchQueue(label: "com.bettercast.aoa.bringup", qos: .userInitiated)
    private let controlQueue = DispatchQueue(label: "com.bettercast.aoa.control", qos: .userInitiated)
    private let controlKey = DispatchSpecificKey<UInt8>()
    private let usbQueue = DispatchQueue(label: "com.bettercast.aoa.usb", qos: .userInteractive)
    private let outQueue = DispatchQueue(label: "com.bettercast.aoa.out", qos: .userInteractive)
    private let inQueue = DispatchQueue(label: "com.bettercast.aoa.in", qos: .userInteractive)
    private let inQueueKey = DispatchSpecificKey<UInt8>()
    private let clientQueue = DispatchQueue(label: "com.bettercast.aoa.client", qos: .userInteractive)
    private let pingQueue = DispatchQueue(label: "com.bettercast.aoa.ping", qos: .utility)
    private let matchQueue = DispatchQueue(label: "com.bettercast.aoa.match", qos: .userInitiated)

    // MARK: - Pipe flow control

    private let outCondition = NSCondition()
    private var outInFlight = 0
    private var outClosed = true

    private let sendCondition = NSCondition()
    private var pendingClientWrites = 0
    private var sendClosed = true

    /// Accumulates the framed byte stream from USB across transfer boundaries.
    private var parser = AOAFrameParser()

    /// Client bytes held until the HELLO handshake completes. Only touched on
    /// `outQueue`, which also serialises the OPEN + flush.
    private var pendingClientData = Data()
    /// Client the session was last opened for; accept must not send a second OPEN.
    private var openedClient: NWConnection?

    private init() {
        controlQueue.setSpecific(key: controlKey, value: 1)
        inQueue.setSpecific(key: inQueueKey, value: 1)
    }

    // MARK: - Public API

    /// Bring the accessory link up and start listening on 127.0.0.1:`aoaForwardPort`.
    /// `completion(true)` only once the listener is accepting connections; on any
    /// failure (including the 8 s deadline) it is called once with `false`.
    func start(androidSerial: String, completion: @escaping (Bool) -> Void) {
        stop()

        lock.lock()
        generation += 1
        let gen = generation
        lock.unlock()

        LogManager.shared.log("AOA: start requested for \(androidSerial)")

        let gate = AOADecisionGate()
        DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + Self.startupTimeout) { [weak self] in
            guard let self else { return }
            guard gate.claim() else { return }
            LogManager.shared.log("AOA: startup timed out after \(Int(Self.startupTimeout)) s")
            self.teardown(generation: gen, reason: "startup timed out")
            completion(false)
        }

        bringUpQueue.async { [weak self] in
            guard let self else { return }
            let ok = self.bringUp(androidSerial: androidSerial, generation: gen)
            guard gate.claim() else { return }
            completion(ok)
        }
    }

    /// Tear the link down. Safe to call at any time, including while starting.
    func stop() {
        onControl { self.teardownLocked(reason: "stopped") }
    }

    // MARK: - Control queue helpers

    private func onControl(_ block: @escaping () -> Void) {
        if DispatchQueue.getSpecific(key: controlKey) != nil {
            block()
        } else {
            controlQueue.sync(execute: block)
        }
    }

    private func teardown(generation: Int? = nil, reason: String) {
        onControl {
            if let expected = generation {
                self.lock.lock()
                let current = self.generation
                self.lock.unlock()
                guard current == expected else { return }
            }
            self.teardownLocked(reason: reason)
        }
    }

    private func teardownLocked(reason: String) {
        lock.lock()
        let wasActive = running || ready || listener != nil || hostInterface != nil
        generation += 1
        running = false
        ready = false
        helloReceived = false
        let timer = pingTimer
        pingTimer = nil
        let activeListener = listener
        listener = nil
        let activeClient = client
        client = nil
        let interface = hostInterface
        hostInterface = nil
        let inPipe = inboundPipe
        inboundPipe = nil
        let pipe = outboundPipe
        outboundPipe = nil
        lock.unlock()

        timer?.cancel()
        activeListener?.cancel()
        activeClient?.cancel()

        if let inPipe {
            // Abort waits for the queued transfers, so their completion handlers
            // run before the interface goes away.
            try? inPipe.__abort(with: .synchronous)
        }
        if let pipe {
            try? pipe.__abort(with: .synchronous)
        }
        interface?.destroy()

        outCondition.lock()
        outClosed = true
        outInFlight = 0
        outCondition.broadcast()
        outCondition.unlock()

        sendCondition.lock()
        sendClosed = true
        pendingClientWrites = 0
        sendCondition.broadcast()
        sendCondition.unlock()

        inQueue.async { self.parser.reset() }
        outQueue.async {
            self.openedClient = nil
            self.pendingClientData.removeAll(keepingCapacity: true)
        }

        if wasActive {
            LogManager.shared.log("AOA: torn down (\(reason))")
        }
    }

    private func isCurrent(_ generation: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return self.generation == generation
    }

    // MARK: - Bring-up

    private func bringUp(androidSerial: String, generation: Int) -> Bool {
        let deadline = Date().addingTimeInterval(Self.startupTimeout)

        // Already in accessory mode (a previous run left it there, or the user
        // plugged it in after an earlier session)? No control requests needed.
        if let accessory = findAccessoryDevice(preferredSerial: androidSerial) {
            let description = describe(accessory)
            LogManager.shared.log("AOA: device already in accessory mode — \(description)")
            return finishBringUp(accessoryService: accessory, deadline: deadline, generation: generation)
        }

        guard let device = findDevice(serial: androidSerial) else {
            LogManager.shared.log("AOA: no USB device with serial \(androidSerial)")
            return false
        }
        let description = describe(device)
        LogManager.shared.log("AOA: found \(description)")

        LogManager.shared.log("AOA: switching \(androidSerial) to accessory mode")
        let switched = performAccessorySwitch(deviceService: device)
        IOObjectRelease(device)
        guard switched else {
            LogManager.shared.log("AOA: accessory mode switch failed")
            return false
        }
        guard isCurrent(generation) else { return false }

        LogManager.shared.log("AOA: waiting for accessory re-enumeration")
        guard let accessory = waitForAccessory(deadline: deadline, generation: generation) else {
            LogManager.shared.log("AOA: accessory did not re-enumerate before the deadline")
            return false
        }
        LogManager.shared.log("AOA: accessory enumerated — \(describe(accessory))")
        return finishBringUp(accessoryService: accessory, deadline: deadline, generation: generation)
    }

    private func finishBringUp(accessoryService: io_service_t, deadline: Date, generation: Int) -> Bool {
        defer { IOObjectRelease(accessoryService) }

        guard let interfaceService = findAccessoryInterface(under: accessoryService, deadline: deadline) else {
            LogManager.shared.log("AOA: accessory interface 0 did not appear")
            return false
        }
        defer { IOObjectRelease(interfaceService) }

        var openedInterface: IOUSBHostInterface?
        var lastError: Error?
        while Date() < deadline, openedInterface == nil {
            guard isCurrent(generation) else { return false }
            do {
                openedInterface = try IOUSBHostInterface(
                    __ioService: interfaceService,
                    options: [],
                    queue: usbQueue
                ) { [weak self] _, messageType, _ in
                    guard messageType == aoaServiceTerminatedMessage else { return }
                    self?.accessoryDetached()
                }
            } catch {
                lastError = error
                Thread.sleep(forTimeInterval: 0.1)
            }
        }
        guard let interface = openedInterface else {
            LogManager.shared.log("AOA: could not open accessory interface 0 — \(lastError?.localizedDescription ?? "timed out")")
            return false
        }

        guard let pipes = findBulkPipes(interface) else {
            LogManager.shared.log("AOA: accessory interface 0 has no bulk IN/OUT pair")
            interface.destroy()
            return false
        }

        lock.lock()
        guard generation == self.generation else {
            lock.unlock()
            interface.destroy()
            return false
        }
        hostInterface = interface
        inboundPipe = pipes.inPipe
        outboundPipe = pipes.outPipe
        outboundMaxPacket = pipes.maxPacketSize
        running = true
        helloReceived = false
        lock.unlock()

        outQueue.async {
            self.openedClient = nil
            self.pendingClientData.removeAll(keepingCapacity: true)
        }

        outCondition.lock()
        outClosed = false
        outInFlight = 0
        outCondition.broadcast()
        outCondition.unlock()

        sendCondition.lock()
        sendClosed = false
        pendingClientWrites = 0
        sendCondition.broadcast()
        sendCondition.unlock()

        LogManager.shared.log(String(
            format: "AOA: interface 0 open — bulk IN 0x%02X, OUT 0x%02X, max packet %d",
            pipes.inAddress, pipes.outAddress, pipes.maxPacketSize
        ))

        guard startListener(generation: generation, deadline: deadline) else {
            teardown(generation: generation, reason: "listener failed")
            return false
        }
        guard isCurrent(generation) else { return false }

        startInboundPump()
        // A Tab that still holds a session from a previous Mac run never sends HELLO
        // (HELLO means "no session"), so the Mac buffered until its 4 MB limit and dropped
        // the client. CLOSE ends any such stale session; the PING then draws a HELLO.
        sendFrame(.close)
        sendPing()
        startPingTimer()

        lock.lock()
        if generation == self.generation {
            ready = true
        }
        let becameReady = ready
        lock.unlock()

        guard becameReady else { return false }
        LogManager.shared.log("AOA: ready on 127.0.0.1:\(BCConstants.aoaForwardPort)")
        return true
    }

    // MARK: - USB device discovery

    private func allUSBHostDevices() -> [io_service_t] {
        guard let match = IOServiceMatching("IOUSBHostDevice") else { return [] }
        var iterator: io_iterator_t = 0
        guard IOServiceGetMatchingServices(kIOMainPortDefault, match, &iterator) == kIOReturnSuccess else {
            return []
        }
        defer { IOObjectRelease(iterator) }

        var services: [io_service_t] = []
        var service = IOIteratorNext(iterator)
        while service != 0 {
            services.append(service)
            service = IOIteratorNext(iterator)
        }
        return services
    }

    private func registryProperty(_ service: io_service_t, _ key: String) -> Any? {
        IORegistryEntryCreateCFProperty(service, key as CFString, kCFAllocatorDefault, 0)?
            .takeRetainedValue()
    }

    private func registryInt(_ service: io_service_t, _ key: String) -> Int? {
        (registryProperty(service, key) as? NSNumber)?.intValue
    }

    private func registryString(_ service: io_service_t, _ key: String) -> String? {
        if let string = registryProperty(service, key) as? String {
            return string
        }
        if let data = registryProperty(service, key) as? Data {
            return String(data: data, encoding: .utf8)?.trimmingCharacters(in: .controlCharacters)
        }
        return nil
    }

    private func serialNumber(of service: io_service_t) -> String? {
        registryString(service, "USB Serial Number") ?? registryString(service, "kUSBSerialNumberString")
    }

    private func isAccessory(_ service: io_service_t) -> Bool {
        guard registryInt(service, "idVendor") == aoaVendorID,
              let product = registryInt(service, "idProduct") else { return false }
        return aoaProductIDs.contains(product)
    }

    private func findAccessoryDevice(preferredSerial: String?) -> io_service_t? {
        var best: io_service_t?
        var bestIsExact = false
        for service in allUSBHostDevices() {
            guard isAccessory(service) else {
                IOObjectRelease(service)
                continue
            }
            let exact = preferredSerial != nil && serialNumber(of: service) == preferredSerial
            if best == nil || (exact && !bestIsExact) {
                if let previous = best { IOObjectRelease(previous) }
                best = service
                bestIsExact = exact
            } else {
                IOObjectRelease(service)
            }
        }
        return best
    }

    private func findDevice(serial: String) -> io_service_t? {
        for service in allUSBHostDevices() {
            if !isAccessory(service), serialNumber(of: service) == serial {
                return service
            }
            IOObjectRelease(service)
        }
        return nil
    }

    private func describe(_ service: io_service_t) -> String {
        let vendor = registryInt(service, "idVendor") ?? 0
        let product = registryInt(service, "idProduct") ?? 0
        let serial = serialNumber(of: service) ?? "no serial"
        let name = registryString(service, "USB Product Name") ?? "USB device"
        return String(format: "%@ (%04X:%04X, serial %@)", name, vendor, product, serial)
    }

    private func findAccessoryInterface(under device: io_service_t, deadline: Date) -> io_service_t? {
        repeat {
            var iterator: io_iterator_t = 0
            if IORegistryEntryGetChildIterator(device, kIOServicePlane, &iterator) == kIOReturnSuccess {
                defer { IOObjectRelease(iterator) }
                var child = IOIteratorNext(iterator)
                while child != 0 {
                    let number = registryInt(child, "bInterfaceNumber")
                    let ioClass = ioObjectClass(child)
                    if number == 0, ioClass == "IOUSBHostInterface" {
                        return child
                    }
                    IOObjectRelease(child)
                    child = IOIteratorNext(iterator)
                }
            }
            Thread.sleep(forTimeInterval: 0.1)
        } while Date() < deadline
        return nil
    }

    private func ioObjectClass(_ service: io_service_t) -> String {
        var buffer = [CChar](repeating: 0, count: 128)
        guard IOObjectGetClass(service, &buffer) == kIOReturnSuccess else { return "" }
        return String(cString: buffer)
    }

    // MARK: - Re-enumeration notification

    /// Arm a matching notification for the accessory nub and wait for it (or
    /// notice it is already there). Returns a retained io_service_t.
    private func waitForAccessory(deadline: Date, generation: Int) -> io_service_t? {
        if let existing = findAccessoryDevice(preferredSerial: nil) {
            return existing
        }

        guard let port = IONotificationPortCreate(kIOMainPortDefault) else { return nil }
        defer { IONotificationPortDestroy(port) }

        var iterator: io_iterator_t = 0
        let context = Unmanaged.passUnretained(self).toOpaque()
        guard let match = IOServiceMatching("IOUSBHostDevice"),
              IOServiceAddMatchingNotification(
                port,
                kIOFirstMatchNotification,
                match,
                aoaMatchingCallback,
                context,
                &iterator
              ) == kIOReturnSuccess else {
            return nil
        }
        defer { IOObjectRelease(iterator) }

        let semaphore = DispatchSemaphore(value: 0)
        lock.lock()
        waitSemaphore = semaphore
        foundAccessoryService = 0
        lock.unlock()

        // The first pass arms the notification and consumes any matches that
        // are already present. It must happen before the dispatch queue is
        // attached: IOIteratorNext is not safe to call from two threads at once.
        handleMatchingNotification(iterator)
        IONotificationPortSetDispatchQueue(port, matchQueue)

        var found: io_service_t = 0
        let remaining = deadline.timeIntervalSinceNow
        if remaining > 0, semaphore.wait(timeout: .now() + remaining) == .success {
            lock.lock()
            found = foundAccessoryService
            foundAccessoryService = 0
            waitSemaphore = nil
            lock.unlock()
        } else {
            lock.lock()
            waitSemaphore = nil
            foundAccessoryService = 0
            lock.unlock()
        }

        IONotificationPortSetDispatchQueue(port, nil)
        guard isCurrent(generation) else {
            if found != 0 { IOObjectRelease(found) }
            return nil
        }
        return found == 0 ? nil : found
    }

    /// Called on `matchQueue` by IOKit. Drains the iterator (required to re-arm)
    /// and keeps the first accessory it sees.
    fileprivate func handleMatchingNotification(_ iterator: io_iterator_t) {
        var service = IOIteratorNext(iterator)
        while service != 0 {
            var keep = false
            if isAccessory(service) {
                lock.lock()
                if foundAccessoryService == 0, let semaphore = waitSemaphore {
                    foundAccessoryService = service
                    keep = true
                    semaphore.signal()
                }
                lock.unlock()
            }
            if !keep {
                IOObjectRelease(service)
            }
            service = IOIteratorNext(iterator)
        }
    }

    // MARK: - AOA mode switch

    private func performAccessorySwitch(deviceService: io_service_t) -> Bool {
        if let result = switchViaIOUSBHost(deviceService), result {
            return true
        }
        LogManager.shared.log("AOA: IOUSBHostDevice switch failed — retrying through the IOKit device interface (adb keeps its own)")
        return switchViaIOKit(deviceService)
    }

    /// Preferred path: an IOUSBHostDevice user client without `.deviceSeize` or
    /// `.deviceCapture`, so adb is not disturbed. Returns nil when the device is
    /// already claimed (then the IOKit path takes over).
    private func switchViaIOUSBHost(_ service: io_service_t) -> Bool? {
        let device: IOUSBHostDevice
        do {
            device = try IOUSBHostDevice(
                __ioService: service,
                options: [],
                queue: usbQueue,
                interestHandler: nil
            )
        } catch {
            return nil
        }
        defer { device.destroy() }

        let ok = runSwitchSequence { request, data in
            var transferred = 0
            do {
                try device.__send(
                    request,
                    data: data,
                    bytesTransferred: &transferred,
                    completionTimeout: 1
                )
                return (Int32(kIOReturnSuccess), transferred)
            } catch {
                return (Int32((error as NSError).code), transferred)
            }
        }
        return ok ? true : false
    }

    /// Fallback: the legacy IOUSBDeviceInterface user client. adb holds the
    /// IOUSBHostDevice user client, not this one, and DeviceRequest still reaches
    /// the default control endpoint alongside it.
    private func switchViaIOKit(_ service: io_service_t) -> Bool {
        var plugin: UnsafeMutablePointer<UnsafeMutablePointer<IOCFPlugInInterface>?>?
        var score: Int32 = 0
        let created = IOCreatePlugInInterfaceForService(
            service,
            aoaDeviceUserClientUUID,
            aoaPlugInUUID,
            &plugin,
            &score
        )
        guard created == kIOReturnSuccess, let plug = plugin?.pointee else {
            LogManager.shared.log(String(format: "AOA: IOKit plugin could not be created (0x%08X)", UInt32(bitPattern: created)))
            return false
        }

        // QueryInterface hands back an interface pointer to a pointer to the vtable
        // (IOUSBDeviceInterface**). Storing it as a single pointer made `pointee` read the
        // vtable pointer as the table and jump to garbage (EXC_ARM_DA_ALIGN on connect).
        var device: UnsafeMutablePointer<UnsafeMutablePointer<IOUSBDeviceInterface100>?>?
        let queried = withUnsafeMutablePointer(to: &device) { out -> IOReturn in
            plug.pointee.QueryInterface(
                plugin,
                CFUUIDGetUUIDBytes(aoaDeviceInterfaceUUID),
                UnsafeMutableRawPointer(out).assumingMemoryBound(to: UnsafeMutableRawPointer?.self)
            )
        }
        guard queried == kIOReturnSuccess, let dev = device, let vtable = dev.pointee?.pointee else {
            LogManager.shared.log(String(format: "AOA: IOUSBDeviceInterface unavailable (0x%08X)", UInt32(bitPattern: queried)))
            // IODestroyPlugInInterface releases the plugin; calling Release first as well
            // freed it twice and crashed in cleanup.
            IODestroyPlugInInterface(plugin)
            return false
        }

        let opened = vtable.USBDeviceOpen(dev)
        if opened != kIOReturnSuccess {
            // Some adb transports leave the device user client open without
            // exclusive access; DeviceRequest can still work, so try anyway.
            LogManager.shared.log(String(format: "AOA: USBDeviceOpen returned 0x%08X — trying control requests anyway", UInt32(bitPattern: opened)))
        } else {
            LogManager.shared.log("AOA: using IOKit IOUSBDeviceInterface for the switch (adb stays connected)")
        }

        defer {
            if opened == kIOReturnSuccess {
                _ = vtable.USBDeviceClose(dev)
            }
            _ = vtable.Release(dev)
            // IODestroyPlugInInterface releases the plugin; calling Release first as well
            // freed it twice and crashed in cleanup.
            IODestroyPlugInInterface(plugin)
        }

        return runSwitchSequence { request, data in
            var raw = IOUSBDevRequest()
            raw.bmRequestType = request.bmRequestType
            raw.bRequest = request.bRequest
            raw.wValue = request.wValue
            raw.wIndex = request.wIndex
            raw.wLength = request.wLength
            raw.pData = data?.mutableBytes
            let result = vtable.DeviceRequest(dev, &raw)
            return (result, Int(raw.wLenDone))
        }
    }

    /// GET_PROTOCOL → SEND_STRING 0..5 → START. Returns false on the first
    /// request that fails; START is allowed to fail because the device drops off
    /// the bus as soon as it accepts it.
    private func runSwitchSequence(
        send: (IOUSBDeviceRequest, NSMutableData?) -> (IOReturn, Int)
    ) -> Bool {
        var getProtocol = IOUSBDeviceRequest()
        getProtocol.bmRequestType = AOARequest.vendorDeviceToHost
        getProtocol.bRequest = AOARequest.getProtocol
        getProtocol.wValue = 0
        getProtocol.wIndex = 0
        getProtocol.wLength = 2

        let protocolData = NSMutableData(length: 2)!
        let protocolResult = send(getProtocol, protocolData)
        guard protocolResult.0 == kIOReturnSuccess, protocolResult.1 >= 2 else {
            LogManager.shared.log(String(
                format: "AOA: GET_PROTOCOL failed (0x%08X)",
                UInt32(bitPattern: protocolResult.0)
            ))
            return false
        }
        let version = UInt16(littleEndian: protocolData.bytes.load(as: UInt16.self))
        guard version >= 1 else {
            LogManager.shared.log("AOA: device reports accessory protocol \(version)")
            return false
        }
        LogManager.shared.log("AOA: device speaks accessory protocol \(version)")

        for (index, value) in aoaIdentityStrings.enumerated() {
            var payload = Data(value.utf8)
            payload.append(0)  // AOA strings are NUL-terminated
            let data = NSMutableData(data: payload)

            var request = IOUSBDeviceRequest()
            request.bmRequestType = AOARequest.vendorHostToDevice
            request.bRequest = AOARequest.sendString
            // AOA puts the string slot in wIndex (wValue is 0). With the slot in wValue every
            // string overwrote slot 0 and Android refused the accessory (no manufacturer/model).
            request.wValue = 0
            request.wIndex = UInt16(index)
            request.wLength = UInt16(payload.count)

            let result = send(request, data)
            guard result.0 == kIOReturnSuccess else {
                LogManager.shared.log(String(
                    format: "AOA: SEND_STRING %d failed (0x%08X)",
                    index,
                    UInt32(bitPattern: result.0)
                ))
                return false
            }
        }

        var start = IOUSBDeviceRequest()
        start.bmRequestType = AOARequest.vendorHostToDevice
        start.bRequest = AOARequest.start
        start.wValue = 0
        start.wIndex = 0
        start.wLength = 0
        let startResult = send(start, nil)
        if startResult.0 != kIOReturnSuccess {
            // The device re-enumerates immediately, so the last request often
            // "fails"; the accessory match below is the real verdict.
            LogManager.shared.log(String(
                format: "AOA: START returned 0x%08X — waiting for re-enumeration anyway",
                UInt32(bitPattern: startResult.0)
            ))
        }
        return true
    }

    // MARK: - Pipes

    private struct BulkPipes {
        let inPipe: IOUSBHostPipe
        let outPipe: IOUSBHostPipe
        let inAddress: UInt8
        let outAddress: UInt8
        let maxPacketSize: Int
    }

    private func findBulkPipes(_ interface: IOUSBHostInterface) -> BulkPipes? {
        var inPipe: IOUSBHostPipe?
        var outPipe: IOUSBHostPipe?
        var inAddress: UInt8 = 0
        var outAddress: UInt8 = 0
        var maxPacket = 512

        var addresses: [UInt8] = []
        for address in UInt8(1)...UInt8(15) {
            addresses.append(address)
            addresses.append(0x80 | address)
        }

        for address in addresses {
            guard let pipe = try? interface.copyPipe(withAddress: Int(address)) else { continue }
            let descriptor = pipe.descriptors.pointee.descriptor
            // bmAttributes & 0x03 == 0x02 selects bulk.
            guard descriptor.bmAttributes & 0x03 == 0x02 else { continue }
            if descriptor.bEndpointAddress & 0x80 != 0 {
                if inPipe == nil {
                    inPipe = pipe
                    inAddress = descriptor.bEndpointAddress
                    maxPacket = Int(descriptor.wMaxPacketSize & 0x07FF)
                }
            } else if outPipe == nil {
                outPipe = pipe
                outAddress = descriptor.bEndpointAddress
            }
        }

        guard let input = inPipe, let output = outPipe else { return nil }
        if maxPacket <= 0 { maxPacket = 512 }
        return BulkPipes(
            inPipe: input,
            outPipe: output,
            inAddress: inAddress,
            outAddress: outAddress,
            maxPacketSize: maxPacket
        )
    }

    /// Plain heap buffers. What matters is that each buffer stays referenced until its
    /// transfer completes (the completion closures capture it); a temporary released
    /// mid-transfer corrupted the stream. IOUSBHost's ioData(withCapacity:) buffers have a
    /// fixed length and threw on setLength, crashing on connect.
    private func usbBuffer(capacity: Int) -> NSMutableData? {
        NSMutableData(length: capacity)
    }

    private func usbBuffer(copying bytes: Data) -> NSMutableData? {
        NSMutableData(data: bytes)
    }

    private func currentOutboundPipe() -> IOUSBHostPipe? {
        lock.lock()
        defer { lock.unlock() }
        return outboundPipe
    }

    private func currentInboundPipe() -> IOUSBHostPipe? {
        lock.lock()
        defer { lock.unlock() }
        return inboundPipe
    }

    private func currentMaxPacket() -> Int {
        lock.lock()
        defer { lock.unlock() }
        return outboundMaxPacket
    }

    private var isRunning: Bool {
        lock.lock()
        defer { lock.unlock() }
        return running
    }

    // MARK: - Listener

    private func startListener(generation: Int, deadline: Date) -> Bool {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 2
        let parameters = NWParameters(tls: nil, tcp: tcp)
        parameters.allowLocalEndpointReuse = true
        parameters.serviceClass = .interactiveVideo

        guard let port = NWEndpoint.Port(rawValue: BCConstants.aoaForwardPort) else { return false }
        parameters.requiredLocalEndpoint = .hostPort(host: NWEndpoint.Host("127.0.0.1"), port: port)

        let newListener: NWListener
        do {
            newListener = try NWListener(using: parameters)
        } catch {
            LogManager.shared.log("AOA: listener could not be created — \(error)")
            return false
        }

        let readyFlag = AOABoolFlag()
        let state = NSLock()
        let semaphore = DispatchSemaphore(value: 0)

        newListener.stateUpdateHandler = { listenerState in
            switch listenerState {
            case .ready:
                state.lock()
                readyFlag.value = true
                state.unlock()
                semaphore.signal()
            case .failed(let error):
                LogManager.shared.log("AOA: listener failed — \(error)")
                semaphore.signal()
            case .cancelled:
                semaphore.signal()
            default:
                break
            }
        }
        newListener.newConnectionHandler = { [weak self] connection in
            self?.accept(connection)
        }
        newListener.start(queue: clientQueue)

        let remaining = max(0.1, deadline.timeIntervalSinceNow)
        if semaphore.wait(timeout: .now() + remaining) == .timedOut {
            LogManager.shared.log("AOA: listener did not become ready before the deadline")
            newListener.cancel()
            return false
        }

        state.lock()
        let isReady = readyFlag.value
        state.unlock()
        guard isReady else {
            newListener.cancel()
            return false
        }

        lock.lock()
        guard generation == self.generation else {
            lock.unlock()
            newListener.cancel()
            return false
        }
        listener = newListener
        lock.unlock()
        return true
    }

    private func accept(_ connection: NWConnection) {
        var previous: NWConnection?
        lock.lock()
        previous = client
        client = connection
        lock.unlock()

        if let previous, previous !== connection {
            LogManager.shared.log("AOA: new local client — replacing the previous one")
            previous.cancel()
        }

        inQueue.async { self.parser.reset() }
        outQueue.async {
            self.openedClient = nil
            self.pendingClientData.removeAll(keepingCapacity: true)
        }

        connection.stateUpdateHandler = { [weak self, weak connection] state in
            guard let self, let connection else { return }
            switch state {
            case .ready:
                LogManager.shared.log("AOA: local client connected")
                // OPEN only after the handshake; until then the data is buffered.
                self.outQueue.async { self.openSession() }
                self.receive(from: connection)
            case .failed(let error):
                LogManager.shared.log("AOA: local client failed — \(error)")
                self.clientEnded(connection)
            case .cancelled:
                self.clientEnded(connection)
            default:
                break
            }
        }
        connection.start(queue: clientQueue)
    }

    private func currentClient() -> NWConnection? {
        lock.lock()
        defer { lock.unlock() }
        return client
    }

    /// Returns true when `connection` was still the active one.
    private func takeClientIfCurrent(_ connection: NWConnection) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard client === connection else { return false }
        client = nil
        return true
    }

    private func clientEnded(_ connection: NWConnection) {
        guard takeClientIfCurrent(connection) else { return }
        LogManager.shared.log("AOA: local client disconnected")
        sendFrame(.close)
        inQueue.async { self.parser.reset() }
        outQueue.async {
            self.openedClient = nil
            self.pendingClientData.removeAll(keepingCapacity: true)
        }
    }

    // MARK: - Local client → USB

    private func receive(from connection: NWConnection) {
        connection.receive(
            minimumIncompleteLength: 1,
            maximumLength: Self.maxDataPayload
        ) { [weak self, weak connection] data, _, isComplete, error in
            guard let self, let connection else { return }

            if let data, !data.isEmpty {
                guard self.currentClient() === connection else { return }
                // Synchronous hop onto the OUT queue: the receive is only
                // re-armed after the frame is queued (or buffered), so a slow
                // USB link backpressures the local TCP connection instead of
                // buffering the whole stream in memory. Before the HELLO
                // handshake the bytes are held, up to 4 MB.
                let overflow = self.outQueue.sync {
                    self.enqueueClientData(data, from: connection)
                }
                if overflow {
                    LogManager.shared.log("AOA: client buffer overflow (4 MB) — dropping the local client")
                    connection.cancel()
                    return
                }
            }

            if isComplete || error != nil {
                if let error {
                    LogManager.shared.log("AOA: local client read ended — \(error)")
                }
                connection.cancel()
                return
            }
            self.receive(from: connection)
        }
    }

    private func sendFrame(_ type: AOAFrameType, payload: Data = Data()) {
        let frame = Self.encode(type, payload: payload)
        outQueue.async { [weak self] in self?.writeFrame(frame) }
    }

    // MARK: - HELLO handshake

    /// Runs on `outQueue`. Holds client bytes until HELLO, then never lets DATA
    /// overtake the OPEN that starts the session.
    private func enqueueClientData(_ data: Data, from connection: NWConnection) -> Bool {
        lock.lock()
        let hello = helloReceived
        lock.unlock()

        if hello, openedClient === connection {
            writeFrame(Self.encode(.data, payload: data))
            return false
        }

        guard pendingClientData.count + data.count <= Self.maxBufferedClientData else {
            pendingClientData.removeAll(keepingCapacity: true)
            return true
        }
        pendingClientData.append(data)
        return false
    }

    /// Runs on `outQueue`. Sends OPEN (once per client, or whenever HELLO asks
    /// for a fresh session) followed by everything buffered before the HELLO.
    private func openSession(force: Bool = false) {
        guard let connection = currentClient() else { return }
        lock.lock()
        let hello = helloReceived
        lock.unlock()
        guard hello else { return }
        if !force, openedClient === connection { return }

        openedClient = connection
        writeFrame(Self.encode(.open))

        let buffered = pendingClientData
        pendingClientData.removeAll(keepingCapacity: true)
        var offset = buffered.startIndex
        while offset < buffered.endIndex {
            let end = buffered.index(
                offset,
                offsetBy: min(Self.maxDataPayload, buffered.distance(from: offset, to: buffered.endIndex))
            )
            writeFrame(Self.encode(.data, payload: buffered[offset..<end]))
            offset = end
        }
    }

    private func handleHello() {
        LogManager.shared.log("AOA: HELLO from Tab")
        lock.lock()
        let first = !helloReceived
        helloReceived = true
        lock.unlock()

        if first {
            // Contract: 500 ms until the first HELLO, then 2 s.
            lock.lock()
            let timer = pingTimer
            lock.unlock()
            timer?.schedule(deadline: .now() + Self.slowPingInterval, repeating: Self.slowPingInterval)
        }

        outQueue.async { [weak self] in self?.openSession(force: true) }
    }

    /// Runs on `outQueue` only. Blocks while two transfers are in flight.
    ///
    /// No zero-length packets: Android reads the accessory in 16 384-byte requests, and
    /// a ZLP after a full 16 384-byte frame arrived as a separate zero-byte read, which
    /// Android's FileInputStream reports as end-of-stream. The Tab then dropped and
    /// reopened the link, losing data ("resynced after 16384 bytes"). Instead:
    /// - a frame of exactly the device read size completes that read on its own;
    /// - any other frame that is a multiple of the max packet size gets a PING appended
    ///   in the same transfer, so it ends with a short packet and completes promptly.
    private func writeFrame(_ frame: Data) {
        guard let pipe = currentOutboundPipe(), isRunning else { return }
        guard acquireOutSlot() else { return }

        var transfer = frame
        let maxPacket = currentMaxPacket()
        if !frame.isEmpty, frame.count % maxPacket == 0, frame.count != Self.deviceReadSize {
            var stamp = DispatchTime.now().uptimeNanoseconds.bigEndian
            var pad = Data(capacity: 8)
            withUnsafeBytes(of: &stamp) { pad.append(contentsOf: $0) }
            transfer.append(Self.encode(.ping, payload: pad))
        }

        guard let buffer = usbBuffer(copying: transfer) else {
            releaseOutSlot()
            LogManager.shared.log("AOA: could not allocate a USB buffer for \(transfer.count) bytes")
            return
        }
        do {
            // The buffer comes from the interface's I/O allocator (the pipe requires it)
            // and is captured by the completion so it outlives the transfer. A temporary
            // NSMutableData was released while USB was still reading it: random corruption.
            try pipe.enqueueIORequest(
                with: buffer,
                completionTimeout: 0
            ) { [weak self] status, _ in
                withExtendedLifetime(buffer) {}
                self?.releaseOutSlot()
                if status != kIOReturnSuccess, status != Int32(kIOReturnAborted) {
                    LogManager.shared.log(String(
                        format: "AOA: OUT transfer failed (0x%08X)",
                        UInt32(bitPattern: status)
                    ))
                }
            }
        } catch {
            releaseOutSlot()
            LogManager.shared.log("AOA: OUT enqueue failed — \(error)")
        }
    }

    /// The Android accessory driver's read request size; a transfer this long completes
    /// a device read without any terminating short packet.
    private static let deviceReadSize = 16_384

    private func acquireOutSlot() -> Bool {
        outCondition.lock()
        defer { outCondition.unlock() }
        while !outClosed, outInFlight >= Self.maxOutTransfersInFlight {
            outCondition.wait(until: Date().addingTimeInterval(0.25))
        }
        guard !outClosed else { return false }
        outInFlight += 1
        return true
    }

    private func releaseOutSlot() {
        outCondition.lock()
        if outInFlight > 0 { outInFlight -= 1 }
        outCondition.broadcast()
        outCondition.unlock()
    }

    // MARK: - USB → local client

    private func startInboundPump() {
        enqueueInboundTransfer()
        enqueueInboundTransfer()
    }

    private func enqueueInboundTransfer() {
        guard let pipe = currentInboundPipe(), isRunning else { return }
        guard let buffer = usbBuffer(capacity: Self.inboundTransferSize) else {
            LogManager.shared.log("AOA: could not allocate a USB read buffer")
            return
        }

        do {
            try pipe.enqueueIORequest(with: buffer, completionTimeout: 0) { [weak self] status, transferred in
                guard let self else { return }
                if status == kIOReturnSuccess {
                    self.inQueue.async {
                        self.handleInboundTransfer(buffer: buffer, count: transferred)
                    }
                } else if status == Int32(kIOReturnAborted) {
                    // Teardown aborted the request; nothing to do.
                } else {
                    LogManager.shared.log(String(
                        format: "AOA: IN transfer failed (0x%08X)",
                        UInt32(bitPattern: status)
                    ))
                    if self.isRunning {
                        self.inQueue.asyncAfter(deadline: .now() + 0.1) {
                            self.enqueueInboundTransfer()
                        }
                    }
                }
            }
        } catch {
            LogManager.shared.log("AOA: IN enqueue failed — \(error)")
        }
    }

    /// Runs on `inQueue`.
    private func handleInboundTransfer(buffer: NSMutableData, count: Int) {
        guard isRunning else { return }

        if count > 0 {
            parser.append(UnsafeRawBufferPointer(start: buffer.bytes, count: count))
            processInboundFrames()
        }

        // Keep two transfers queued: this completion re-arms one of them.
        if isRunning {
            enqueueInboundTransfer()
        }
    }

    /// Runs on `inQueue`. Framing errors resync in place; they never tear the
    /// link down.
    private func processInboundFrames() {
        while let frame = parser.next() {
            let skipped = parser.takeSkippedBytes()
            if skipped > 0 {
                LogManager.shared.log("AOA: resynced after \(skipped) bytes")
            }
            handleFrame(frame)
        }
    }

    /// Runs on `inQueue`.
    private func handleFrame(_ frame: AOAFrameParser.Frame) {
        let payload = frame.payload

        switch frame.type {
        case .data:
            guard let connection = currentClient() else { return }
            guard acquireSendSlot() else { return }
            connection.send(content: payload, completion: .contentProcessed { [weak self] error in
                self?.releaseSendSlot()
                if let error {
                    LogManager.shared.log("AOA: local client write failed — \(error)")
                }
            })

        case .close:
            LogManager.shared.log("AOA: peer closed the session")
            lock.lock()
            let connection = client
            client = nil
            lock.unlock()
            connection?.cancel()
            parser.reset()

        case .ping:
            sendFrame(.pong, payload: payload)

        case .pong:
            handlePong(payload)

        case .hello:
            handleHello()

        case .open:
            LogManager.shared.log("AOA: unexpected OPEN from the accessory — ignoring")
        }
    }

    private func acquireSendSlot() -> Bool {
        sendCondition.lock()
        defer { sendCondition.unlock() }
        while !sendClosed, pendingClientWrites >= Self.maxPendingClientWrites {
            sendCondition.wait(until: Date().addingTimeInterval(0.25))
        }
        guard !sendClosed else { return false }
        pendingClientWrites += 1
        return true
    }

    private func releaseSendSlot() {
        sendCondition.lock()
        if pendingClientWrites > 0 { pendingClientWrites -= 1 }
        sendCondition.broadcast()
        sendCondition.unlock()
    }

    // MARK: - Link health

    private func startPingTimer() {
        let timer = DispatchSource.makeTimerSource(queue: pingQueue)
        // The Tab answers a PING with HELLO while it has no session, so the
        // fast cadence is also the recovery poll until the handshake lands.
        timer.schedule(
            deadline: .now() + Self.fastPingInterval,
            repeating: Self.fastPingInterval
        )
        timer.setEventHandler { [weak self] in
            self?.pingTick()
        }
        lock.lock()
        guard running else {
            lock.unlock()
            return
        }
        pingTimer?.cancel()
        pingTimer = timer
        lock.unlock()
        timer.resume()
    }

    private func pingTick() {
        guard isRunning else { return }
        sendPing()

        // Contract: 500 ms until the first HELLO, then every 2 s.
        lock.lock()
        let hello = helloReceived
        let timer = pingTimer
        lock.unlock()
        if hello {
            timer?.schedule(
                deadline: .now() + Self.slowPingInterval,
                repeating: Self.slowPingInterval
            )
        }
    }

    private func sendPing() {
        var payload = Data(capacity: 8)
        var stamp = DispatchTime.now().uptimeNanoseconds.bigEndian
        withUnsafeBytes(of: &stamp) { payload.append(contentsOf: $0) }
        sendFrame(.ping, payload: payload)
    }

    private func handlePong(_ payload: Data) {
        guard payload.count >= 8 else { return }
        var sent: UInt64 = 0
        for byte in payload.prefix(8) {
            sent = (sent << 8) | UInt64(byte)
        }
        let now = DispatchTime.now().uptimeNanoseconds
        guard now >= sent else { return }
        let milliseconds = Double(now - sent) / 1_000_000

        lock.lock()
        let shouldLog = now &- lastRTTLogNs >= 10_000_000_000
        if shouldLog { lastRTTLogNs = now }
        lock.unlock()

        if shouldLog {
            LogManager.shared.log(String(format: "AOA: link rtt %.1f ms", milliseconds))
        }
    }

    // MARK: - Detach

    private func accessoryDetached() {
        LogManager.shared.log("AOA: accessory detached")
        teardown(reason: "accessory detached")
    }

    // MARK: - Framing

    private static func encode(_ type: AOAFrameType, payload: Data = Data()) -> Data {
        let length = UInt32(payload.count)
        var frame = Data(capacity: AOAFrameParser.headerSize + payload.count)
        frame.append(AOAFrameParser.magic)
        frame.append(type.rawValue)
        frame.append(UInt8((length >> 24) & 0xFF))
        frame.append(UInt8((length >> 16) & 0xFF))
        frame.append(UInt8((length >> 8) & 0xFF))
        frame.append(UInt8(length & 0xFF))
        frame.append(payload)
        return frame
    }
}

/// Lets exactly one of the two startup racers (bring-up or watchdog) finish.
private final class AOADecisionGate {
    private let lock = NSLock()
    private var decided = false

    func claim() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard !decided else { return false }
        decided = true
        return true
    }
}

private final class AOABoolFlag {
    var value = false
}
