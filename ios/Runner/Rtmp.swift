import Foundation
import Darwin

// MARK: - AMF0

final class Amf0Writer {
    private(set) var data = Data()

    func writeString(_ s: String) {
        data.append(0x02)
        let bytes = Array(s.utf8)
        data.append(UInt8((bytes.count >> 8) & 0xFF))
        data.append(UInt8(bytes.count & 0xFF))
        data.append(contentsOf: bytes)
    }

    func writeNumber(_ d: Double) {
        data.append(0x00)
        var bits = d.bitPattern.bigEndian
        withUnsafeBytes(of: &bits) { data.append(contentsOf: $0) }
    }

    func writeBool(_ v: Bool) { data.append(0x01); data.append(v ? 1 : 0) }
    func writeNull() { data.append(0x05) }
    func startObject() { data.append(0x03) }
    func endObject() { data.append(0x00); data.append(0x00); data.append(0x09) }

    func writeProperty(_ name: String, _ value: Any?) {
        let bytes = Array(name.utf8)
        data.append(UInt8((bytes.count >> 8) & 0xFF))
        data.append(UInt8(bytes.count & 0xFF))
        data.append(contentsOf: bytes)
        writeValue(value)
    }

    func writeValue(_ v: Any?) {
        switch v {
        case nil: writeNull()
        case let s as String: writeString(s)
        case let b as Bool: writeBool(b)
        case let i as Int: writeNumber(Double(i))
        case let d as Double: writeNumber(d)
        case let m as [String: Any?]:
            startObject()
            for (k, val) in m { writeProperty(k, val) }
            endObject()
        default: writeString("\(v!)")
        }
    }
}

struct Amf0Reader {
    let bytes: [UInt8]
    var pos: Int = 0

    var isAtEnd: Bool { pos >= bytes.count }

    mutating func readValue() -> Any? {
        guard pos < bytes.count else { return nil }
        let marker = bytes[pos]; pos += 1
        switch marker {
        case 0x00:
            guard pos + 8 <= bytes.count else { return nil }
            var bits: UInt64 = 0
            for i in 0..<8 { bits = (bits << 8) | UInt64(bytes[pos + i]) }
            pos += 8
            return Double(bitPattern: bits)
        case 0x01:
            guard pos < bytes.count else { return nil }
            let v = bytes[pos] != 0; pos += 1
            return v
        case 0x02, 0x0C:
            return readString()
        case 0x03:
            return readObject()
        case 0x05, 0x06:
            return nil
        case 0x08:
            pos += 4
            return readObject()
        case 0x0A:
            guard pos + 4 <= bytes.count else { return nil }
            var n: Int = 0
            for i in 0..<4 { n = (n << 8) | Int(bytes[pos + i]) }
            pos += 4
            var arr: [Any?] = []
            for _ in 0..<n { arr.append(readValue()) }
            return arr
        default:
            pos = bytes.count
            return nil
        }
    }

    mutating func readString() -> String? {
        guard pos + 2 <= bytes.count else { return nil }
        let len = (Int(bytes[pos]) << 8) | Int(bytes[pos + 1])
        pos += 2
        guard pos + len <= bytes.count else { return nil }
        let s = String(bytes: bytes[pos..<(pos + len)], encoding: .utf8)
        pos += len
        return s
    }

    mutating func readObject() -> [String: Any?] {
        var dict: [String: Any?] = [:]
        while pos + 2 <= bytes.count {
            let len = (Int(bytes[pos]) << 8) | Int(bytes[pos + 1])
            pos += 2
            if len == 0 {
                if pos < bytes.count && bytes[pos] == 0x09 { pos += 1 }
                break
            }
            guard pos + len <= bytes.count else { break }
            let key = String(bytes: bytes[pos..<(pos + len)], encoding: .utf8) ?? ""
            pos += len
            dict[key] = readValue()
        }
        return dict
    }
}

// MARK: - Socket tiện dụng

final class TcpSocket {
    private(set) var fd: Int32 = -1

    init() {}

