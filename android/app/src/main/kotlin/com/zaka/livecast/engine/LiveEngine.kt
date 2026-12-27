package com.zaka.livecast.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface

import com.zaka.livecast.camera.Camera2Source
import com.zaka.livecast.gl.GlCompositor
import com.zaka.livecast.media.AacDecoder
import com.zaka.livecast.media.AacEncoder
import com.zaka.livecast.media.H264Decoder
import com.zaka.livecast.media.H264Encoder
import com.zaka.livecast.overlay.OverlayComposer
import com.zaka.livecast.overlay.OverlaySpec
import com.zaka.livecast.rtmp.RtmpIngestServer
import com.zaka.livecast.rtmp.RtmpPublisher
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Mp4Recorder(private val path: String) {
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var released = false
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null

    private var baseEpochUs = -1L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    private var videoBuf: ByteBuffer? = null
    private var audioBuf: ByteBuffer? = null
    private val info = MediaCodec.BufferInfo()

    @Synchronized
    fun setVideoFormat(f: MediaFormat) {
        if (released) return
        videoFormat = f.cloneFormat()
        tryStart()
    }

    @Synchronized
    fun setAudioFormat(f: MediaFormat) {
        if (released) return
        audioFormat = f.cloneFormat()
        tryStart()
    }

    private fun MediaFormat.cloneFormat(): MediaFormat {
        val copy = MediaFormat()
        val mime = if (containsKey(MediaFormat.KEY_MIME)) getString(MediaFormat.KEY_MIME) else null
        if (mime != null) copy.setString(MediaFormat.KEY_MIME, mime)
        if (containsKey(MediaFormat.KEY_WIDTH)) copy.setInteger(MediaFormat.KEY_WIDTH, getInteger(MediaFormat.KEY_WIDTH))
        if (containsKey(MediaFormat.KEY_HEIGHT)) copy.setInteger(MediaFormat.KEY_HEIGHT, getInteger(MediaFormat.KEY_HEIGHT))
        if (containsKey(MediaFormat.KEY_SAMPLE_RATE)) copy.setInteger(MediaFormat.KEY_SAMPLE_RATE, getInteger(MediaFormat.KEY_SAMPLE_RATE))
        if (containsKey(MediaFormat.KEY_CHANNEL_COUNT)) copy.setInteger(MediaFormat.KEY_CHANNEL_COUNT, getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        if (containsKey(MediaFormat.KEY_AAC_PROFILE)) copy.setInteger(MediaFormat.KEY_AAC_PROFILE, getInteger(MediaFormat.KEY_AAC_PROFILE))
        if (containsKey("csd-0")) {
            val src = getByteBuffer("csd-0")!!
            val dst = ByteBuffer.allocate(src.remaining()).put(src.duplicate())
            dst.flip()
            copy.setByteBuffer("csd-0", dst)
        }
        if (containsKey("csd-1")) {
            val src = getByteBuffer("csd-1")!!
            val dst = ByteBuffer.allocate(src.remaining()).put(src.duplicate())
            dst.flip()
            copy.setByteBuffer("csd-1", dst)
        }
        return copy
    }

    private fun tryStart() {
        if (started || released) return
        val v = videoFormat ?: return
        val a = audioFormat ?: return
        try {
            val m = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            videoTrack = m.addTrack(v)
            audioTrack = m.addTrack(a)
            m.start()
            muxer = m
            started = true
            baseEpochUs = System.nanoTime() / 1000L
            lastVideoPtsUs = -1L
            lastAudioPtsUs = -1L
        } catch (_: Exception) {
            runCatching { muxer?.release() }
            muxer = null
            started = false
        }
    }

    private fun monotonicPtsUs(rawPtsUs: Long, lastPtsUs: Long): Long {
        val nowRel = ((System.nanoTime() / 1000L) - baseEpochUs).coerceAtLeast(0L)
        val candidate = if (rawPtsUs >= 0L) rawPtsUs else nowRel
        val chosen = if (kotlin.math.abs(candidate - nowRel) > 5_000_000L) nowRel else candidate
        return maxOf(chosen, lastPtsUs + 1L)
    }

    @Synchronized
    fun writeVideo(data: ByteArray, keyframe: Boolean, ptsUs: Long) {
        if (!started || released || videoTrack < 0 || data.isEmpty()) return
        val m = muxer ?: return
        try {
            val safePts = monotonicPtsUs(ptsUs, lastVideoPtsUs)
            lastVideoPtsUs = safePts
            var buf = videoBuf
            if (buf == null || buf.capacity() < data.size) {
                buf = ByteBuffer.allocateDirect(maxOf(data.size, 256 * 1024))
                videoBuf = buf
            }
            buf.clear()
            buf.put(data)
            buf.flip()
            info.set(0, data.size, safePts, if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            m.writeSampleData(videoTrack, buf, info)
        } catch (_: Exception) {}
    }

    @Synchronized
    fun writeAudio(data: ByteArray, ptsUs: Long) {
        if (!started || released || audioTrack < 0 || data.isEmpty()) return
        val m = muxer ?: return
        try {
            val safePts = monotonicPtsUs(ptsUs, lastAudioPtsUs)
            lastAudioPtsUs = safePts
            var buf = audioBuf
            if (buf == null || buf.capacity() < data.size) {
                buf = ByteBuffer.allocateDirect(maxOf(data.size, 16 * 1024))
                audioBuf = buf
            }
            buf.clear()
            buf.put(data)
            buf.flip()
            info.set(0, data.size, safePts, 0)
            m.writeSampleData(audioTrack, buf, info)
        } catch (_: Exception) {}
    }

    @Synchronized
    fun stop() {
        if (released) return
        released = true
        val wasStarted = started
        started = false
        val m = muxer
        muxer = null
        videoTrack = -1
        audioTrack = -1
        videoFormat = null
        audioFormat = null
        videoBuf = null
        audioBuf = null
        if (m != null) {
            if (wasStarted) runCatching { m.stop() }
            runCatching { m.release() }
        }
    }
}

class StreamConfig(map: Map<String, *>) {
    val url: String = map["streamUrl"] as? String ?: ""
    val width: Int = (map["width"] as? Number)?.toInt() ?: 1280
    val height: Int = (map["height"] as? Number)?.toInt() ?: 720
    val fps: Int = (map["fps"] as? Number)?.toInt() ?: 30
    val videoBitrate: Int = (map["videoBitrate"] as? Number)?.toInt() ?: 2500000
    val audioBitrate: Int = (map["audioBitrate"] as? Number)?.toInt() ?: 128000
    val audioEnabled: Boolean = map["audioEnabled"] as? Boolean ?: true
    val autoReconnect: Boolean = map["autoReconnect"] as? Boolean ?: true
    val recordLocal: Boolean = map["recordLocal"] as? Boolean ?: false
    val landscape: Boolean = (map["orientation"] as? String) == "landscape"
    val source: String = map["source"] as? String ?: "cam"
}

class LiveEngine(
    private val context: Context,
    private val onStats: (Map<String, Any?>) -> Unit,
    private val onLog: (String) -> Unit,
) {
    private var glThread: HandlerThread? = null
    private var gl: Handler? = null

    private var compositor: GlCompositor? = null
    private var camera: Camera2Source? = null
    private var overlayComposer: OverlayComposer? = null
    @Volatile private var overlayRawJson: String? = null
    @Volatile private var overlaySpec = OverlaySpec(null)
    @Volatile private var clockVisibleState = false
    @Volatile private var clockRunningState = false
    @Volatile private var clockSecondsState = 0
    private var pipPlayer: MediaPlayer? = null

    private var publisher: RtmpPublisher? = null
    private var videoEncoder: H264Encoder? = null
    private var audioEncoder: AacEncoder? = null
    private var ingestServer: RtmpIngestServer? = null
    private var videoDecoder: H264Decoder? = null
    private var audioDecoder: AacDecoder? = null
    private var recorder: Mp4Recorder? = null

    private var previewSurface: Surface? = null
    private var previewW = 720
    private var previewH = 1280

    @Volatile private var renderRunning = false
    private var lastFrameNs = 0L
    private var config = StreamConfig(emptyMap<String, Any?>())
    private var micOn = true
    private var useIngest = false
    @Volatile private var switchingSource = false

    @Volatile var previewing = false; private set
    @Volatile var streaming = false; private set
    @Volatile var recording = false; private set
    @Volatile var serverRunning = false; private set
    @Volatile var serverClients = 0; private set
    @Volatile private var framesIn = 0L
    @Volatile private var bytesOut = 0L
    @Volatile private var streamStartMs = 0L
    @Volatile private var lastError: String? = null
    private var currentSource = "cam"

    private val glReady get() = compositor?.ready == true

    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (streaming || serverRunning || recording) {
                pushStats()
                statsHandler.postDelayed(this, 1000L)
            }
        }
    }

    private fun startStatsTimer() {
        statsHandler.removeCallbacks(statsRunnable)
        statsHandler.postDelayed(statsRunnable, 1000L)
    }

    private fun stopStatsTimer() {
        statsHandler.removeCallbacks(statsRunnable)
    }

    private fun effectiveSize(): Pair<Int, Int> {
        val maxSide = maxOf(config.width, config.height)
        val minSide = minOf(config.width, config.height)
        return if (config.landscape) maxSide to minSide else minSide to maxSide
    }

    private val renderRunnable = object : Runnable {
        override fun run() {
            if (!renderRunning) return
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 0f else ((now - lastFrameNs) / 1_000_000_000.0).toFloat()
            lastFrameNs = now
            val fps = if (streaming) config.fps else 30
            val frameMs = (1000 / fps.coerceIn(10, 60)).toLong()
            val t0 = System.currentTimeMillis()
            try {
                renderOverlayFrame(dt)
                compositor?.draw(useIngest, overlaySpec.videoVisible)
            } catch (e: Exception) {
                onLog("render: ${e.message ?: ""}")
            }
            val spent = System.currentTimeMillis() - t0
            val delay = (frameMs - spent).coerceAtLeast(1L)
            if (renderRunning) {
                gl?.postDelayed(this, delay)
            }
        }
    }

    init {
        val ht = HandlerThread("livecast-gl")
        ht.start()
        glThread = ht
        gl = Handler(ht.looper)
        camera = Camera2Source(
            context = context,
            onLog = { msg -> onLog(msg) },
            onExternalDisconnected = {
                statsHandler.post {
                    if (currentSource == "hdmi" && !switchingSource) {
                        onLog("mất nguồn HDMI/UVC, tự động chuyển về camera máy")
                        setPreviewSource("cam")
                    }
                }
            },
        )
    }

    fun attachPreview(surface: Surface, width: Int, height: Int) {
        if (!surface.isValid) return
        previewSurface = surface
        previewW = if (width > 0) width else 720
        previewH = if (height > 0) height else 1280
        val rotation = camera?.refreshDisplayRotation() ?: 0
        val (ow, oh) = effectiveSize()
        gl?.post {
            if (!glReady) {
                val c = GlCompositor()
                if (c.init(surface, null, previewW, previewH)) {
                    c.setViewport(previewW, previewH)
                    c.setCameraRotation(rotation)
                    val source = camera
                    if (source?.currentCameraId != null) {
                        c.setSourceSize(source.sourceWidth, source.sourceHeight)
                        c.setCameraMirror(source.isFrontFacing)
                    } else {
                        c.setSourceSize(previewW, previewH)
                    }
                    compositor = c
                    val composer = OverlayComposer(ow, oh, context)
                    syncClockToComposer(composer)
                    overlayComposer = composer
                    c.setOverlay(composer.bitmap)
                    renderOverlayFrame(0f)
                    startRenderLoop()
                } else {
                    onLog("không tạo được OpenGL context")
                }
            } else {
                compositor?.setViewport(previewW, previewH)
                compositor?.setCameraRotation(rotation)
                val source = camera
                if (source?.currentCameraId != null) {
                    compositor?.setSourceSize(source.sourceWidth, source.sourceHeight)
                    compositor?.setCameraMirror(source.isFrontFacing)
                }
            }
        }
    }

    fun detachPreview() {
        previewSurface = null
    }

    private fun startRenderLoop() {
        if (renderRunning) return
        renderRunning = true
        lastFrameNs = 0L
        gl?.removeCallbacks(renderRunnable)
        gl?.post(renderRunnable)
    }

    private fun syncClockToComposer(composer: OverlayComposer) {
        composer.updateClockVisible(clockVisibleState)
        if (clockSecondsState == 0 && !clockRunningState) {
            composer.resetClock()
            composer.updateClockVisible(clockVisibleState)
        }
    }

    private fun buildOverlaySpecWithClock(rawJson: String?): OverlaySpec {
        val base = if (rawJson.isNullOrEmpty()) JSONObject() else runCatching { JSONObject(rawJson) }.getOrElse { JSONObject() }
        base.put("clockVisible", clockVisibleState)
        base.put("clockRunning", clockRunningState)
        base.put("clockSeconds", clockSecondsState)
        return OverlaySpec(base.toString())
    }

    private fun renderOverlayFrame(dt: Float) {
        val (ow, oh) = effectiveSize()
        var composer = overlayComposer
        if (composer == null || composer.bitmap.width != ow || composer.bitmap.height != oh) {
            val prevSec = composer?.clockSeconds() ?: clockSecondsState
            clockSecondsState = prevSec
            overlayComposer?.release()
            composer = OverlayComposer(ow, oh, context)
            overlaySpec = buildOverlaySpecWithClock(overlayRawJson)
            composer.updateClockVisible(clockVisibleState)
            overlayComposer = composer
            compositor?.setOverlay(composer.bitmap)
        }
        composer.render(overlaySpec, dt)
        clockSecondsState = composer.clockSeconds()
        compositor?.notifyOverlayChanged()
    }

    fun setOverlay(json: String) {
        overlayRawJson = json
        val oldVideo = overlaySpec.videoPath
        val parsed = OverlaySpec(json)
        clockVisibleState = parsed.clockVisible
        clockRunningState = parsed.clockRunning
        clockSecondsState = parsed.clockSeconds
        overlaySpec = parsed
        if (oldVideo != overlaySpec.videoPath) {
            setupPip(overlaySpec.videoPath)
        }
        gl?.post {
            overlayComposer?.let { composer ->
                composer.updateClockVisible(clockVisibleState)
                if (clockRunningState) composer.startClock() else composer.pauseClock()
                composer.invalidateAssets()
            }
        }
    }

    fun setClockVisible(visible: Boolean) {
        clockVisibleState = visible
        overlaySpec = buildOverlaySpecWithClock(overlayRawJson)
        gl?.post { overlayComposer?.updateClockVisible(visible) }
    }

    fun startClock() {
        clockVisibleState = true
        clockRunningState = true
        overlaySpec = buildOverlaySpecWithClock(overlayRawJson)
        gl?.post { overlayComposer?.startClock() }
    }

    fun pauseClock() {
        clockRunningState = false
        overlaySpec = buildOverlaySpecWithClock(overlayRawJson)
        gl?.post { overlayComposer?.pauseClock() }
    }

    fun resetClock() {
        clockRunningState = false
        clockSecondsState = 0
        overlaySpec = buildOverlaySpecWithClock(overlayRawJson)
        gl?.post { overlayComposer?.resetClock() }
    }

    private fun releasePip() {
        runCatching { pipPlayer?.stop() }
        runCatching { pipPlayer?.release() }
        pipPlayer = null
    }

    private fun setupPip(path: String?) {
        releasePip()
        val surface = compositor?.pipSurface() ?: return
        if (path.isNullOrEmpty() || !surface.isValid) return
        try {
            val mp = MediaPlayer()
            mp.setDataSource(path)
            mp.setSurface(surface)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnPreparedListener { it.start() }
            mp.setOnErrorListener { _, _, _ ->
                releasePip()
                true
            }
            mp.prepareAsync()
            pipPlayer = mp
        } catch (e: Exception) {
            onLog("video PiP lỗi: ${e.message ?: ""}")
            releasePip()
        }
    }

    fun setPreviewSource(source: String): Boolean {
        if (switchingSource) return false
        switchingSource = true
        return try {
            val target = if (source == "hdmi") "hdmi" else "cam"
            currentSource = target
            useIngest = false
            val c = compositor
            val st = c?.cameraSurfaceTexture()
            if (c == null || st == null) {
                onLog("preview chưa sẵn sàng")
                return false
            }
            val (tw, th) = effectiveSize()
            camera?.rememberTexture(st)
            previewing = true
            val ok = camera?.start(
                st,
                preferExternal = target == "hdmi",
                preferFront = false,
                targetWidth = tw,
                targetHeight = th,
                targetFps = config.fps,
            ) ?: false
            if (ok) {
                val cam = camera
                c.setCameraRotation(cam?.displayRotationDegrees ?: 0)
                c.setSourceSize(cam?.sourceWidth ?: 1280, cam?.sourceHeight ?: 720)
                c.setCameraMirror(cam?.isFrontFacing == true)
                pushStats()
            }
            ok
        } finally {
            switchingSource = false
        }
    }

    fun setZoom(zoom: Float): Boolean {
        if (currentSource != "cam") return false
        return camera?.setZoom(zoom.coerceIn(1.0f, 5.0f)) ?: false
    }

    fun setIngestViewEnabled(enabled: Boolean, port: Int = ingestPort): Boolean {
        ingestPort = port
        if (!enabled) {
            useIngest = false
            runCatching { videoDecoder?.stop() }
            videoDecoder = null
            runCatching { audioDecoder?.stop() }
            audioDecoder = null
            pushStats()
            return true
        }
        if (!startServer(port)) return false
        val surface = compositor?.ingestSurface() ?: run {
            onLog("chưa có surface nhận luồng")
            return false
        }
        if (videoDecoder == null) {
            val d = H264Decoder(surface) { onLog(it) }
            if (!d.configure(config.width, config.height)) return false
            videoDecoder = d
        }
        useIngest = true
        previewing = true
        pushStats()
        return true
    }

    fun startPreview(source: String): Boolean {
        val normalized = if (source == "hdmi") "hdmi" else "cam"
        return setPreviewSource(normalized)
    }

    fun stopPreview() {
        camera?.stop()
        previewing = false
    }

    fun switchCamera(): Boolean {
        val (tw, th) = effectiveSize()
        val ok = camera?.switchToNext(tw, th) ?: false
        if (ok) {
            val cam = camera
            compositor?.setCameraRotation(cam?.displayRotationDegrees ?: 0)
            compositor?.setSourceSize(cam?.sourceWidth ?: 1280, cam?.sourceHeight ?: 720)
            compositor?.setCameraMirror(cam?.isFrontFacing == true)
        }
        return ok
    }

    private var ingestPort = 1935

    fun startServer(port: Int): Boolean {
        ingestPort = port
        if (serverRunning) return true
        val server = RtmpIngestServer(port, object : RtmpIngestServer.Listener {
            override fun onPublishStart() { serverClients = 1; previewing = true; pushStats() }
            override fun onVideoConfig(sps: ByteArray, pps: ByteArray) { videoDecoder?.setCsd(sps, pps) }
            override fun onVideoFrame(data: ByteArray, isKeyframe: Boolean, ptsMs: Long) {
                framesIn++
                videoDecoder?.feed(data, ptsMs)
                videoDecoder?.drainNow()
            }
            override fun onAudioConfig(asc: ByteArray) {
                if (micOn) {
                    val ad = AacDecoder { onLog(it) }
                    if (ad.start(asc)) audioDecoder = ad
                }
            }
            override fun onAudioFrame(data: ByteArray, ptsMs: Long) { audioDecoder?.feed(data, ptsMs) }
            override fun onPublishStop() { serverClients = 0; pushStats() }
        }) { onLog(it) }
        val ok = server.start()
        if (ok) {
            ingestServer = server
            serverRunning = true
            pushStats()
            startStatsTimer()
        }
        return ok
    }

    fun stopServer() { stopIngestItems(); pushStats() }

    private fun stopIngestItems() {
        useIngest = false
        runCatching { ingestServer?.stop() }
        ingestServer = null
        serverRunning = false
        serverClients = 0
        runCatching { videoDecoder?.stop() }
        videoDecoder = null
        runCatching { audioDecoder?.stop() }
        audioDecoder = null
        if (!streaming && !recording) stopStatsTimer()
    }

    fun startStream(map: Map<String, *>): Boolean {
        if (streaming) return true
        config = StreamConfig(map)
        micOn = config.audioEnabled
        lastError = null
        if (config.recordLocal) startRecording()
        val g = gl ?: return false
        var ok = false
        val latch = CountDownLatch(1)
        g.post {
            try {
                val (w, h) = effectiveSize()
                val enc = H264Encoder(
                    w, h, config.fps, config.videoBitrate,
                    onConfig = { sps, pps -> publisher?.sendVideoConfig(sps, pps) },
                    onFrame = { data, key, pts ->
                        bytesOut += data.size
                        publisher?.sendVideo(data, key, pts)
                    },
                    onLog = { onLog(it) },
                    onFormat = { f -> if (recording) recorder?.setVideoFormat(f) },
                    onAnnexBFrame = { data, key, pts ->
                        if (recording) recorder?.writeVideo(data, key, pts)
                    },
                )
                if (enc.start()) {
                    videoEncoder = enc
                    val encSurface = enc.inputSurface
                    if (encSurface != null) {
                        ok = compositor?.attachEncoderSurface(encSurface, w, h) == true
                    }
                }
            } catch (e: Exception) {
                onLog("bắt đầu encode lỗi: ${e.message ?: ""}")
            } finally {
                latch.countDown()
            }
        }
        runCatching { latch.await(3, TimeUnit.SECONDS) }
        if (!ok) {
            onLog("không khởi động được bộ mã hoá")
            if (recording) stopRecording()
            return false
        }

        publisher = RtmpPublisher(
            config.url,
            onLog = { onLog(it) },
            onDisconnected = {
                streaming = false
                pushStats()
            },
        )
        Thread {
            val connected = publisher?.connect() ?: false
            if (connected) {
                val (mw, mh) = effectiveSize()
                publisher?.sendMetadata(
                    mw, mh, config.fps, config.videoBitrate, config.audioBitrate
                )
                startAudio()
                videoEncoder?.sendCachedConfig()
                audioEncoder?.sendCachedConfig()
                streaming = true
                streamStartMs = System.currentTimeMillis()
                videoEncoder?.requestKeyframe()
                pushStats()
                startStatsTimer()
            } else {
                lastError = "Không kết nối được máy chủ RTMP"
                onLog(lastError!!)
                stopStreamInternal()
                pushStats()
            }
        }.also { it.isDaemon = true; it.start() }
        return true
    }

    private fun startAudio() {
        if (!config.audioEnabled) return
        val enc = AacEncoder(
            sampleRate = 44100,
            channelCount = 1,
            bitrate = config.audioBitrate,
            onConfig = { asc -> publisher?.sendAudioConfig(asc) },
            onFrame = { data, pts ->
                publisher?.sendAudio(data, pts)
                if (recording) recorder?.writeAudio(data, pts)
            },
            onLog = { onLog(it) },
            onFormat = { f -> if (recording) recorder?.setAudioFormat(f) },
        )
        if (enc.start()) {
            audioEncoder = enc
            enc.sendCachedConfig()
        } else {
            onLog("không mở được micro")
        }
    }

    fun stopStream() { stopStreamInternal(); pushStats() }

    private fun stopStreamInternal() {
        streaming = false
        val pub = publisher
        publisher = null
        runCatching { pub?.close() }

        val aEnc = audioEncoder
        audioEncoder = null
        runCatching { aEnc?.stop() }

        val vEnc = videoEncoder
        videoEncoder = null
        gl?.post {
            runCatching {
                compositor?.detachEncoderSurface()
                vEnc?.stop()
            }
        }
        if (recording) stopRecording()
        if (!serverRunning) stopStatsTimer()
        streamStartMs = 0
        bytesOut = 0
        framesIn = 0
    }

    fun setMic(enabled: Boolean) {
        micOn = enabled
        if (!enabled) {
            runCatching { audioEncoder?.stop() }
            audioEncoder = null
        } else if (streaming && audioEncoder == null) {
            startAudio()
        }
    }

    fun setPort(port: Int) { ingestPort = port }

    fun startRecording(): Boolean {
        if (recording && recorder != null) return true
        val dir = File(context.getExternalFilesDir(null), "recordings")
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val f = File(dir, "livecast_$stamp.mp4")
        val r = Mp4Recorder(f.absolutePath)
        recorder = r
        recording = true
        onLog("ghi bản sao: ${f.name}")
        startStatsTimer()
        return true
    }

    fun stopRecording() {
        recording = false
        val r = recorder
        recorder = null
        runCatching { r?.stop() }
        if (!streaming && !serverRunning) stopStatsTimer()
    }

    private fun pushStats() {
        val stats = mapOf(
            "previewing" to previewing,
            "streaming" to streaming,
            "recording" to recording,
            "serverRunning" to serverRunning,
            "serverClients" to serverClients,
            "bitrateKbps" to ((bytesOut * 8L) / 1000L).toInt(),
            "seconds" to if (streamStartMs > 0) ((System.currentTimeMillis() - streamStartMs) / 1000).toInt() else 0,
            "error" to lastError,
            "framesIn" to framesIn.toInt(),
            "source" to currentSource,
        )
        bytesOut = 0
        statsHandler.post { onStats(stats) }
    }

    fun release() {
        renderRunning = false
        stopStatsTimer()
        statsHandler.removeCallbacksAndMessages(null)
        gl?.removeCallbacks(renderRunnable)
        releasePip()
        stopStreamInternal()
        stopIngestItems()
        camera?.stop()
        gl?.post {
            runCatching { overlayComposer?.release() }
            overlayComposer = null
            runCatching { compositor?.release() }
        }
        runCatching { glThread?.quitSafely() }
        glThread = null
        gl = null
    }
}
