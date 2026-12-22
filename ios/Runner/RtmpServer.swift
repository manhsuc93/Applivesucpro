import Foundation
import Darwin

/// RTMP ingest server tối giản cho iOS: nhận 1 client, tách FLV tag H.264/AAC.
final class RtmpServer {
    protocol Listener: AnyObject {
        func publishStarted()
        func publishStopped()
        func videoConfig(sps: Data, pps: Data)
        func videoFrame(_ data: Data, keyframe: Bool, ptsMs: Int)
        func audioConfig(_ asc: Data)
        func audioFrame(_ data: Data, ptsMs: Int)
    }

    private let port: Int
    private weak var listener: Listener?
    private let log: (String) -> Void
    private var serverFd: Int32 = -1
    private var clientFd: Int32 = -1
    private var thread: Thread?

    private(set) var running = false
    private(set) var hasClient = false

    init(port: Int, listener: Listener, log: @escaping (String) -> Void = { _ in }) {
        self.port = port
        self.listener = listener
        self.log = log
    }

    func start() -> Bool {
        if running { return true }
        let s = socket(AF_INET, SOCK_STREAM, 0)
        if s < 0 { log("không tạo được socket"); return false }
        var one: Int32 = 1
        setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(UInt16(port).bigEndian)
        addr.sin_addr.s_addr = INADDR_ANY
        let bindResult = withUnsafePointer(to: &addr) { ptr -> Int32 in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                bind(s, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if bindResult != 0 {
            log("không bind được cổng \(port)")
            close(s)
            return false
        }
        if listen(s, 1) != 0 {
            log("listen thất bại")
            close(s)
            return false
        }
        serverFd = s
        running = true
        thread = Thread { [weak self] in self?.acceptLoop() }
        thread?.start()
        log("RTMP server mở cổng \(port)")
        return true
    }

    private func acceptLoop() {
        while running {
            var addr = sockaddr()
            var len = socklen_t(MemoryLayout<sockaddr>.size)
            let c = accept(serverFd, &addr, &len)
            if c < 0 { break }
            if clientFd >= 0 { close(c); continue }
            clientFd = c
            hasClient = true
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                self?.handleClient(c)
            }
        }
    }

    private func handleClient(_ fd: Int32) {
        let socket = TcpSocket()
        socket.adopt(fd: fd)
        var published = false
        defer {
            if published { listener?.publishStopped() }
            hasClient = false
            socket.closeSocket()
            clientFd = -1
        }
        // handshake
        guard let c0 = socket.readByte(), c0 == 3, let c1 = socket.readExact(1536) else { return }
        var s1 = [UInt8](repeating: 0, count: 1536)
        arc4random_buf(&s1, 1536)
        var out = Data([3])
        out.append(contentsOf: s1)
        out.append(c1)
        socket.write(out)
        guard socket.readExact(1536) != nil else { return }

        let reader = RtmpChunkReader(socket: socket)
        let writer = RtmpChunkWriter(socket: socket)

        while running {
            guard let msg = reader.readMessage() else { return }
            switch msg.type {
            case 20, 17:
                var amf = Amf0Reader(bytes: [UInt8](msg.payload))
                var values: [Any?] = []
                while !amf.isAtEnd {
                    guard let v = amf.readValue() else { break }
                    values.append(v)
                }
                guard let cmd = values.first as? String else { continue }
                switch cmd {
                case "connect":
                    let txn = (values.count > 1 ? values[1] as? Double : nil) ?? 1.0
                    let w = Amf0Writer()
                    w.writeString("_result")
                    w.writeNumber(txn)
                    w.startObject()
                    w.writeProperty("fmsVer", "FMS/3,5,7,7009")
                    w.writeProperty("capabilities", 31.0)
                    w.endObject()
                    w.startObject()
                    w.writeProperty("level", "status")
                    w.writeProperty("code", "NetConnection.Connect.Success")
                    w.writeProperty("description", "Connection succeeded.")
                    w.endObject()
                    writer.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0, payload: w.data)
                    writer.writeSetChunkSize(4096)
                case "createStream":
                    let txn = (values.count > 1 ? values[1] as? Double : nil) ?? 2.0
                    let w = Amf0Writer()
                    w.writeString("_result")
                    w.writeNumber(txn)
                    w.writeNull()
                    w.writeNumber(1.0)
                    writer.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0, payload: w.data)
                case "publish":
                    let w = Amf0Writer()
                    w.writeString("onStatus")
                    w.writeNumber(0)
                    w.writeNull()
                    w.startObject()
                    w.writeProperty("level", "status")
                    w.writeProperty("code", "NetStream.Publish.Start")
                    w.writeProperty("description", "Start publishing.")
                    w.endObject()
                    writer.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0, payload: w.data)
                    published = true
                    listener?.publishStarted()
                case "releaseStream", "FCPublish":
                    let txn = (values.count > 1 ? values[1] as? Double : nil) ?? 0.0
                    let w = Amf0Writer()
                    w.writeString("_result")
                    w.writeNumber(txn)
                    w.writeNull()
                    w.writeNull()
                    writer.writeMessage(csid: 3, type: 20, streamId: 0, timestamp: 0, payload: w.data)
                default:
                    break
                }
            case 9:
                let p = [UInt8](msg.payload)
                if p.count >= 5 {
                    let packetType = p[1]
                    if packetType == 0 {
                        let cfg = p[5...]
                        if let (sps, pps) = Self.parseAvcConfig(Data(cfg)) {
                            listener?.videoConfig(sps: sps, pps: pps)
                        }
                    } else if packetType == 1 {
                        let data = Data(p[5...])
                        let key = ((p[0] >> 4) & 0x0F) == 1
                        listener?.videoFrame(data, keyframe: key, ptsMs: msg.timestamp)
                    }
                }
            case 8:
                let p = [UInt8](msg.payload)
                if p.count >= 2 {
                    if p[1] == 0 {
                        listener?.audioConfig(Data(p[2...]))
                    } else {
                        listener?.audioFrame(Data(p[2...]), ptsMs: msg.timestamp)
                    }
                }
            default:
                break
            }
        }
    }

    private static func parseAvcConfig(_ cfg: Data) -> (Data, Data)? {
        let b = [UInt8](cfg)
        guard b.count >= 8 else { return nil }
        var pos = 5
        let numSps = Int(b[pos] & 0x1F); pos += 1
        guard numSps >= 1, pos + 2 <= b.count else { return nil }
        let spsLen = (Int(b[pos]) << 8) | Int(b[pos + 1]); pos += 2
        guard pos + spsLen <= b.count else { return nil }
        let sps = Data(b[pos..<(pos + spsLen)]); pos += spsLen
        guard pos + 3 <= b.count else { return nil }
        pos += 1 // numPps
        let ppsLen = (Int(b[pos]) << 8) | Int(b[pos + 1]); pos += 2
        guard pos + ppsLen <= b.count else { return nil }
        let pps = Data(b[pos..<(pos + ppsLen)])
        return (sps, pps)
    }

    func stop() {
        running = false
        if serverFd >= 0 { close(serverFd) }
        if clientFd >= 0 { close(clientFd) }
        serverFd = -1
        clientFd = -1
        hasClient = false
    }
}

extension TcpSocket {
    func adopt(fd: Int32) {
        self.replace(fd: fd)
    }
}