    func connect(host: String, port: UInt16, timeout: Int = 8) -> Bool {
        var hints = addrinfo(ai_flags: 0, ai_family: AF_INET, ai_socktype: SOCK_STREAM, ai_protocol: 0,
                             ai_addrlen: 0, ai_canonname: nil, ai_addr: nil, ai_next: nil)
        var result: UnsafeMutablePointer<addrinfo>?
        let status = getaddrinfo(host, String(port), &hints, &result)
        guard status == 0, let info = result else { return false }
        defer { freeaddrinfo(result) }
        let s = socket(info.pointee.ai_family, info.pointee.ai_socktype, info.pointee.ai_protocol)
        if s < 0 { return false }
        var tv = timeval(tv_sec: timeout, tv_usec: 0)
        setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        var one: Int32 = 1
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        if Darwin.connect(s, info.pointee.ai_addr, info.pointee.ai_addrlen) != 0 {
            close(s)
            return false
        }
        fd = s
        return true
    }

    func write(_ data: Data) {
        guard fd >= 0 else { return }
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            var sent = 0
            let total = raw.count
            while sent < total {
                let n = Darwin.send(fd, base.advanced(by: sent), total - sent, 0)
                if n <= 0 { return }
                sent += n
            }
        }
    }

    func readExact(_ count: Int) -> Data? {
        guard fd >= 0, count > 0 else { return nil }
        var buffer = [UInt8](repeating: 0, count: count)
        var got = 0
        while got < count {
            let n = buffer.withUnsafeMutableBytes { raw -> Int in
                guard let base = raw.baseAddress else { return -1 }
                return Darwin.recv(fd, base.advanced(by: got), count - got, 0)
            }
            if n <= 0 { return nil }
            got += n
        }
        return Data(buffer)
    }

    func readByte() -> UInt8? {
        var b: UInt8 = 0
        let n = Darwin.recv(fd, &b, 1, 0)
        return n == 1 ? b : nil
    }

    func setTimeout(_ seconds: Int) {
        guard fd >= 0 else { return }
        var tv = timeval(tv_sec: seconds, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
    }

    func replace(fd: Int32) {
        self.fd = fd
    }

    func closeSocket() {
        if fd >= 0 { close(fd) }
        fd = -1
    }
}

// MARK: - Chunk reader / writer

struct RtmpMessage {
    let csid: Int
    let type: Int
    let streamId: Int
    let timestamp: Int
    let payload: Data
}

final class RtmpChunkReader {
    private let sock: TcpSocket
    private var chunkSize = 128
    private var partial: [Int: (ts: Int, length: Int, type: Int, streamId: Int, delta: Int, ext: Bool)] = [:]
    private var acc: [Int: Data] = [:]

    init(socket: TcpSocket) { self.sock = socket }

    func applyChunkSize(_ size: Int) { if size > 0 { chunkSize = size } }

    func readMessage() -> RtmpMessage? {
        while true {
            guard let b0 = sock.readByte() else { return nil }
            let fmt = Int((b0 >> 6) & 0x03)
            var csid = Int(b0 & 0x3F)
            if csid == 0 {
                guard let b = sock.readByte() else { return nil }
                csid = Int(b) + 64
            } else if csid == 1 {
                guard let l = sock.readByte(), let h = sock.readByte() else { return nil }
                csid = Int(l) + Int(h) * 256 + 64
            }
            var p = partial[csid] ?? (0, 0, 0, 0, 0, false)
            switch fmt {
            case 0:
                guard let t = read24(), let len = read24(), let ty = sock.readByte(),
                      let sid = read32LE() else { return nil }
                p.delta = t; p.ts = t; p.length = len; p.type = Int(ty); p.streamId = sid
                p.ext = t == 0xFFFFFF
                if p.ext { guard let ext = read32() else { return nil }; p.ts = ext }
            case 1:
                guard let d = read24(), let len = read24(), let ty = sock.readByte() else { return nil }
                p.delta = d; p.length = len; p.type = Int(ty); p.ts += d
                p.ext = d == 0xFFFFFF
                if p.ext { guard let ext = read32() else { return nil }; p.delta = ext }
            case 2:
                guard let d = read24() else { return nil }
                p.delta = d; p.ts += d
                p.ext = d == 0xFFFFFF
                if p.ext { guard let ext = read32() else { return nil }; p.delta = ext }
            default:
                if p.ext { p.ts += p.delta }
            }
            partial[csid] = p
            var buffer = acc[csid] ?? Data()
            let remaining = p.length - buffer.count
            let toRead = min(chunkSize, max(remaining, 0))
            if toRead > 0, let chunk = sock.readExact(toRead) {
                buffer.append(chunk)
            }
            acc[csid] = buffer
            if buffer.count >= p.length {
                acc[csid] = Data()
                if p.type == 1 {
                    if buffer.count >= 4 {
                        let v = (Int(buffer[0] & 0x7F) << 24) | (Int(buffer[1]) << 16) | (Int(buffer[2]) << 8) | Int(buffer[3])
                        applyChunkSize(v)
                    }
                    continue
                }
                if p.type == 5 || p.type == 6 { continue }
                return RtmpMessage(csid: csid, type: p.type, streamId: p.streamId, timestamp: p.ts, payload: buffer)
            }
            if toRead == 0 && p.length == 0 {
                return RtmpMessage(csid: csid, type: p.type, streamId: p.streamId, timestamp: p.ts, payload: Data())
            }
        }
    }

