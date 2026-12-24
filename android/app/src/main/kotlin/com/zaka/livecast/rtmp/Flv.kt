package com.zaka.livecast.rtmp

import java.io.ByteArrayOutputStream

object Flv {
    const val TYPE_AUDIO = 8
    const val TYPE_VIDEO = 9
    const val TYPE_META = 18

    private const val AVC_PACKET_SEQUENCE_HEADER = 0
    private const val AVC_PACKET_NALU = 1

    private const val AAC_PACKET_SEQUENCE_HEADER = 0
    private const val AAC_PACKET_RAW = 1

    /** Đóng gói FLV Video tag payload cho H.264/AVC. */
    fun videoPayload(
        isKeyframe: Boolean,
        isConfig: Boolean,
        compositionTimeMs: Int,
        data: ByteArray,
    ): ByteArray {
        val frameType = if (isKeyframe) 1 else 2 // 1 = keyframe, 2 = inter frame
        val codecId = 7 // AVC
        val packetType = if (isConfig) AVC_PACKET_SEQUENCE_HEADER else AVC_PACKET_NALU

        val out = ByteArrayOutputStream(5 + data.size)
        out.write(((frameType and 0x0F) shl 4) or (codecId and 0x0F))
        out.write(packetType and 0xFF)
        // CompositionTime (CTS) - 24-bit big-endian (0 cho baseline/no B-frames)
        out.write((compositionTimeMs ushr 16) and 0xFF)
        out.write((compositionTimeMs ushr 8) and 0xFF)
        out.write(compositionTimeMs and 0xFF)
        out.write(data)
        return out.toByteArray()
    }

    /** Đóng gói FLV Audio tag payload cho AAC LC. */
    fun audioPayload(isConfig: Boolean, data: ByteArray): ByteArray {
        val soundFormat = 10 // AAC
        val soundRate = 3 // 44kHz (chuẩn FLV header cho AAC)
        val soundSize = 1 // 16-bit
        val soundType = 0 // mono (đổi 1 nếu stereo)
        val packetType = if (isConfig) AAC_PACKET_SEQUENCE_HEADER else AAC_PACKET_RAW

        val flags = ((soundFormat and 0x0F) shl 4) or
            ((soundRate and 0x03) shl 2) or
            ((soundSize and 0x01) shl 1) or
            (soundType and 0x01)

        val out = ByteArrayOutputStream(2 + data.size)
        out.write(flags)
        out.write(packetType and 0xFF)
        out.write(data)
        return out.toByteArray()
    }

    /** Chuyển Annex-B (00 00 01 / 00 00 00 01) sang AVCC (4-byte length prefix), bỏ SPS/PPS/AUD nếu lẫn. */
    fun annexBToAvcc(data: ByteArray, isKeyframe: Boolean): ByteArray {
        val nals = splitAnnexBNals(data)
        if (nals.isEmpty()) return data

        val out = ByteArrayOutputStream(data.size + 16)
        for (nal in nals) {
            if (nal.isEmpty()) continue
            val nalType = nal[0].toInt() and 0x1F
            // Bỏ SPS (7), PPS (8), SEI (6), AUD (9) nếu encoder nhét chung vào frame
            if (nalType == 7 || nalType == 8 || nalType == 9) continue
            if (!isKeyframe && nalType == 6) continue

            val len = nal.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun splitAnnexBNals(src: ByteArray): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var i = 0
        var nalStart = -1

        while (i < src.size) {
            val startLen = when {
                i + 3 < src.size &&
                    src[i].toInt() == 0 && src[i + 1].toInt() == 0 &&
                    src[i + 2].toInt() == 0 && src[i + 3].toInt() == 1 -> 4
                i + 2 < src.size &&
                    src[i].toInt() == 0 && src[i + 1].toInt() == 0 &&
                    src[i + 2].toInt() == 1 -> 3
                else -> 0
            }

            if (startLen > 0) {
                if (nalStart >= 0 && i > nalStart) {
                    result.add(src.copyOfRange(nalStart, i))
                }
                i += startLen
                nalStart = i
            } else {
                i++
            }
        }

        if (nalStart >= 0 && src.size > nalStart) {
            result.add(src.copyOfRange(nalStart, src.size))
        }
        return result
    }
}
