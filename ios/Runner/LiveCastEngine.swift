import AVFoundation
import UIKit
import VideoToolbox
import AudioToolbox
import CoreGraphics

/// Lõi iOS: camera -> overlay -> H.264 -> RTMP out; RTMP in -> decode -> hiển thị.
final class LiveCastEngine: NSObject {

    // Trạng thái đẩy ra UI
    var onStats: (([String: Any]) -> Void)?
    var onLog: ((String) -> Void)?

    private let session = AVCaptureSession()
    private let videoOutput = AVCaptureVideoDataOutput()
    private let audioOutput = AVCaptureAudioDataOutput()
    private let sessionQueue = DispatchQueue(label: "livecast.session")
    private var videoInput: AVCaptureDeviceInput?
    private var currentPosition: AVCaptureDevice.Position = .back

    let displayLayer = AVSampleBufferDisplayLayer()
    private let overlayView = OverlayUIView()

    private var compression: VTCompressionSession?
    private var publisher: RtmpPublisher?
    private var server: RtmpServer?
    private var decompression: VTDecompressionSession?

    private var width = 1280
    private var height = 720
    private var fps = 30
    private var bitrate = 2_500_000
    private var audioBitrate = 128_000
    private var frameIndex: Int64 = 0
    private var startedAt = Date()
    private var streamStartedAt: Date?
    private var bytesOut = 0
    private var overlaySpec = OverlaySpec()
    private var videoEncoderReady = false
    private var reusableFormat: CMFormatDescription?

    private(set) var streaming = false
    private(set) var previewing = false
    private(set) var serverRunning = false
    private(set) var serverClients = 0
    private(set) var lastError: String?
    private(set) var source = "cam"

    // MARK: - Public

    func makeView() -> UIView {
        let container = UIView()
        container.backgroundColor = .black
        displayLayer.frame = container.bounds
        displayLayer.videoGravity = .resizeAspectFill
        container.layer.addSublayer(displayLayer)
        overlayView.frame = container.bounds
        overlayView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        overlayView.isUserInteractionEnabled = false
        container.addSubview(overlayView)
        return container
    }

    func applyOverlay(json: String) {
        overlaySpec = OverlaySpec(json: json)
        overlayView.spec = overlaySpec
        overlayView.render()
    }

    func startPreview(sourceKey: String) -> Bool {
        source = sourceKey
        if sourceKey == "rtmp" {
            return startIngestPreview()
        }
        return startCamera()
    }

    func stopPreview() {
        sessionQueue.async {
            if self.session.isRunning { self.session.stopRunning() }
            self.previewing = false
            self.pushStats()
        }
    }

    func switchCamera() {
        sessionQueue.async {
            let next: AVCaptureDevice.Position = self.currentPosition == .back ? .front : .back
            guard let device = Self.captureDevice(next) else { return }
            guard let input = try? AVCaptureDeviceInput(device: device) else { return }
            self.session.beginConfiguration()
            if let old = self.videoInput { self.session.removeInput(old) }
            if self.session.canAddInput(input) {
                self.session.addInput(input)
                self.videoInput = input
                self.currentPosition = next
            } else if let old = self.videoInput {
                self.session.addInput(old)
            }
            self.session.commitConfiguration()
        }
    }

    func startStream(config: [String: Any]) -> Bool {
        width = (config["width"] as? Int) ?? 1280
        height = (config["height"] as? Int) ?? 720
        fps = (config["fps"] as? Int) ?? 30
        bitrate = (config["videoBitrate"] as? Int) ?? 2_500_000
        audioBitrate = (config["audioBitrate"] as? Int) ?? 128_000
        let url = (config["streamUrl"] as? String) ?? ""
        guard !url.isEmpty else {
            lastError = "Chưa có địa chỉ RTMP"
            pushStats()
            return false
        }
        let landscape = (config["orientation"] as? String) == "landscape"
        let encWidth = landscape ? width : height
        let encHeight = landscape ? height : width

        guard setupCompression(width: encWidth, height: encHeight) else {
            lastError = "Không tạo được bộ mã hoá H.264"
            pushStats()
            return false
        }
        let pub = RtmpPublisher(url: url) { [weak self] msg in self?.onLog?(msg) }
        guard pub.connect() else {
            lastError = "Không kết nối được máy chủ RTMP"
            pushStats()
            return false
        }
        publisher = pub
        pub.sendMetadata(width: encWidth, height: encHeight, fps: fps,
                         videoBitrate: bitrate, audioBitrate: audioBitrate)
        streaming = true
        streamStartedAt = Date()
        bytesOut = 0
        pushStats()
        return true
    }