    private func read24() -> Int? {
        guard let a = sock.readByte(), let b = sock.readByte(), let c = sock.readByte() else { return nil }
        return (Int(a) << 16) | (Int(b) << 8) | Int(c)
    }

    private func read32LE() -> Int? {
        guard let a = sock.readByte(), let b = sock.readByte(), let c = sock.readByte(), let d = sock.readByte() else { return nil }
        return Int(a) | (Int(b) << 8) | (Int(c) << 16) | (Int(d) << 24)
    }

    private func read32() -> Int? {
        guard let a = sock.readByte(), let b = sock.readByte(), let c = sock.readByte(), let d = sock.readByte() else { return nil }
        return (Int(a) << 24) | (Int(b) << 16) | (Int(c) << 8) | Int(d)
    }
}

final class RtmpChunkWriter {
    private let sock: TcpSocket
    private var chunkSize = 128
    private let lock = NSLock()

    init(socket: TcpSocket) { self.sock = socket }

    func applyChunkSize(_ size: Int) { if size > 0 { chunkSize = size } }

    func writeMessage(csid: Int, type: Int, streamId: Int, timestamp: Int, payload: Data) {
        var out = Data()
        let ext = timestamp >= 0xFFFFFF
        out.append(UInt8(csid & 0x3F))
        append24(&out, ext ? 0xFFFFFF : timestamp)
        append24(&out, payload.count)
        out.append(UInt8(type & 0xFF))
        out.append(UInt8(streamId & 0xFF))
        out.append(UInt8((streamId >> 8) & 0xFF))
        out.append(UInt8((streamId >> 16) & 0xFF))
        out.append(UInt8((streamId >> 24) & 0xFF))
        if ext {
            out.append(UInt8((timestamp >> 24) & 0xFF))
            out.append(UInt8((timestamp >> 16) & 0xFF))
            out.append(UInt8((timestamp >> 8) & 0xFF))
            out.append(UInt8(timestamp & 0xFF))
        }
        var offset = 0
        var first = true
        let bytes = [UInt8](payload)
        while offset < bytes.count {
            let n = min(chunkSize, bytes.count - offset)
            if !first {
                out.append(UInt8(0xC0 | (csid & 0x3F)))
            }
            out.append(contentsOf: bytes[offset..<(offset + n)])
            offset += n
            first = false
        }
        lock.lock()
        sock.write(out)
        lock.unlock()
    }

    func writeSetChunkSize(_ size: Int) {
        var d = Data()
        d.append(UInt8((size >> 24) & 0x7F))
        d.append(UInt8((size >> 16) & 0xFF))
        d.append(UInt8((size >> 8) & 0xFF))
        d.append(UInt8(size & 0xFF))
        writeMessage(csid: 2, type: 1, streamId: 0, timestamp: 0, payload: d)
    }

    private func append24(_ data: inout Data, _ v: Int) {
        data.append(UInt8((v >> 16) & 0xFF))
        data.append(UInt8((v >> 8) & 0xFF))
        data.append(UInt8(v & 0xFF))
    }
}

enum FlvTag {
    static let audio = 8
    static let video = 9
    static let meta = 18

