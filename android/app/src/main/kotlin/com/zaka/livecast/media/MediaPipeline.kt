package com.zaka.livecast.media

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import com.zaka.livecast.rtmp.Flv
import com.zaka.livecast.rtmp.SpsPps
import java.nio.ByteBuffer

private const val TAG = "LiveCastMedia"

/** Bộ mã hoá H.264 dùng input Surface (GPU đã compose xong khung hình). */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val onConfig: (sps: ByteArray, pps: ByteArray) -> Unit,
    private val onFrame: (data: ByteArray, keyframe: Boolean, ptsUs: Long) -> Unit,
    private val onLog: (String) -> Unit = {},
    private val onFormat: (MediaFormat) -> Unit = {},
    private val onAnnexBFrame: (data: ByteArray, keyframe: Boolean, ptsUs: Long) -> Unit = { _, _, _ -> },
) {
    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var cachedSps: ByteArray? = null

    @Volatile
    private var cachedPps: ByteArray? = null

    var inputSurface: Surface? = null
        private set

    fun start(): Boolean {
        return try {
            val w = if (width % 2 == 0) width else width - 1
            val h = if (height % 2 == 0) height else height - 1
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                fallback.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                fallback.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                fallback.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                fallback.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                c.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            inputSurface = c.createInputSurface()
            c.start()
            codec = c
            running = true
            thread = Thread { drainLoop(c) }.also { it.isDaemon = true; it.start() }
            true
        } catch (e: Exception) {
            onLog("encoder H.264 không khởi tạo được: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    fun sendCachedConfig() {
        val s = cachedSps
        val p = cachedPps
        if (s != null && p != null) {
            onConfig(s, p)
        }
    }

    private fun updateConfig(sps: ByteArray, pps: ByteArray) {
        cachedSps = sps
        cachedPps = pps
        onConfig(sps, pps)
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var basePtsUs = -1L
        var lastPtsUs = 0L
        while (running) {
            try {
                val idx = c.dequeueOutputBuffer(info, 10000)
                when {
                    idx >= 0 -> {
                        val buf: ByteBuffer? = c.getOutputBuffer(idx)
                        if (info.size > 0 && buf != null) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val data = ByteArray(info.size)
                            buf.get(data)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                SpsPps.split(data)?.let { (s, p) -> updateConfig(s, p) }
                            } else {
                                if (cachedSps == null || cachedPps == null) {
                                    SpsPps.split(data)?.let { (s, p) -> updateConfig(s, p) }
                                }
                                if (basePtsUs < 0L) basePtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                val relPts = (info.presentationTimeUs - basePtsUs).coerceAtLeast(lastPtsUs)
                                lastPtsUs = relPts
                                val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                onAnnexBFrame(data, key, relPts)
                                onFrame(Flv.annexBToAvcc(data, key), key, relPts)
                            }
                        }
                        c.releaseOutputBuffer(idx, false)
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        onFormat(f)
                        val csd0 = f.getByteBuffer("csd-0")?.let { dupArray(it) }
                        val csd1 = f.getByteBuffer("csd-1")?.let { dupArray(it) }
                        val s = csd0?.let { SpsPps.split(it)?.first ?: it }
                        val p = csd1?.let { SpsPps.split(it)?.second ?: it }
                        if (s != null && p != null) {
                            updateConfig(s, p)
                        } else if (csd0 != null) {
                            SpsPps.split(csd0)?.let { (sps, pps) -> updateConfig(sps, pps) }
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) onLog("encoder loop: ${e.message ?: ""}")
                break
            }
        }
    }

    fun requestKeyframe() {
        try {
            val c = codec ?: return
            val params = Bundle()
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            c.setParameters(params)
        } catch (_: Exception) {}
    }

    fun stop() {
        running = false
        try { codec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { thread?.join(800) } catch (_: Exception) {}
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { inputSurface?.release() } catch (_: Exception) {}
        thread = null
        inputSurface = null
        codec = null
        cachedSps = null
        cachedPps = null
    }

    private fun dupArray(bb: ByteBuffer): ByteArray {
        val b = bb.duplicate()
        val out = ByteArray(b.remaining())
        b.get(out)
        return out
    }
}

/** Ghi âm + mã hoá AAC. */
class AacEncoder(
    private val sampleRate: Int = 44100,
    private val channelCount: Int = 1,
    bitrate: Int = 128000,
    private val onConfig: (asc: ByteArray) -> Unit,
    private val onFrame: (data: ByteArray, ptsUs: Long) -> Unit,
    private val onLog: (String) -> Unit = {},
    private val onFormat: (MediaFormat) -> Unit = {},
) {
    private val bitrate = bitrate.coerceIn(32000, 192000)
    private var codec: MediaCodec? = null
    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var cachedAsc: ByteArray? = null

    fun start(): Boolean {
        var r: AudioRecord? = null
        var c: MediaCodec? = null
        return try {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            r = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2
            )
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                r.release()
                onLog("AudioRecord chưa sẵn sàng")
                return false
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codec = c
            record = r
            r.startRecording()
            running = true
            thread = Thread { loop(c, r, minBuf) }.also { it.isDaemon = true; it.start() }
            true
        } catch (e: Exception) {
            runCatching { r?.release() }
            runCatching { c?.release() }
            onLog("encoder AAC lỗi: ${e.message ?: ""}")
            false
        }
    }

    fun sendCachedConfig() {
        cachedAsc?.let { onConfig(it) }
    }

    private fun loop(c: MediaCodec, r: AudioRecord, bufSize: Int) {
        val pcm = ByteArray(bufSize)
        val info = MediaCodec.BufferInfo()
        var pts: Long = 0
        var basePtsUs = -1L
        var lastPtsUs = 0L
        val bytesPerUs = sampleRate.toLong() * 2L / 1_000_000.0
        while (running) {
            try {
                val n = r.read(pcm, 0, pcm.size)
                if (n > 0) {
                    val inIdx = c.dequeueInputBuffer(10000)
                    if (inIdx >= 0) {
                        val ib: ByteBuffer = c.getInputBuffer(inIdx) ?: continue
                        ib.clear()
                        ib.put(pcm, 0, n)
                        c.queueInputBuffer(inIdx, 0, n, pts, 0)
                        pts += (n / bytesPerUs).toLong()
                    }
                }
                var outIdx = c.dequeueOutputBuffer(info, 0)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmt = c.outputFormat
                    onFormat(fmt)
                    fmt.getByteBuffer("csd-0")?.let { csd ->
                        val b = csd.duplicate()
                        val asc = ByteArray(b.remaining())
                        b.get(asc)
                        cachedAsc = asc
                        onConfig(asc)
                    }
                    outIdx = c.dequeueOutputBuffer(info, 0)
                }
                while (outIdx >= 0) {
                    val ob = c.getOutputBuffer(outIdx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        ob.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            cachedAsc = data
                            onConfig(data)
                        } else {
                            if (basePtsUs < 0L) basePtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            val relPts = (info.presentationTimeUs - basePtsUs).coerceAtLeast(lastPtsUs)
                            lastPtsUs = relPts
                            onFrame(data, relPts)
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    outIdx = c.dequeueOutputBuffer(info, 0)
                }
            } catch (e: Exception) {
                if (running) onLog("AAC loop: ${e.message ?: ""}")
                break
            }
        }
    }

    fun stop() {
        running = false
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
        try { thread?.join(600) } catch (_: Exception) {}
        thread = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        cachedAsc = null
    }
}

/** Giải mã H.264 từ luồng RTMP vào, xuất ra Surface (SurfaceTexture của tầng GL). */
class H264Decoder(
    private val surface: Surface,
    private val onLog: (String) -> Unit = {},
) {
    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0

    @Volatile
    var running = false
        private set

    fun configure(width: Int, height: Int): Boolean {
        stop()
        this.width = width
        this.height = height
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, surface, null, 0)
            c.start()
            codec = c
            running = true
            true
        } catch (e: Exception) {
            onLog("decoder H.264 lỗi: ${e.message ?: ""}")
            false
        }
    }

    fun setCsd(sps: ByteArray, pps: ByteArray) {
        val c = codec ?: return
        if (!running) return
        try {
            val startCode = byteArrayOf(0, 0, 0, 1)
            val combined = ByteArray(startCode.size * 2 + sps.size + pps.size)
            var p = 0
            System.arraycopy(startCode, 0, combined, p, 4); p += 4
            System.arraycopy(sps, 0, combined, p, sps.size); p += sps.size
            System.arraycopy(startCode, 0, combined, p, 4); p += 4
            System.arraycopy(pps, 0, combined, p, pps.size)

            val idx = c.dequeueInputBuffer(2000)
            if (idx >= 0) {
                val ib = c.getInputBuffer(idx) ?: return
                ib.clear()
                ib.put(combined)
                c.queueInputBuffer(idx, 0, combined.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                drain(c)
            }
        } catch (e: Exception) {
            onLog("decoder csd: ${e.message ?: ""}")
        }
    }

    fun feed(data: ByteArray, ptsMs: Long) {
        val c = codec ?: return
        if (!running) return
        try {
            val idx = c.dequeueInputBuffer(2000)
            if (idx >= 0) {
                val ib: ByteBuffer = c.getInputBuffer(idx) ?: return
                ib.clear()
                ib.put(data)
                c.queueInputBuffer(idx, 0, data.size, ptsMs * 1000, 0)
            }
            drain(c)
        } catch (e: Exception) {
            onLog("decoder feed: ${e.message ?: ""}")
        }
    }

    fun drainNow() {
        val c = codec ?: return
        try { drain(c) } catch (_: Exception) {}
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var idx = c.dequeueOutputBuffer(info, 0)
        var loops = 0
        while (idx >= 0 && loops < 8) {
            c.releaseOutputBuffer(idx, true)
            idx = c.dequeueOutputBuffer(info, 0)
            loops++
        }
    }

    fun stop() {
        running = false
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }
}

/** Giải mã AAC của luồng vào và phát ra loa (nếu người dùng muốn nghe). */
class AacDecoder(private val onLog: (String) -> Unit = {}) {
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var pcmBuf = ByteArray(4096)

    @Volatile
    var running = false
        private set

    private var sampleRate = 44100
    private var channels = 1

    fun start(asc: ByteArray?): Boolean {
        stop()
        return try {
            if (asc != null && asc.size >= 2) {
                val freqIdx = (asc[0].toInt() shr 2) and 0x0F
                val chCfg = ((asc[0].toInt() and 0x01) shl 2) or ((asc[1].toInt() shr 6) and 0x03)
                sampleRate = aacSampleRates.getOrElse(freqIdx) { 44100 }
                channels = if (chCfg == 7) 8 else chCfg.coerceAtLeast(1)
                if (channels > 2) channels = 1
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            if (asc != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            c.configure(format, null, null, 0)
            c.start()
            codec = c
            val chMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            track = AudioTrack(
                AudioManager.STREAM_MUSIC, sampleRate, chMask,
                AudioFormat.ENCODING_PCM_16BIT, minBuf.coerceAtLeast(8192),
                AudioTrack.MODE_STREAM
            ).also { it.play() }
            running = true
            true
        } catch (e: Exception) {
            onLog("decoder AAC lỗi: ${e.message ?: ""}")
            stop()
            false
        }
    }

    fun feed(data: ByteArray, ptsMs: Long) {
        val c = codec ?: return
        if (!running) return
        try {
            val idx = c.dequeueInputBuffer(2000)
            if (idx >= 0) {
                val ib = c.getInputBuffer(idx) ?: return
                ib.clear()
                ib.put(data)
                c.queueInputBuffer(idx, 0, data.size, ptsMs * 1000, 0)
            }
            val info = MediaCodec.BufferInfo()
            var outIdx = c.dequeueOutputBuffer(info, 0)
            while (outIdx >= 0) {
                val ob = c.getOutputBuffer(outIdx)
                if (ob != null && info.size > 0) {
                    if (pcmBuf.size < info.size) pcmBuf = ByteArray(info.size)
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    ob.get(pcmBuf, 0, info.size)
                    track?.write(pcmBuf, 0, info.size)
                }
                c.releaseOutputBuffer(outIdx, false)
                outIdx = c.dequeueOutputBuffer(info, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "aac decode ${e.message}")
        }
    }

    fun stop() {
        running = false
        try { track?.stop() } catch (_: Exception) {}
        try { track?.release() } catch (_: Exception) {}
        track = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }

    private val aacSampleRates = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350
    )
}
