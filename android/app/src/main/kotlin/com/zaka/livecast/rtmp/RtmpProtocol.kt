package com.zaka.livecast.rtmp

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** AMF0 encoder/decoder — chỉ phần RTMP cần dùng. */
object Amf0 {
    fun str(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        out.write(0x02)
        out.write((b.size ushr 8) and 0xFF); out.write(b.size and 0xFF)
        out.write(b)
    }

    fun num(out: ByteArrayOutputStream, d: Double) {
        out.write(0x00)
        val bits = java.lang.Double.doubleToLongBits(d)
        for (i in 7 downTo 0) out.write(((bits ushr (i * 8)) and 0xFF).toInt())
    }

    fun bool(out: ByteArrayOutputStream, v: Boolean) {
        out.write(0x01); out.write(if (v) 1 else 0)
    }

    fun nul(out: ByteArrayOutputStream) = out.write(0x05)

    fun objStart(out: ByteArrayOutputStream) = out.write(0x03)
    fun objEnd(out: ByteArrayOutputStream) { out.write(0x00); out.write(0x00); out.write(0x09) }

    fun prop(out: ByteArrayOutputStream, name: String, value: Any?) {
        val b = name.toByteArray(Charsets.UTF_8)
        out.write((b.size ushr 8) and 0xFF); out.write(b.size and 0xFF)
        out.write(b)
        value(out, value)
    }

    fun value(out: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> nul(out)
            is String -> str(out, v)
            is Boolean -> bool(out, v)
            is Int -> num(out, v.toDouble())
            is Long -> num(out, v.toDouble())
            is Double -> num(out, v)
            is Map<*, *> -> {
                objStart(out)
                v.forEach { (k, value) -> if (k is String) prop(out, k, value) }
                objEnd(out)
            }
            else -> str(out, v.toString())
        }
    }
}

class Amf0Reader(private val buf: ByteArray, private var pos: Int, private val end: Int) {
    fun eof() = pos >= end

    fun readValue(): Any? {
        if (pos >= end) return null
        return when (val marker = buf[pos++].toInt() and 0xFF) {
            0x00 -> readDouble()
            0x01 -> (buf[pos++].toInt() and 0xFF) != 0
            0x02 -> readString()
            0x03 -> readObject()
            0x05, 0x06 -> null
            0x08 -> { readInt(); readObject() }
            0x0A -> readStrictArray()
            0x0B -> { readLong(); readDouble() }
            0x0C, 0x0F -> readString()
            0x07 -> { pos += 2; null }
            0x10 -> { readString(); readObject() }
            else -> { pos = end; null }
        }
    }

    private fun readInt(): Int {
        if (pos + 4 > end) { pos = end; return 0 }
        val v = ((buf[pos].toInt() and 0xFF) shl 24) or ((buf[pos + 1].toInt() and 0xFF) shl 16) or
            ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
        pos += 4
        return v
    }

    private fun readLong(): Long = ((readInt().toLong() and 0xFFFFFFFFL) shl 32) or (readInt().toLong() and 0xFFFFFFFFL)

    private fun readDouble(): Double {
        val bits = readLong()
        return java.lang.Double.longBitsToDouble(bits)
    }

    private fun readString(): String {
        if (pos + 2 > end) { pos = end; return "" }
        val len = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
        if (pos + len > end) { pos = end; return "" }
        val s = String(buf, pos, len, Charsets.UTF_8)
        pos += len
        return s
    }

    private fun readObject(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        while (pos + 2 <= end) {
            val len = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            pos += 2
            if (len == 0) {
                if (pos < end && (buf[pos].toInt() and 0xFF) == 0x09) pos++
                break
            }
            if (pos + len > end) { pos = end; break }
            val key = String(buf, pos, len, Charsets.UTF_8)
            pos += len
            map[key] = readValue()
        }
        return map
    }

    private fun readStrictArray(): List<Any?> {
        val n = readInt().coerceIn(0, 4096)
        val list = ArrayList<Any?>(n)
        for (i in 0 until n) list.add(readValue())
        return list
    }
}

data class RtmpMessage(val csid: Int, val type: Int, val streamId: Int, val timestamp: Int, val payload: ByteArray)

/** Đọc chunk RTMP từ socket (dùng cho cả client nhận phản hồi và server nhận luồng). */
class RtmpChunkReader(private val input: InputStream) {
    var chunkSize: Int = 128
        private set

    private val partial = HashMap<Int, Partial>()
    private val payloadAcc = HashMap<Int, ByteArrayOutputStream>()

    private class Partial {
        var timestamp = 0
        var length = 0
        var type = 0
        var streamId = 0
        var tsField = 0
        var delta = 0
        var ext = false
    }

    fun applyChunkSize(size: Int) { if (size > 0) chunkSize = size }