    static func videoPayload(keyframe: Bool, config: Bool, data: Data) -> Data {
        var out = Data()
        out.append(keyframe ? 0x17 : 0x27)
        out.append(config ? 0x00 : 0x01)
        out.append(0); out.append(0); out.append(0)
        out.append(data)
        return out
    }

    static func audioPayload(config: Bool, data: Data) -> Data {
        var out = Data()
        out.append(0xAF)
        out.append(config ? 0x00 : 0x01)
        out.append(data)
        return out
    }
}

// MARK: - Publisher

final class RtmpPublisher {
    private let url: String
    private let log: (String) -> Void
    private let socket = TcpSocket()
    private var reader: RtmpChunkReader?
    private var writer: RtmpChunkWriter?
    private var app = "live"
    private var streamKey = "live"
    private var tcUrl = ""
    private var streamId = 1
    private var keepAlive: Thread?

    private(set) var connected = false
    private var closed = false

    init(url: String, log: @escaping (String) -> Void = { _ in }) {
        self.url = url
        self.log = log
    }

    func connect() -> Bool {
        guard let parsed = Self.parse(url) else {
            log("URL RTMP không hợp lệ")
            return false
        }
        app = parsed.app; streamKey = parsed.key; tcUrl = parsed.tcUrl
        guard socket.connect(host: parsed.host, port: UInt16(parsed.port)) else {
            log("không kết nối được \(parsed.host):\(parsed.port)")
            return false
        }
        // handshake
        var c1 = Data(count: 1536)
        c1.withUnsafeMutableBytes { raw in
            if let base = raw.baseAddress { arc4random_buf(base, 1536) }
        }
        var out = Data([3])
        out.append(c1)
        socket.write(out)
        guard let s0 = socket.readExact(1), s0.count == 1,
              let s1 = socket.readExact(1536), let _ = socket.readExact(1536) else {
            log("handshake thất bại"); socket.closeSocket(); return false
        }
        _ = s0
        socket.write(s1)

        let r = RtmpChunkReader(socket: socket)
        let w = RtmpChunkWriter(socket: socket)
        reader = r; writer = w
        w.writeSetChunkSize(16384)
        r.applyChunkSize(16384)
        w.applyChunkSize(16384)

        let connectCmd = command("connect", 1.0, [[
            "app": app,
            "type": "nonprivate",
            "flashVer": "FMLE/3.0 (compatible; FMSc/1.0)",
            "tcUrl": tcUrl,
            "fpad": false,
            "capabilities": 15.0,
            "audioCodecs": 4071.0,
            "videoCodecs": 252.0,
            "videoFunction": 1.0,
            "objectEncoding": 0.0,
        ]])
        w.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0, payload: connectCmd)
        _ = waitFor("_result", timeout: 3)

