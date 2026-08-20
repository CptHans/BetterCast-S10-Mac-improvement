import Foundation
import ScreenCaptureKit
import CoreMedia
import CoreGraphics
import CoreVideo

class ScreenRecorder: NSObject, SCStreamOutput, SCStreamDelegate {
    private var stream: SCStream?
    private var videoEncoder: VideoEncoder?
    private var targetDisplayID: CGDirectDisplayID?
    var audioEncoder: AudioEncoder?
    var captureAudio: Bool = false

    private var width: Int
    private var height: Int
    private var captureFPS: Int32
    private let colorDepth: ColorDepth
    private let useNV12Capture: Bool
    private let useDedicatedCaptureQueue: Bool
    private let wideColorGamut: Bool
    private let hdrEnabled: Bool
    private let screenSampleQueue: DispatchQueue?
    private let audioSampleQueue: DispatchQueue?
    var onCaptureFPSUpdate: ((Double) -> Void)?
    private let captureMetricsLock = NSLock()
    private var captureMetricStartTimeNs: UInt64?
    private var captureMetricFrameCount = 0

    init(videoEncoder: VideoEncoder, targetDisplayID: CGDirectDisplayID? = nil, width: Int = 1920, height: Int = 1080, captureFPS: Int32 = 120, colorDepth: ColorDepth = .tenBit, useNV12Capture: Bool = false, useDedicatedCaptureQueue: Bool = false, wideColorGamut: Bool = false, hdrEnabled: Bool = false) {
        self.videoEncoder = videoEncoder
        self.targetDisplayID = targetDisplayID
        self.width = width
        self.height = height
        self.captureFPS = captureFPS
        self.colorDepth = colorDepth
        self.useNV12Capture = useNV12Capture && colorDepth == .eightBit
        self.useDedicatedCaptureQueue = useDedicatedCaptureQueue
        self.wideColorGamut = wideColorGamut
        self.hdrEnabled = hdrEnabled
        if useDedicatedCaptureQueue {
            self.screenSampleQueue = DispatchQueue(label: "com.bettercast.sender.screen-capture", qos: .userInitiated)
            self.audioSampleQueue = DispatchQueue(label: "com.bettercast.sender.audio-capture", qos: .userInitiated)
        } else {
            self.screenSampleQueue = nil
            self.audioSampleQueue = nil
        }
        super.init()
    }
    
