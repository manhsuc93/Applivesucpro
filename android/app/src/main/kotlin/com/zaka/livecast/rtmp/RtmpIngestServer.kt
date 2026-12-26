package com.zaka.livecast.rtmp

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

/**
 * RTMP ingest server tối giản: nhận 1 client đẩy luồng vào (H.264 + AAC),
 * bóc FLV tag rồi đưa cho tầng giải mã.
 */
class RtmpIngestServer(
    private val port: Int,
    private val listener: Listener,
    private val onLog: (String) -> Unit = {},
) {
    interface Listener {
        fun onPublishStart()
        fun onVideoConfig(sps: ByteArray, pps: ByteArray)
        fun onVideoFrame(data: ByteArray, isKeyframe: Boolean, ptsMs: Long)
        fun onAudioConfig(asc: ByteArray)
        fun onAudioFrame(data: ByteArray, ptsMs: Long)
        fun onPublishStop()
    }

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    @Volatile private var client: Socket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var running = false
        private set

    @Volatile
    var hasClient = false
        private set

    fun start(): Boolean {
        if (running) return true
        return try {
            val ss = ServerSocket(port)
            ss.reuseAddress = true
            serverSocket = ss
            running = true
            acceptThread = Thread { acceptLoop(ss) }.also { it.isDaemon = true; it.start() }
            onLog("RTMP server mở cổng $port")
            true
        } catch (e: Exception) {
            onLog("Không mở được cổng $port: ${e.message ?: ""}")
            false
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            try {
                val s = ss.accept()
                var accepted = false
                synchronized(lock) {
                    if (!running || client != null) {
                        runCatching { s.close() }
                    } else {
                        client = s
                        hasClient = true
                        accepted = true
                    }
                }
                if (accepted) {
                    Thread { handleClient(s) }.also { it.isDaemon = true; it.start() }
                }
            } catch (e: Exception) {
                if (running) onLog("accept lỗi: ${e.message ?: ""}")
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var published = false
        try {
            socket.tcpNoDelay = true
            val inp = socket.getInputStream()
            val out = socket.getOutputStream()
            handshake(inp, out)
            val reader = RtmpChunkReader(inp)
            val writer = RtmpChunkWriter(out)
            val streamId = 1
            val videoBuf = ByteArrayOutputStream()

            while (running) {
                val msg = reader.readMessage()
                when (msg.type) {
                    4 -> { // User Control Message (Ping -> Pong)
                        if (msg.payload.size >= 6) {
                            val eventType = ((msg.payload[0].toInt() and 0xFF) shl 8) or
                                (msg.payload[1].toInt() and 0xFF)
                            if (eventType == 6) {
                                val resp = ByteArray(6)
                                resp[0] = 0; resp[1] = 7
                                System.arraycopy(msg.payload, 2, resp, 2, 4)
                                runCatching { writer.writeMessage(2, 4, 0, 0, resp) }
                            }
                        }
                    }
                    20, 17 -> { // AMF0 / AMF3 command
                        val rd = Amf0Reader(msg.payload, 0, msg.payload.size)
                        val values = ArrayList<Any?>()
                        while (!rd.eof()) {
                            val v = rd.readValue() ?: break
                            values.add(v)
                        }
                        val cmd = values.firstOrNull() as? String ?: continue
                        when (cmd) {
                            "connect" -> {
                                val txn = (values.getOrNull(1) as? Double) ?: 1.0
                                val winAck = ByteBuffer.allocate(4).putInt(2_500_000).array()
                                writer.writeMessage(2, 5, 0, 0, winAck)
                                val peerBw = ByteBuffer.allocate(5).putInt(2_500_000).put(2).array()
                                writer.writeMessage(2, 6, 0, 0, peerBw)
                                val chunkSize = 4096
                                writer.applyChunkSize(chunkSize)
                                val chunkMsg = ByteBuffer.allocate(4).putInt(chunkSize).array()
                                writer.writeMessage(2, 1, 0, 0, chunkMsg)

                                sendResult(
                                    writer,
                                    txn,
                                    mapOf(
                                        "fmsVer" to "FMS/3,5,7,7009",
                                        "capabilities" to 31.0,
                                    ),
                                    mapOf(
                                        "level" to "status",
                                        "code" to "NetConnection.Connect.Success",
                                        "description" to "Connection succeeded.",
                                        "objectEncoding" to 0.0,
                                    ),
                                )
                            }
                            "createStream" -> {
                                val txn = (values.getOrNull(1) as? Double) ?: 2.0
                                writer.writeMessage(
                                    3,
                                    20,
                                    0,
                                    0,
                                    command("_result", txn, listOf(null, streamId.toDouble())),
                                )
                            }
                            "publish", "play" -> {
                                val onStatus = mapOf(
                                    "level" to "status",
                                    "code" to "NetStream.Publish.Start",
                                    "description" to "Start publishing.",
                                )
                                writer.writeMessage(3, 20, 0, 0, command("onStatus", 0.0, listOf(null, onStatus)))
                                published = true
                                listener.onPublishStart()
                                onLog("client bắt đầu đẩy luồng")
                            }
                            "releaseStream", "FCPublish" -> {
                                val txn = (values.getOrNull(1) as? Double) ?: 0.0
                                writer.writeMessage(3, 20, 0, 0, command("_result", txn, listOf(null, null)))
                            }
                            "deleteStream", "FCUnpublish", "closeStream" -> {
                                listener.onPublishStop()
                            }
                        }
                    }
                    18 -> { // metadata
                        onLog("nhận metadata luồng vào")
                    }
                    9 -> { // video
                        val p = msg.payload
                        if (p.size >= 5) {
                            val avcPacketType = p[1].toInt() and 0xFF
                            if (avcPacketType == 0) {
                                videoBuf.reset()
                                videoBuf.write(p, 5, p.size - 5)
                                val cfg = videoBuf.toByteArray()
                                parseAvcConfig(cfg)?.let { (sps, pps) -> listener.onVideoConfig(sps, pps) }
                            } else if (avcPacketType == 1) {
                                val data = p.copyOfRange(5, p.size)
                                val key = ((p[0].toInt() and 0xF0) shr 4) == 1
                                listener.onVideoFrame(data, key, msg.timestamp.toLong())
                            }
                        }
                    }
                    8 -> { // audio
                        val p = msg.payload
                        if (p.size >= 2) {
                            val aacPacketType = p[1].toInt() and 0xFF
                            if (aacPacketType == 0) {
                                listener.onAudioConfig(p.copyOfRange(2, p.size))
                            } else {
                                listener.onAudioFrame(p.copyOfRange(2, p.size), msg.timestamp.toLong())
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running) onLog("client ngắt: ${e.message ?: ""}")
        } finally {
            if (published) listener.onPublishStop()
            synchronized(lock) {
                if (client === socket) {
                    client = null
                    hasClient = false
                }
            }
            runCatching { socket.close() }
        }
    }

    private fun handshake(inp: InputStream, out: OutputStream) {
        val c0 = inp.read()
        if (c0 != 3) throw IllegalStateException("unexpected C0=$c0")
        val c1 = ByteArray(1536)
        readFully(inp, c1)
        val s1 = ByteArray(1536)
        java.security.SecureRandom().nextBytes(s1)
        out.write(byteArrayOf(3))
        out.write(s1)
        out.write(c1) // S2 = C1
        out.flush()
        val c2 = ByteArray(1536)
        readFully(inp, c2)
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw IllegalStateException("closed")
            off += n
        }
    }

    private fun command(name: String, txn: Double, args: List<Any?>): ByteArray {
        val bo = ByteArrayOutputStream()
        Amf0.str(bo, name)
        Amf0.num(bo, txn)
        args.forEach { Amf0.value(bo, it) }
        return bo.toByteArray()
    }

    private fun sendResult(writer: RtmpChunkWriter, txn: Double, props: Map<String, Any?>, info: Map<String, Any?>) {
        writer.writeMessage(3, 20, 0, 0, command("_result", txn, listOf(props, info)))
    }

    /** Bóc SPS/PPS từ AVCDecoderConfigurationRecord. */
    private fun parseAvcConfig(cfg: ByteArray): Pair<ByteArray, ByteArray>? {
        if (cfg.size < 8) return null
        var pos = 5
        val numSps = cfg[pos].toInt() and 0x1F
        pos++
        if (numSps < 1) return null
        val spsLen = ((cfg[pos].toInt() and 0xFF) shl 8) or (cfg[pos + 1].toInt() and 0xFF)
        pos += 2
        if (pos + spsLen > cfg.size) return null
        val sps = cfg.copyOfRange(pos, pos + spsLen)
        pos += spsLen
        if (pos >= cfg.size) return null
        val numPps = cfg[pos].toInt() and 0xFF
        pos++
        if (numPps < 1) return null
        val ppsLen = ((cfg[pos].toInt() and 0xFF) shl 8) or (cfg[pos + 1].toInt() and 0xFF)
        pos += 2
        if (pos + ppsLen > cfg.size) return null
        val pps = cfg.copyOfRange(pos, pos + ppsLen)
        return sps to pps
    }

    fun stop() {
        running = false
        val ss = serverSocket
        val cl = synchronized(lock) {
            val cur = client
            client = null
            hasClient = false
            cur
        }
        serverSocket = null
        runCatching { ss?.close() }
        runCatching { cl?.close() }
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
    }
}

/** Tách SPS/PPS ra khỏi csd-0 của MediaCodec (Annex-B). */
object SpsPps {
    fun split(csd: ByteArray): Pair<ByteArray, ByteArray>? {
        val nals = ArrayList<ByteArray>()
        var i = 0
        var start = -1
        while (i + 2 < csd.size) {
            if (csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 && csd[i + 2].toInt() == 1) {
                if (start >= 0) nals.add(csd.copyOfRange(start, i))
                start = i + 3
                i += 3
            } else if (i + 3 < csd.size && csd[i].toInt() == 0 && csd[i + 1].toInt() == 0 &&
                csd[i + 2].toInt() == 0 && csd[i + 3].toInt() == 1
            ) {
                if (start >= 0) nals.add(csd.copyOfRange(start, i))
                start = i + 4
                i += 4
            } else i++
        }
        if (start >= 0) nals.add(csd.copyOfRange(start, csd.size))
        if (nals.size < 2) return null
        return nals[0] to nals[1]
    }
}