        w.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0,
                       payload: command("createStream", 2.0, [nil]))
        if let res = waitFor("_result", timeout: 3) {
            let numbers = res.compactMap { $0 as? Double }
            if numbers.count >= 2 { streamId = Int(numbers[1]) }
        }

        w.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0,
                       payload: command("publish", 3.0, [nil, streamKey, "live"]))
        _ = waitFor("onStatus", timeout: 3)

        connected = true
        socket.setTimeout(0)
        keepAlive = Thread { [weak self] in
            guard let self = self, let r = self.reader else { return }
            while !self.closed {
                if r.readMessage() == nil {
                    if !self.closed { self.connected = false; self.log("mất kết nối RTMP") }
                    return
                }
            }
        }
        keepAlive?.start()
        log("đã publish \(tcUrl)/\(streamKey)")
        return true
    }

    private func command(_ name: String, _ txn: Double, _ args: [Any?]) -> Data {
        let w = Amf0Writer()
        w.writeString(name)
        w.writeNumber(txn)
        for a in args { w.writeValue(a) }
        return w.data
    }

    private func waitFor(_ needle: String, timeout: Int) -> [Any?]? {
        guard let r = reader else { return nil }
        socket.setTimeout(timeout)
        defer { socket.setTimeout(0) }
        while !closed {
            guard let msg = r.readMessage() else { return nil }
            if msg.type == 20 || msg.type == 17 {
                var amf = Amf0Reader(bytes: [UInt8](msg.payload))
                var values: [Any?] = []
                while !amf.isAtEnd {
                    guard let v = amf.readValue() else { break }
                    values.append(v)
                }
                if let name = values.first as? String, name == needle { return values }
            }
        }
        return nil
    }

    func sendMetadata(width: Int, height: Int, fps: Int, videoBitrate: Int, audioBitrate: Int) {
        let w = Amf0Writer()
        w.writeString("@setDataFrame")
        w.writeString("onMetaData")
        w.startObject()
        w.writeProperty("duration", 0.0)
        w.writeProperty("width", Double(width))
        w.writeProperty("height", Double(height))
        w.writeProperty("videodatarate", Double(videoBitrate / 1000))
        w.writeProperty("framerate", Double(fps))
        w.writeProperty("videocodecid", 7.0)
        w.writeProperty("audiodatarate", Double(audioBitrate / 1000))
        w.writeProperty("audiocodecid", 10.0)
        w.writeProperty("encoder", "LiveCast Sucpro")
        w.endObject()
        writer?.writeMessage(csid: 5, type: FlvTag.meta, streamId: 1, timestamp: 0, payload: w.data)
    }

    func sendVideoConfig(sps: Data, pps: Data) {
        var cfg = Data()
        cfg.append(1)
        if sps.count >= 4 {
            cfg.append(sps[1]); cfg.append(sps[2]); cfg.append(sps[3])
        } else {
            cfg.append(contentsOf: [0x42, 0x00, 0x1F])
        }
        cfg.append(0xFF)
        cfg.append(0xE1)
        cfg.append(UInt8((sps.count >> 8) & 0xFF)); cfg.append(UInt8(sps.count & 0xFF))
        cfg.append(sps)
        cfg.append(1)
        cfg.append(UInt8((pps.count >> 8) & 0xFF)); cfg.append(UInt8(pps.count & 0xFF))
        cfg.append(pps)
        writer?.writeMessage(csid: 6, type: FlvTag.video, streamId: 1, timestamp: 0,
                             payload: FlvTag.videoPayload(keyframe: true, config: true, data: cfg))
    }

    func sendAudioConfig(_ asc: Data) {
        writer?.writeMessage(csid: 4, type: FlvTag.audio, streamId: 1, timestamp: 0,
                             payload: FlvTag.audioPayload(config: true, data: asc))
    }

    func sendVideo(_ data: Data, keyframe: Bool, ptsUs: Int64) {
        guard connected else { return }
        let ts = Int(max(ptsUs / 1000, 0))
        writer?.writeMessage(csid: 6, type: FlvTag.video, streamId: 1, timestamp: ts,
                             payload: FlvTag.videoPayload(keyframe: keyframe, config: false, data: data))
    }

    func sendAudio(_ data: Data, ptsUs: Int64) {
        guard connected else { return }
        let ts = Int(max(ptsUs / 1000, 0))
        writer?.writeMessage(csid: 4, type: FlvTag.audio, streamId: 1, timestamp: ts,
                             payload: FlvTag.audioPayload(config: false, data: data))
    }

    func close() {
        closed = true
        connected = false
        socket.closeSocket()
    }

    private static func parse(_ raw: String) -> (host: String, port: Int, app: String, key: String, tcUrl: String)? {
        guard raw.hasPrefix("rtmp://") else { return nil }
        let rest = String(raw.dropFirst("rtmp://".count))
        guard let slash = rest.firstIndex(of: "/") else { return nil }
        let hostPart = String(rest[rest.startIndex..<slash])
        let path = String(rest[rest.index(after: slash)...])
        let host = hostPart.split(separator: ":").first.map(String.init) ?? ""
        let port = hostPart.contains(":") ? (Int(hostPart.split(separator: ":").last ?? "1935") ?? 1935) : 1935
        let segments = path.split(separator: "/").map(String.init).filter { !$0.isEmpty }
        guard !host.isEmpty, !segments.isEmpty else { return nil }
        let key = segments.last!
        let app = segments.count >= 2 ? segments.dropLast().joined(separator: "/") : "live"
        return (host, port, app, key, "rtmp://\(hostPart)/\(app)")
    }
}