    fun readMessage(): RtmpMessage {
        while (true) {
            val b0 = input.read()
            if (b0 < 0) throw EOFException("rtmp closed")
            val fmt = (b0 ushr 6) and 0x03
            var csid = b0 and 0x3F
            if (csid == 0) {
                val extCsid = input.read()
                if (extCsid < 0) throw EOFException("rtmp closed")
                csid = (extCsid and 0xFF) + 64
            } else if (csid == 1) {
                val lo = input.read()
                val hi = input.read()
                if (lo < 0 || hi < 0) throw EOFException("rtmp closed")
                csid = (lo and 0xFF) + ((hi and 0xFF) shl 8) + 64
            }
            val p = partial.getOrPut(csid) { Partial() }
            when (fmt) {
                0 -> {
                    p.tsField = readInt24()
                    p.length = readInt24()
                    p.type = readByte()
                    p.streamId = readIntLe()
                    p.delta = p.tsField
                    p.timestamp = p.tsField
                    p.ext = p.tsField == 0xFFFFFF
                    if (p.ext) p.timestamp = readInt32()
                }
                1 -> {
                    p.delta = readInt24()
                    p.length = readInt24()
                    p.type = readByte()
                    p.ext = p.delta == 0xFFFFFF
                    val d = if (p.ext) readInt32() else p.delta
                    p.timestamp += d
                }
                2 -> {
                    p.delta = readInt24()
                    p.ext = p.delta == 0xFFFFFF
                    val d = if (p.ext) readInt32() else p.delta
                    p.timestamp += d
                }
                else -> {
                    if (p.ext) {
                        val extTs = readInt32()
                        p.timestamp = extTs
                    }
                }
            }
            val acc = payloadAcc.getOrPut(csid) { ByteArrayOutputStream() }
            val remaining = (p.length - acc.size()).coerceAtLeast(0)
            val toRead = minOf(chunkSize, remaining)
            if (toRead > 0) {
                val buf = ByteArray(toRead)
                var off = 0
                while (off < toRead) {
                    val n = input.read(buf, off, toRead - off)
                    if (n < 0) throw EOFException("rtmp closed mid-chunk")
                    off += n
                }
                acc.write(buf)
            }
            if (acc.size() >= p.length) {
                val payload = acc.toByteArray()
                acc.reset()
                if (p.type == 1) { // Set Chunk Size
                    if (payload.size >= 4) {
                        val v = ((payload[0].toInt() and 0x7F) shl 24) or ((payload[1].toInt() and 0xFF) shl 16) or
                            ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
                        applyChunkSize(v)
                    }
                    continue
                }
                if (p.type == 5 || p.type == 6) continue // window ack / peer bandwidth
                return RtmpMessage(csid, p.type, p.streamId, p.timestamp, payload)
            }
        }
    }

    private fun readByte(): Int {
        val v = input.read()
        if (v < 0) throw EOFException("rtmp closed")
        return v and 0xFF
    }

    private fun readInt24(): Int {
        val a = readByte()
        val b = readByte()
        val c = readByte()
        return (a shl 16) or (b shl 8) or c
    }

    private fun readInt32(): Int {
        val a = readByte()
        val b = readByte()
        val c = readByte()
        val d = readByte()
        return (a shl 24) or (b shl 16) or (c shl 8) or d
    }

    private fun readIntLe(): Int {
        val a = readByte()
        val b = readByte()
        val c = readByte()
        val d = readByte()
        return a or (b shl 8) or (c shl 16) or (d shl 24)
    }
}

/** Ghi chunk RTMP ra socket. */
class RtmpChunkWriter(output: OutputStream) {
    private val bufferedOut = BufferedOutputStream(output, 64 * 1024)
    var chunkSize: Int = 128
    private val lastTs = HashMap<Int, Int>()

    fun applyChunkSize(size: Int) { if (size > 0) chunkSize = size }

    @Synchronized
    fun writeMessage(csid: Int, type: Int, streamId: Int, timestamp: Int, payload: ByteArray) {
        val out = ByteArrayOutputStream(payload.size + 32)
        val ts = timestamp.coerceAtLeast(0)
        val ext = ts >= 0xFFFFFF
        writeBasicHeader(out, 0, csid)
        writeInt24(out, if (ext) 0xFFFFFF else ts)
        writeInt24(out, payload.size)
        out.write(type and 0xFF)
        out.write(streamId and 0xFF)
        out.write((streamId ushr 8) and 0xFF)
        out.write((streamId ushr 16) and 0xFF)
        out.write((streamId ushr 24) and 0xFF)
        if (ext) {
            out.write((ts ushr 24) and 0xFF)
            out.write((ts ushr 16) and 0xFF)
            out.write((ts ushr 8) and 0xFF)
            out.write(ts and 0xFF)
        }
        var off = 0
        var first = true
        while (off < payload.size) {
            val n = minOf(chunkSize, payload.size - off)
            if (!first) {
                writeBasicHeader(out, 3, csid)
                if (ext) {
                    out.write((ts ushr 24) and 0xFF)
                    out.write((ts ushr 16) and 0xFF)
                    out.write((ts ushr 8) and 0xFF)
                    out.write(ts and 0xFF)
                }
            }
            out.write(payload, off, n)
            off += n
            first = false
        }
        bufferedOut.write(out.toByteArray())
        bufferedOut.flush()
        lastTs[csid] = ts
    }

    private fun writeBasicHeader(out: ByteArrayOutputStream, fmt: Int, csid: Int) {
        val f = (fmt and 0x03) shl 6
        when {
            csid in 2..63 -> out.write(f or csid)
            csid in 64..319 -> {
                out.write(f)
                out.write((csid - 64) and 0xFF)
            }
            else -> {
                val safe = csid.coerceAtLeast(64)
                val v = safe - 64
                out.write(f or 1)
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }
        }
    }

    fun writeSetChunkSize(size: Int) {
        val safe = size.coerceAtLeast(1)
        val p = byteArrayOf(
            ((safe ushr 24) and 0x7F).toByte(), ((safe ushr 16) and 0xFF).toByte(),
            ((safe ushr 8) and 0xFF).toByte(), (safe and 0xFF).toByte()
        )
        writeMessage(2, 1, 0, 0, p)
    }

    fun writeAck(seq: Long) {
        val p = byteArrayOf(
            ((seq ushr 24) and 0xFF).toByte(), ((seq ushr 16) and 0xFF).toByte(),
            ((seq ushr 8) and 0xFF).toByte(), (seq and 0xFF).toByte()
        )
        writeMessage(2, 3, 0, 0, p)
    }

    private fun writeInt24(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 16) and 0xFF); out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }
}
