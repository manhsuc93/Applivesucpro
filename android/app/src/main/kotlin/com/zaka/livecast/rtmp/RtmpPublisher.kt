package com.zaka.livecast.rtmp

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class RtmpPublisher(
    private val url: String,
    private val onLog: (String) -> Unit = {},
) {
    private data class OutPacket(
        val csid: Int,
        val type: Int,
        val streamId: Int,
        val ts: Int,
        val payload: ByteArray,
        val isKeyframe: Boolean = false,
    )

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var reader: RtmpChunkReader? = null
    private var writer: RtmpChunkWriter? = null

    private var app = "live"
    private var streamKey = "live"
    private var tcUrl = url
    private var streamId = 1
    private var startTime = 0L
    private val sendLock = Any()

    private val sendQueue = ArrayBlockingQueue<OutPacket>(180)
    private var writerThread: Thread? = null
    private var readerThread: Thread? = null

    @Volatile var connected = false; private set
    @Volatile private var closed = false

    fun connect(timeoutMs: Int = 9000): Boolean {
        closed = false
        connected = false
        sendQueue.clear()

        if (url.trim().startsWith("rtmps://")) {
            onLog("Chưa hỗ trợ RTMPS (TLS); vui lòng dùng rtmp://")
            return false
        }
        val parsed = parseUrl(url) ?: run {
            onLog("URL RTMP không hợp lệ: $url")
            return false
        }
        app = parsed.app
        streamKey = parsed.key
        tcUrl = parsed.tcUrl
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.sendBufferSize = 256 * 1024
            s.connect(InetSocketAddress(parsed.host, parsed.port), timeoutMs)
            s.soTimeout = timeoutMs
            socket = s
            input = s.getInputStream()
            output = s.getOutputStream()

            handshake()
            val r = RtmpChunkReader(input!!)
            val w = RtmpChunkWriter(output!!)
            reader = r
            writer = w

            // Gửi WindowAcknowledgementSize (type 5) + connect trước khi đổi chunk size
            val winAck = ByteBuffer.allocate(4).putInt(2_500_000).array()
            synchronized(sendLock) {
                w.writeMessage(2, 5, 0, 0, winAck)
            }

            val connectPayload = commandPayload("connect", 1.0, listOf(mapOf(
                "app" to app,
                "type" to "nonprivate",
                "flashVer" to "FMLE/3.0 (compatible; FMSc/1.0)",
                "tcUrl" to tcUrl,
                "fpad" to false,
                "capabilities" to 15.0,
                "audioCodecs" to 4071.0,
                "videoCodecs" to 252.0,
                "videoFunction" to 1.0,
                "objectEncoding" to 0.0,
            )))
            synchronized(sendLock) {
                w.writeMessage(3, 20, 0, 0, connectPayload)
            }

            if (!waitCommand(3000, "_result")) {
                onLog("server không trả _result cho connect")
            }

            // Đổi chunk size sang 4096 sau connect
            val chunkSize = 4096
            val chunkMsg = ByteBuffer.allocate(4).putInt(chunkSize).array()
            synchronized(sendLock) {
                w.writeMessage(2, 1, 0, 0, chunkMsg)
                w.applyChunkSize(chunkSize)
            }
            r.applyChunkSize(chunkSize)

            synchronized(sendLock) {
                w.writeMessage(3, 20, 0, 0, commandPayload("createStream", 2.0, listOf(null)))
            }
            val res = readCommand(3000, "_result")
            if (res != null) {
                val nums = res.filterIsInstance<Double>()
                if (nums.size >= 2) streamId = nums[1].toInt()
            }

            synchronized(sendLock) {
                w.writeMessage(3, 20, streamId, 0, commandPayload("publish", 3.0, listOf(null, streamKey, "live")))
            }
            val status = readCommand(3000, "onStatus")
            val statusCode = extractStatusCode(status)
            if (statusCode != null && statusCode != "NetStream.Publish.Start") {
                onLog("RTMP publish bị từ chối: $statusCode")
                close()
                return false
            }

            startTime = System.currentTimeMillis()
            connected = true
            socket?.soTimeout = 0
            startWriterLoop()
            startKeepAlive()
            onLog("đã publish $tcUrl/$streamKey (streamId=$streamId)")
            true
        } catch (e: Exception) {
            onLog("RTMP connect lỗi: ${e.javaClass.simpleName} ${e.message ?: ""}")
            close()
            false
        }
    }

    private fun extractStatusCode(values: List<Any?>?): String? {
        if (values == null) return null
        for (v in values) {
            if (v is Map<*, *>) {
                val code = v["code"] as? String
                if (code != null) return code
            }
        }
        return null
    }

    private fun handshake() {
        val inp = input!!
        val out = output!!
        val c1 = ByteArray(1536)
        java.security.SecureRandom().nextBytes(c1)
        c1[0] = 0; c1[1] = 0; c1[2] = 0; c1[3] = 0
        out.write(byteArrayOf(3)); out.write(c1); out.flush()
        val s0 = ByteArray(1); readFully(inp, s0)
        if (s0[0].toInt() != 3) {
            throw IllegalStateException("RTMP S0 không hợp lệ: ${s0[0].toInt() and 0xFF}")
        }
        val s1 = ByteArray(1536); readFully(inp, s1)
        val s2 = ByteArray(1536); readFully(inp, s2)
        out.write(s1); out.flush()
    }

    private fun readFully(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw java.io.EOFException("RTMP stream closed")
            off += n
        }
    }

    private fun commandPayload(name: String, txn: Double, args: List<Any?>): ByteArray {
        val bo = ByteArrayOutputStream()
        Amf0.str(bo, name)
        Amf0.num(bo, txn)
        args.forEach { Amf0.value(bo, it) }
        return bo.toByteArray()
    }

    private fun waitCommand(timeoutMs: Int, needle: String): Boolean = readCommand(timeoutMs, needle) != null

    private fun readCommand(timeoutMs: Int, needle: String): List<Any?>? {
        val r = reader ?: return null
        val s = socket ?: return null
        s.soTimeout = timeoutMs
        return try {
            while (!closed) {
                val msg = r.readMessage()
                if (msg.type == 20 || msg.type == 17) {
                    val rd = Amf0Reader(msg.payload, 0, msg.payload.size)
                    val values = ArrayList<Any?>()
                    while (!rd.eof()) {
                        val v = rd.readValue() ?: break
                        values.add(v)
                    }
                    if (values.firstOrNull() as? String == needle) {
                        s.soTimeout = 0
                        return values
                    }
                }
            }
            null
        } catch (_: SocketTimeoutException) {
            onLog("chờ $needle quá hạn")
            null
        } finally {
            runCatching { s.soTimeout = 0 }
        }
    }

    private fun startWriterLoop() {
        writerThread = Thread {
            val w = writer ?: return@Thread
            try {
                while (!closed && connected) {
                    val pkt = sendQueue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    if (!connected || closed) break
                    synchronized(sendLock) {
                        w.writeMessage(pkt.csid, pkt.type, pkt.streamId, pkt.ts, pkt.payload)
                    }
                }
            } catch (e: Exception) {
                if (!closed) {
                    connected = false
                    onLog("gửi dữ liệu lỗi: ${e.message ?: ""}")
                }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun startKeepAlive() {
        readerThread = Thread {
            val r = reader
            try {
                while (!closed && r != null) {
                    val msg = r.readMessage()
                    if (msg.type == 4 && msg.payload.size >= 6) {
                        val eventType = ((msg.payload[0].toInt() and 0xFF) shl 8) or (msg.payload[1].toInt() and 0xFF)
                        if (eventType == 6) {
                            val resp = ByteArray(6)
                            resp[0] = 0; resp[1] = 7
                            System.arraycopy(msg.payload, 2, resp, 2, 4)
                            enqueue(2, 4, 0, 0, resp, control = true)
                        }
                    } else if (msg.type == 5 && msg.payload.size >= 4) {
                        enqueue(2, 3, 0, 0, msg.payload.copyOf(4), control = true)
                    }
                }
            } catch (_: Exception) {
                if (!closed) {
                    connected = false
                    onLog("mất kết nối RTMP")
                }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun sendMetadata(width: Int, height: Int, fps: Int, videoBitrate: Int, audioBitrate: Int) {
        val bo = ByteArrayOutputStream()
        Amf0.str(bo, "@setDataFrame")
        Amf0.str(bo, "onMetaData")
        Amf0.objStart(bo)
        Amf0.prop(bo, "duration", 0.0)
        Amf0.prop(bo, "width", width.toDouble())
        Amf0.prop(bo, "height", height.toDouble())
        Amf0.prop(bo, "videodatarate", videoBitrate / 1000.0)
        Amf0.prop(bo, "framerate", fps.toDouble())
        Amf0.prop(bo, "videocodecid", 7.0)
        Amf0.prop(bo, "audiodatarate", audioBitrate / 1000.0)
        Amf0.prop(bo, "audiocodecid", 10.0)
        Amf0.prop(bo, "encoder", "LiveCast Sucpro")
        Amf0.objEnd(bo)
        write(Flv.TYPE_META, bo.toByteArray(), 0, control = true)
    }

    fun sendVideoConfig(sps: ByteArray, pps: ByteArray) {
        if (sps.size < 4 || pps.isEmpty()) return
        val bo = ByteArrayOutputStream()
        bo.write(1)
        bo.write(sps[1].toInt() and 0xFF)
        bo.write(sps[2].toInt() and 0xFF)
        bo.write(sps[3].toInt() and 0xFF)
        bo.write(0xFF)
        bo.write(0xE1)
        bo.write((sps.size ushr 8) and 0xFF); bo.write(sps.size and 0xFF); bo.write(sps)
        bo.write(1)
        bo.write((pps.size ushr 8) and 0xFF); bo.write(pps.size and 0xFF); bo.write(pps)
        write(Flv.TYPE_VIDEO, Flv.videoPayload(true, true, 0, bo.toByteArray()), 0, control = true)
    }

    fun sendAudioConfig(asc: ByteArray) {
        if (asc.isEmpty()) return
        write(Flv.TYPE_AUDIO, Flv.audioPayload(true, asc), 0, control = true)
    }

    fun sendVideo(data: ByteArray, isKeyframe: Boolean, ptsUs: Long) {
        val ts = ((ptsUs / 1000).toInt()).coerceAtLeast(0)
        write(Flv.TYPE_VIDEO, Flv.videoPayload(isKeyframe, false, 0, data), ts, isKeyframe = isKeyframe)
    }

    fun sendAudio(data: ByteArray, ptsUs: Long) {
        val ts = ((ptsUs / 1000).toInt()).coerceAtLeast(0)
        write(Flv.TYPE_AUDIO, Flv.audioPayload(false, data), ts)
    }

    private fun write(type: Int, payload: ByteArray, ts: Int, isKeyframe: Boolean = false, control: Boolean = false) {
        if (!connected || closed) return
        val csid = if (control) 2 else if (type == Flv.TYPE_AUDIO) 4 else 6
        enqueue(csid, type, streamId, ts, payload, isKeyframe = isKeyframe, control = control)
    }

    private fun enqueue(
        csid: Int,
        type: Int,
        sid: Int,
        ts: Int,
        payload: ByteArray,
        isKeyframe: Boolean = false,
        control: Boolean = false,
    ) {
        if (closed) return
        val pkt = OutPacket(csid, type, sid, ts, payload, isKeyframe)
        if (sendQueue.offer(pkt)) return
        if (control) {
            sendQueue.poll()
            sendQueue.offer(pkt)
            return
        }
        if (type == Flv.TYPE_VIDEO && !isKeyframe) {
            // Bỏ bớt P-frame cũ khi mạng nghẽn để giữ độ trễ và tránh dồn RAM
            sendQueue.poll()
            sendQueue.offer(pkt)
        }
    }

    fun close() {
        closed = true
        connected = false
        sendQueue.clear()
        runCatching { writerThread?.interrupt() }
        runCatching { readerThread?.interrupt() }
        runCatching { socket?.close() }
        writerThread = null
        readerThread = null
        socket = null
        input = null
        output = null
        reader = null
        writer = null
    }

    private class Parsed(val host: String, val port: Int, val app: String, val key: String, val tcUrl: String)

    private fun parseUrl(raw: String): Parsed? {
        val u = raw.trim()
        if (!u.startsWith("rtmp://")) return null
        val rest = u.substringAfter("://")
        val hostPart = rest.substringBefore("/")
        val pathPart = rest.substringAfter("/", "")
        val host = hostPart.substringBefore(":")
        val port = hostPart.substringAfter(":", "1935").toIntOrNull() ?: 1935
        if (host.isEmpty()) return null
        val segments = pathPart.split("/").filter { it.isNotEmpty() }
        if (segments.isEmpty()) return null
        val key = segments.last()
        val app = if (segments.size >= 2) segments.dropLast(1).joinToString("/") else "live"
        return Parsed(host, port, app, key, "rtmp://$hostPart/$app")
    }
}