    func startCapture() async {
        do {
            // Retry logic for Virtual Display availability (Race condition fix)
            var display: SCDisplay?
            
            if let targetID = targetDisplayID {
                LogManager.shared.log("ScreenRecorder: Searching for target display \(targetID)...")
                for i in 0..<10 { // Retry 10 times (2 seconds max)
                    let content = try await SCShareableContent.current
                    if let match = content.displays.first(where: { $0.displayID == targetID }) {
                        display = match
                        LogManager.shared.log("ScreenRecorder: Found target display on attempt \(i+1)")
                        break
                    }
                    try await Task.sleep(nanoseconds: 200_000_000) // 200ms
                }
                
                if display == nil {
                    LogManager.shared.log("ScreenRecorder: Target display \(targetID) NOT found after retries. Falling back to Main.")
                }
            }
            
            // Fallback to Main Display explicitly if target not found or not specified
            if display == nil {
                 let content = try await SCShareableContent.current
                 // Use CGMainDisplayID to ensure we get the primary screen, not just 'first'
                 let mainID = CGMainDisplayID()
                 display = content.displays.first { $0.displayID == mainID }
                 
                 // Ultimate fallback
                 if display == nil { display = content.displays.first }
            }
            
            guard let display = display else {
                LogManager.shared.log("ScreenRecorder: No display found")
                return
            }
            
            let filter = SCContentFilter(display: display, excludingWindows: [])
            
            let config: SCStreamConfiguration
            let effectiveHDREnabled: Bool
            if hdrEnabled {
                if #available(macOS 15.0, *) {
                    config = SCStreamConfiguration(preset: .captureHDRStreamCanonicalDisplay)
                    effectiveHDREnabled = true
                } else {
                    config = SCStreamConfiguration()
                    effectiveHDREnabled = false
                }
            } else {
                config = SCStreamConfiguration()
                effectiveHDREnabled = false
            }
            config.width = width
            config.height = height
            config.minimumFrameInterval = CMTime(value: 1, timescale: captureFPS)
            config.queueDepth = 2
            config.capturesAudio = captureAudio
            if effectiveHDREnabled {
                config.pixelFormat = kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
                config.colorSpaceName = CGColorSpace.itur_2020_PQ
                config.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_2020
            } else {
                config.pixelFormat = colorDepth == .eightBit
                    ? (useNV12Capture ? kCVPixelFormatType_420YpCbCr8BiPlanarFullRange : kCVPixelFormatType_32BGRA)
                    : kCVPixelFormatType_ARGB2101010LEPacked
                if wideColorGamut {
                    config.colorSpaceName = CGColorSpace.itur_2020
                    if useNV12Capture {
                        config.colorMatrix = kCVImageBufferYCbCrMatrix_ITU_R_2020
                    }
                }
            }
            let captureFormat: String
            let streamMode: String
            if effectiveHDREnabled {
                captureFormat = "x420 (420YpCbCr10BiPlanarVideoRange)"
                streamMode = "HDR BT.2020 PQ"
            } else {
                captureFormat = colorDepth == .eightBit
                    ? (useNV12Capture ? "NV12 (420YpCbCr8BiPlanarFullRange)" : "32BGRA")
                    : "ARGB2101010LEPacked (l10r)"
                streamMode = wideColorGamut ? "Wide BT.2020 SDR" : "BT.709/default"
            }
            LogManager.shared.log("ScreenRecorder: Capture format: \(captureFormat), \(colorDepth.label), mode: \(streamMode), actual pixel format: \(config.pixelFormat)")

            let stream = SCStream(filter: filter, configuration: config, delegate: self)
            let screenQueue = screenSampleQueue ?? .global(qos: .userInitiated)
            try stream.addStreamOutput(self, type: .screen, sampleHandlerQueue: screenQueue)
            if captureAudio {
                let audioQueue = audioSampleQueue ?? .global(qos: .userInitiated)
                try stream.addStreamOutput(self, type: .audio, sampleHandlerQueue: audioQueue)
                LogManager.shared.log("ScreenRecorder: Audio capture enabled")
            }
            
            try await stream.startCapture()
            self.stream = stream
            LogManager.shared.log("ScreenRecorder: Started capture for display \(display.displayID)")

        } catch {
            LogManager.shared.log("ScreenRecorder: Failed to start capture: \(error.localizedDescription)")
            
            if let scError = error as? SCStreamError, scError.code == .userDeclined {
                 LogManager.shared.log("ScreenRecorder: PERMISSION DENIED. Go to System Settings > Privacy > Screen Recording")
            }
        }
    }
    
    func stopCapture() {
        Task {
            try? await stream?.stopCapture()
            stream = nil
        }
    }
    
    // SCStreamOutput
    private var frameCount = 0
    private var audioFrameCount = 0
    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        switch type {
        case .screen:
            frameCount += 1
            let now = DispatchTime.now().uptimeNanoseconds
            var measuredFPS: Double?
            captureMetricsLock.lock()
            if let startTime = captureMetricStartTimeNs {
                captureMetricFrameCount += 1
                let elapsed = now - startTime
                if elapsed >= 1_000_000_000 {
                    measuredFPS = Double(captureMetricFrameCount) * 1_000_000_000 / Double(elapsed)
                    captureMetricStartTimeNs = now
                    captureMetricFrameCount = 0
                }
            } else {
                captureMetricStartTimeNs = now
                captureMetricFrameCount = 1
            }
            captureMetricsLock.unlock()

            if let measuredFPS {
                onCaptureFPSUpdate?(measuredFPS)
            }

            if frameCount % 300 == 0 {
                LogManager.shared.log("ScreenRecorder: Captured frame \(frameCount)")
            }
            videoEncoder?.encode(sampleBuffer: sampleBuffer)

        case .audio:
            audioFrameCount += 1
            if audioFrameCount % 200 == 1 {
                LogManager.shared.log("ScreenRecorder: Audio frame \(audioFrameCount)")
            }
            audioEncoder?.encode(sampleBuffer: sampleBuffer)

        @unknown default:
            break
        }
    }
    
    // SCStreamDelegate
    func stream(_ stream: SCStream, didStopWithError error: Error) {
        LogManager.shared.log("ScreenRecorder: Stream stopped with error: \(error.localizedDescription)")
    }
}