    func stopStream() {
        streaming = false
        publisher?.close()
        publisher = nil
        if let c = compression {
            VTCompressionSessionCompleteFrames(c, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(c)
        }
        compression = nil
        videoEncoderReady = false
        streamStartedAt = nil
        pushStats()
    }

    func startServer(port: Int) -> Bool {
        if serverRunning { return true }
        let s = RtmpServer(port: port, listener: self) { [weak self] msg in self?.onLog?(msg) }
        guard s.start() else { return false }
        server = s
        serverRunning = true
        pushStats()
        return true
    }

    func stopServer() {
        server?.stop()
        server = nil
        serverRunning = false
        serverClients = 0
        pushStats()
    }

    // MARK: - Camera

    private static func captureDevice(_ position: AVCaptureDevice.Position) -> AVCaptureDevice? {
        AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInWideAngleCamera, .externalUnknown],
            mediaType: .video,
            position: position
        ).devices.first
    }

    private func startCamera() -> Bool {
        sessionQueue.async {
            if self.session.inputs.isEmpty {
                self.session.beginConfiguration()
                self.session.sessionPreset = .hd1280x720
                if let device = Self.captureDevice(.back),
                   let input = try? AVCaptureDeviceInput(device: device),
                   self.session.canAddInput(input) {
                    self.session.addInput(input)
                    self.videoInput = input
                }
                self.videoOutput.videoSettings = [
                    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
                ]
                self.videoOutput.alwaysDiscardsLateVideoFrames = true
                self.videoOutput.setSampleBufferDelegate(self, queue: DispatchQueue(label: "livecast.video"))
                if self.session.canAddOutput(self.videoOutput) {
                    self.session.addOutput(self.videoOutput)
                }
                if self.session.canAddOutput(self.audioOutput) {
                    self.session.addOutput(self.audioOutput)
                    self.audioOutput.setSampleBufferDelegate(self, queue: DispatchQueue(label: "livecast.audio"))
                }
                self.session.commitConfiguration()
            }
            if !self.session.isRunning { self.session.startRunning() }
            self.previewing = true
            self.pushStats()
        }
        return true
    }

    // MARK: - Compression

    private func setupCompression(width: Int, height: Int) -> Bool {
        if let c = compression { VTCompressionSessionInvalidate(c); compression = nil }
        var session: VTCompressionSession?
        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: Int32(width),
            height: Int32(height),
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: nil,
            refcon: nil,
            compressionSessionOut: &session
        )
        guard status == noErr, let s = session else { return false }
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ProfileLevel,
                             value: kVTProfileLevel_H264_Baseline_AutoLevel)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrate as CFNumber)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFNumber)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: (fps * 2) as CFNumber)
        let handler: VTCompressionOutputHandler = { [weak self] status, flags, sampleBuffer in
            guard let self = self, status == noErr, let sb = sampleBuffer else { return }
            self.handleEncoded(sb, flags: flags)
        }
        var callback = VTCompressionOutputCallbackRecord(
            outputCallback: { refcon, _, status, flags, sampleBuffer in
                guard let refcon = refcon else { return }
                let engine = Unmanaged<LiveCastEngine>.fromOpaque(refcon).takeUnretainedValue()
                if status == noErr, let sb = sampleBuffer {
                    engine.handleEncoded(sb, flags: flags)
                }
            },
            outputRefcon: Unmanaged.passUnretained(self).toOpaque()
        )
        VTCompressionSessionSetOutputCallback(s, &callback)
        _ = handler
        compression = s
        videoEncoderReady = true
        return true
    }

    private func handleEncoded(_ sampleBuffer: CMSampleBuffer, flags: VTEncodeInfoFlags) {
        guard streaming, let publisher = publisher else { return }
        if let fmt = CMSampleBufferGetFormatDescription(sampleBuffer) {
            var spsPointer: UnsafePointer<UInt8>?
            var spsSize = 0
            var ppsPointer: UnsafePointer<UInt8>?
            var ppsSize = 0
            var count = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                fmt, parameterSetIndex: 0, parameterSetPointerOut: &spsPointer,
                parameterSetSizeOut: &spsSize, parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil)
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                fmt, parameterSetIndex: 1, parameterSetPointerOut: &ppsPointer,
                parameterSetSizeOut: &ppsSize, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
            if let spsP = spsPointer, let ppsP = ppsPointer, reusableFormat == nil {
                reusableFormat = fmt
                let sps = Data(bytes: spsP, count: spsSize)
                let pps = Data(bytes: ppsP, count: ppsSize)
                publisher.sendVideoConfig(sps: sps, pps: pps)
            }
        }
        guard let block = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }
        var length = 0
        var pointer: UnsafeMutablePointer<Int8>?
        CMBlockBufferGetDataPointer(block, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &length, dataPointerOut: &pointer)
        guard let p = pointer else { return }
        let data = Data(bytes: p, count: length)
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let ptsUs = Int64(CMTimeGetSeconds(pts) * 1_000_000)
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]]
        let notSync = attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false
        bytesOut += data.count
        publisher.sendVideo(data, keyframe: !notSync, ptsUs: ptsUs)
    }

    private func pushPixelBuffer(_ buffer: CVPixelBuffer) {
        guard videoEncoderReady, let c = compression else { return }
        drawOverlay(into: buffer)
        let pts = CMClockGetTime(CMClockGetHostTimeClock())
        frameIndex += 1
        VTCompressionSessionEncodeFrame(c, imageBuffer: buffer, presentationTimeStamp: pts,
                                       duration: .invalid, frameProperties: nil, sourceFrameRefcon: nil,
                                       infoFlagsOut: nil)
        display(buffer, pts: pts)
    }

    private func display(_ buffer: CVPixelBuffer, pts: CMTime) {
        var format: CMFormatDescription?
        CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault,
                                                     imageBuffer: buffer, formatDescriptionOut: &format)
        guard let fmt = format else { return }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: pts, decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault, imageBuffer: buffer,
                                                 formatDescription: fmt, sampleTiming: &timing,
                                                 sampleBufferOut: &sample)
        guard let sb = sample else { return }
        DispatchQueue.main.async {
            if self.displayLayer.status == .failed { self.displayLayer.flush() }
            self.displayLayer.enqueue(sb)
        }
    }

    // MARK: - Overlay

    private func drawOverlay(into buffer: CVPixelBuffer) {
        guard overlaySpec.hasContent else { return }
        CVPixelBufferLockBaseAddress(buffer, [])
        defer { CVPixelBufferUnlockBaseAddress(buffer, []) }
        guard let base = CVPixelBufferGetBaseAddress(buffer) else { return }
        let w = CVPixelBufferGetWidth(buffer)
        let h = CVPixelBufferGetHeight(buffer)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(buffer)
        guard let ctx = CGContext(data: base, width: w, height: h, bitsPerComponent: 8,
                                  bytesPerRow: bytesPerRow,
                                  space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue |
                                    CGBitmapInfo.byteOrder32Little.rawValue) else { return }
        overlaySpec.draw(in: ctx, width: CGFloat(w), height: CGFloat(h))
    }

    // MARK: - Ingest preview

    private func startIngestPreview() -> Bool {
        if !startServer(port: overlaySpec.ingestPort) { return false }
        previewing = true
        pushStats()
        return true
    }

    private func configureDecompression(sps: Data, pps: Data) {
        var format: CMFormatDescription?
        sps.withUnsafeBytes { spsRaw in
            pps.withUnsafeBytes { ppsRaw in
                let pointers: [UnsafePointer<UInt8>] = [
                    spsRaw.bindMemory(to: UInt8.self).baseAddress!,
                    ppsRaw.bindMemory(to: UInt8.self).baseAddress!
                ]
                let sizes = [sps.count, pps.count]
                CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault, parameterSetCount: 2,
                    parameterSetPointers: pointers, parameterSetSizes: sizes,
                    nalUnitHeaderLength: 4, formatDescriptionOut: &format)
            }
        }
        guard let fmt = format else { return }
        reusableFormat = fmt
        if let d = decompression { VTDecompressionSessionInvalidate(d) }
        var session: VTDecompressionSession?
        let attrs: [String: Any] = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        let status = VTDecompressionSessionCreate(allocator: kCFAllocatorDefault,
                                                 formatDescription: fmt,
                                                 decoderSpecification: nil,
                                                 imageBufferAttributes: attrs as CFDictionary,
                                                 outputCallback: nil,
                                                 decompressionSessionOut: &session)
        if status == noErr { decompression = session }
        if let publisher = publisher {
            publisher.sendVideoConfig(sps: sps, pps: pps)
        }
    }

    private func decodeFrame(_ avcc: Data, ptsMs: Int) {
        guard let session = decompression, let fmt = reusableFormat else { return }
        var blockBuffer: CMBlockBuffer?
        let bytes = [UInt8](avcc)
        var mutable = bytes
        let status = mutable.withUnsafeMutableBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            return CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault,
                                                      memoryBlock: base, blockLength: bytes.count,
                                                      blockAllocator: kCFAllocatorNull,
                                                      customBlockSource: nil, offsetToData: 0,
                                                      dataLength: bytes.count, flags: 0,
                                                      blockBufferOut: &blockBuffer)
        }
        guard status == noErr, let bb = blockBuffer else { return }
        var timing = CMSampleTimingInfo(
            duration: CMTime(value: 1, timescale: CMTimeScale(fps)),
            presentationTimeStamp: CMTime(value: CMTimeValue(ptsMs), timescale: 1000),
            decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: bb,
                                  formatDescription: fmt, sampleCount: 1,
                                  sampleTimingEntryCount: 1, sampleTimingArray: &timing,
                                  sampleSizeEntryCount: 1, sampleSizeArray: [bytes.count],
                                  sampleBufferOut: &sample)
        guard let sb = sample else { return }
        VTDecompressionSessionDecodeFrame(session, sampleBuffer: sb, flags: [._EnableAsynchronousDecompression],
                                          infoFlagsOut: nil) { [weak self] status, _, imageBuffer, pts, _ in
            guard let self = self, status == noErr, let pb = imageBuffer else { return }
            self.display(pb, pts: pts)
        }
    }

    // MARK: - Stats

    func pushStats() {
        let seconds: Int
        if let start = streamStartedAt {
            seconds = Int(Date().timeIntervalSince(start))
        } else {
            seconds = 0
        }
        let kbps = seconds > 0 ? (bytesOut * 8 / 1000) / max(seconds, 1) : 0
        let stats: [String: Any] = [
            "previewing": previewing,
            "streaming": streaming,
            "recording": false,
            "serverRunning": serverRunning,
            "serverClients": serverClients,
            "bitrateKbps": kbps,
            "seconds": seconds,
            "error": lastError as Any,
            "framesIn": serverClients,
            "source": source
        ]
        onStats?(stats)
    }
}

extension LiveCastEngine: AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        if output == videoOutput {
            guard let buffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
            pushPixelBuffer(buffer)
        }
    }
}

extension LiveCastEngine: RtmpServer.Listener {
    func publishStarted() {
        serverClients = 1
        pushStats()
    }

    func publishStopped() {
        serverClients = 0
        pushStats()
    }

    func videoConfig(sps: Data, pps: Data) {
        configureDecompression(sps: sps, pps: pps)
    }

    func videoFrame(_ data: Data, keyframe: Bool, ptsMs: Int) {
        decodeFrame(data, ptsMs: ptsMs)
    }

    func audioConfig(_ asc: Data) {}

    func audioFrame(_ data: Data, ptsMs: Int) {}
}

/// Lớp CALayer hiển thị overlay khi preview (chỉ để canh vị trí trên màn hình).
final class OverlayUIView: UIView {
    var spec = OverlaySpec()
    override func draw(_ rect: CGRect) {
        guard let ctx = UIGraphicsGetCurrentContext() else { return }
        spec.draw(in: ctx, width: bounds.width, height: bounds.height)
    }
    func render() { setNeedsDisplay() }
}
