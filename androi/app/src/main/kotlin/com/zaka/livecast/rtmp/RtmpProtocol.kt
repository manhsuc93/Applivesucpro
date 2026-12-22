package com.zaka.livecast.rtmp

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
        val len = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
        pos += 2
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
            val key = String(buf, pos, len, Charsets.UTF_8)
            pos += len
            map[key] = readValue()
        }
        return map
    }

    private fun readStrictArray(): List<Any?> {
        val n = readInt()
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
                csid = (input.read() and 0xFF) + 64
            } else if (csid == 1) {
                val lo = input.read() and 0xFF
                val hi = input.read() and 0xFF
                csid = lo + (hi shl 8) + 64
            }
            val p = partial.getOrPut(csid) { Partial() }
            when (fmt) {
                0 -> {
                    p.tsField = readInt24()
                    p.length = readInt24()
                    p.type = input.read() and 0xFF
                    p.streamId = readIntLe()
                    p.delta = p.tsField
                    p.timestamp = p.tsField
                    p.ext = p.tsField == 0xFFFFFF
                    if (p.ext) p.timestamp = readInt32()
                }
                1 -> {
                    p.delta = readInt24()
                    p.length = readInt24()
                    p.type = input.read() and 0xFF
                    p.timestamp += p.delta
                    p.ext = p.delta == 0xFFFFFF
                    if (p.ext) p.delta = readInt32()
                }
                2 -> {
                    p.delta = readInt24()
                    p.timestamp += p.delta
                    p.ext = p.delta == 0xFFFFFF
                    if (p.ext) p.delta = readInt32()
                }
                else -> {
                    if (p.ext) p.timestamp += p.delta
                }
            }
            val acc = payloadAcc.getOrPut(csid) { ByteArrayOutputStream() }
            val remaining = p.length - acc.size()
            val toRead = minOf(chunkSize, remaining)
            val buf = ByteArray(toRead)
            var off = 0
            while (off < toRead) {
                val n = input.read(buf, off, toRead - off)
                if (n < 0) throw EOFException("rtmp closed mid-chunk")
                off += n
            }
            acc.write(buf)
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

    private fun readInt24(): Int {
        val a = input.read() and 0xFF
        val b = input.read() and 0xFF
        val c = input.read() and 0xFF
        return (a shl 16) or (b shl 8) or c
    }

    private fun readInt32(): Int {
        val a = input.read() and 0xFF
        val b = input.read() and 0xFF
        val c = input.read() and 0xFF
        val d = input.read() and 0xFF
        return (a shl 24) or (b shl 16) or (c shl 8) or d
    }

    private fun readIntLe(): Int {
        val a = input.read() and 0xFF
        val b = input.read() and 0xFF
        val c = input.read() and 0xFF
        val d = input.read() and 0xFF
        return a or (b shl 8) or (c shl 16) or (d shl 24)
    }
}

/** Ghi chunk RTMP ra socket. */
class RtmpChunkWriter(private val output: OutputStream) {
    var chunkSize: Int = 128
    private var lastTs = HashMap<Int, Int>()

    fun applyChunkSize(size: Int) { if (size > 0) chunkSize = size }

    @Synchronized
    fun writeMessage(csid: Int, type: Int, streamId: Int, timestamp: Int, payload: ByteArray) {
        val out = ByteArrayOutputStream(payload.size + 32)
        val ext = timestamp >= 0xFFFFFF
        out.write(csid and 0x3F) // fmt 0
        writeInt24(out, if (ext) 0xFFFFFF else timestamp)
        writeInt24(out, payload.size)
        out.write(type and 0xFF)
        out.write(streamId and 0xFF)
        out.write((streamId ushr 8) and 0xFF)
        out.write((streamId ushr 16) and 0xFF)
        out.write((streamId ushr 24) and 0xFF)
        if (ext) { out.write((timestamp ushr 24) and 0xFF); out.write((timestamp ushr 16) and 0xFF); out.write((timestamp ushr 8) and 0xFF); out.write(timestamp and 0xFF) }
        var off = 0
        var first = true
        while (off < payload.size) {
            val n = minOf(chunkSize, payload.size - off)
            if (!first) {
                out.write(if (csid < 64) 0xC0 or (csid and 0x3F) else 0xC0)
            }
            out.write(payload, off, n)
            off += n
            first = false
        }
        output.write(out.toByteArray())
        output.flush()
        lastTs[csid] = timestamp
    }

    fun writeSetChunkSize(size: Int) {
        val p = byteArrayOf(
            ((size ushr 24) and 0x7F).toByte(), ((size ushr 16) and 0xFF).toByte(),
            ((size ushr 8) and 0xFF).toByte(), (size and 0xFF).toByte()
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

/** Đóng gói FLV tag payload cho video/audio RTMP. */
object Flv {
    const val TYPE_AUDIO = 8
    const val TYPE_VIDEO = 9
    const val TYPE_META = 18

    fun videoPayload(keyframe: Boolean, avcSequenceHeader: Boolean, compositionTime: Int, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 16)
        out.write(if (keyframe) 0x17 else 0x27) // frame type 1/2 + codecId 7 (AVC)
        out.write(if (avcSequenceHeader) 0x00 else 0x01) // AVCPacketType
        out.write((compositionTime ushr 16) and 0xFF)
        out.write((compositionTime ushr 8) and 0xFF)
        out.write(compositionTime and 0xFF)
        out.write(data)
        return out.toByteArray()
    }

    fun audioPayload(aacSequenceHeader: Boolean, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 4)
        out.write(0xAF) // AAC, 44kHz, 16bit, stereo
        out.write(if (aacSequenceHeader) 0x00 else 0x01)
        out.write(data)
        return out.toByteArray()
    }

    /** Chuyển NAL Annex-B (00 00 01 / 00 00 00 01) sang AVCC (4-byte length). */
    fun annexBToAvcc(data: ByteArray, isKeyframe: Boolean): ByteArray {
        val nals = ArrayList<IntArray>()
        var i = 0
        while (i + 2 < data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    nals.add(intArrayOf(i, i + 3)); i += 3; continue
                }
                if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    nals.add(intArrayOf(i, i + 4)); i += 4; continue
                }
            }
            i++
        }
        val out = ByteArrayOutputStream(data.size + 16)
        if (nals.isEmpty()) {
            writeInt32(out, data.size); out.write(data)
            return out.toByteArray()
        }
        for (idx in nals.indices) {
            val s = nals[idx][1]
            val e = if (idx + 1 < nals.size) nals[idx + 1][0] else data.size
            val len = (e - s).coerceAtLeast(0)
            if (len == 0) continue
            writeInt32(out, len)
            out.write(data, s, len)
        }
        val res = out.toByteArray()
        return if (res.isEmpty()) Flv.annexBToAvcc(byteArrayOf(0, 0, 0, 1), isKeyframe) else res
    }

    private fun writeInt32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF); out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF); out.write(v and 0xFF)
    }
}
