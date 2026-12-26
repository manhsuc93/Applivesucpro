package com.zaka.livecast.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max

/** Thông số overlay do UI Flutter gửi xuống (JSON). */
class OverlaySpec(json: String?) {
    var scoreVisible = false
    var teamA = "HOME"
    var teamB = "AWAY"
    var scoreA = 0
    var scoreB = 0
    var scoreX = 0.08f
    var scoreY = 0.08f
    var scoreScale = 1f

    var clockVisible = false
    var clockRunning = false
    var clockSeconds = 0

    var marqueeVisible = false
    var marqueeText = ""
    var marqueeSpeed = 120f
    var marqueeY = 0.90f
    var marqueeScale = 1f

    var logoVisible = false
    var logoPath: String? = null
    var logoX = 0.14f
    var logoY = 0.12f
    var logoScale = 1f

    var imageVisible = false
    var imagePath: String? = null
    var imageX = 0.5f
    var imageY = 0.5f
    var imageScale = 1f

    var videoVisible = false
    var videoPath: String? = null

    init {
        if (!json.isNullOrEmpty()) {
            runCatching { parse(JSONObject(json)) }
        }
    }

    private fun parse(o: JSONObject) {
        scoreVisible = o.optBoolean("scoreVisible", false)
        teamA = o.optString("teamA", "HOME")
        teamB = o.optString("teamB", "AWAY")
        scoreA = o.optInt("scoreA", 0)
        scoreB = o.optInt("scoreB", 0)
        scoreX = o.optDouble("scoreX", 0.08).toFloat()
        scoreY = o.optDouble("scoreY", 0.08).toFloat()
        scoreScale = o.optDouble("scoreScale", 1.0).toFloat()

        clockVisible = o.optBoolean("clockVisible", false)
        clockRunning = o.optBoolean("clockRunning", false)
        clockSeconds = o.optInt("clockSeconds", 0).coerceAtLeast(0)

        marqueeVisible = o.optBoolean("marqueeVisible", false)
        marqueeText = o.optString("marqueeText", "")
        marqueeSpeed = o.optDouble("marqueeSpeed", 120.0).toFloat()
        marqueeY = o.optDouble("marqueeY", 0.9).toFloat()
        marqueeScale = o.optDouble("marqueeScale", 1.0).toFloat()
        logoVisible = o.optBoolean("logoVisible", false)
        logoPath = o.optString("logoPath", "").ifEmpty { null }
        logoX = o.optDouble("logoX", 0.14).toFloat()
        logoY = o.optDouble("logoY", 0.12).toFloat()
        logoScale = o.optDouble("logoScale", 1.0).toFloat()
        imageVisible = o.optBoolean("imageVisible", false)
        imagePath = o.optString("imagePath", "").ifEmpty { null }
        imageX = o.optDouble("imageX", 0.5).toFloat()
        imageY = o.optDouble("imageY", 0.5).toFloat()
        imageScale = o.optDouble("imageScale", 1.0).toFloat()
        videoVisible = o.optBoolean("videoVisible", false)
        videoPath = o.optString("videoPath", "").ifEmpty { null }
    }
}

/** Vẽ overlay lên Bitmap cùng độ phân giải khung hình để GL ghép vào video. */
class OverlayComposer(
    val width: Int,
    val height: Int,
    private val appContext: Context? = null,
) {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val marqueePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val marqueeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }

    private var logoBitmap: Bitmap? = null
    private var logoLoadedFrom: String? = null
    private var imageBitmap: Bitmap? = null
    private var imageLoadedFrom: String? = null

    private var marqueeOffset = 0f

    // Đồng hồ bấm giờ đơn giản (tính bằng giây)
    @Volatile var clockVisible = false
        private set
    @Volatile var clockRunning = false
        private set
    private var clockElapsedSec = 0.0
    private var syncedFromSpec = false

    fun updateClockVisible(visible: Boolean) {
        clockVisible = visible
    }

    fun startClock() {
        clockVisible = true
        clockRunning = true
    }

    fun pauseClock() {
        clockRunning = false
    }

    fun resetClock() {
        clockRunning = false
        clockElapsedSec = 0.0
    }

    fun clockSeconds(): Int = clockElapsedSec.toInt()

    fun render(spec: OverlaySpec, dtSeconds: Float) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val dt = dtSeconds.coerceAtLeast(0f)
        if (!syncedFromSpec) {
            clockVisible = spec.clockVisible
            clockRunning = spec.clockRunning
            clockElapsedSec = spec.clockSeconds.toDouble()
            syncedFromSpec = true
        }
        if (clockRunning) {
            clockElapsedSec += dt
        }

        if (spec.logoVisible) {
            val bmp = loadBitmap(spec.logoPath, isLogo = true)
            if (bmp != null) drawAt(bmp, spec.logoX, spec.logoY, spec.logoScale, maxFrac = 0.22f)
        }
        if (spec.imageVisible) {
            val bmp = loadBitmap(spec.imagePath, isLogo = false)
            if (bmp != null) drawAt(bmp, spec.imageX, spec.imageY, spec.imageScale, maxFrac = 0.6f)
        }
        if (spec.marqueeVisible) drawMarquee(spec, dt)
        if (spec.scoreVisible) drawScore(spec)
    }

    private fun drawScore(spec: OverlaySpec) {
        val s = spec.scoreScale.coerceIn(0.4f, 3.5f)
        val panelW = (width * 0.62f * s).coerceAtMost(width * 0.94f)
        val panelH = (height * 0.085f * s).coerceAtMost(height * 0.35f)
        val clockH = if (clockVisible) panelH * 0.34f else 0f
        val clockGap = if (clockVisible) panelH * 0.06f else 0f
        val totalH = panelH + clockH + clockGap

        val marginX = width * 0.02f
        val marginY = height * 0.02f

        val rawCx = spec.scoreX * width
        val effectiveScoreY = if (spec.scoreY > 0.72f) 0.08f else spec.scoreY
        val rawCy = effectiveScoreY * height

        val cx = if (panelW + marginX * 2f >= width) {
            width / 2f
        } else {
            rawCx.coerceIn(panelW / 2f + marginX, width - panelW / 2f - marginX)
        }

        val minCy = totalH / 2f + marginY
        val maxCy = max(minCy, height - totalH / 2f - marginY)
        var cy = if (totalH + marginY * 2f >= height) {
            minCy
        } else {
            rawCy.coerceIn(minCy, maxCy)
        }

        if (spec.marqueeVisible && spec.marqueeText.isNotEmpty()) {
            val marqueeScaleSafe = spec.marqueeScale.coerceIn(0.5f, 2.5f)
            val marqueeTextSize = height * 0.045f * marqueeScaleSafe
            val marqueeBandH = marqueeTextSize * 1.9f
            val marqueeTop = (spec.marqueeY * height - marqueeBandH / 2f)
                .coerceIn(0f, max(0f, height - marqueeBandH))
            val scoreBottom = cy + totalH / 2f
            if (scoreBottom > marqueeTop) {
                val aboveCy = marqueeTop - marginY - totalH / 2f
                cy = if (aboveCy >= minCy) aboveCy else minCy
            }
        }

        val topAll = cy - totalH / 2f
        val rect = RectF(cx - panelW / 2f, topAll + clockH + clockGap, cx + panelW / 2f, topAll + totalH)

        if (clockVisible) {
            val sec = clockElapsedSec.toInt()
            val timeStr = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
            clockPaint.textSize = clockH * 0.72f
            val pillW = (clockPaint.measureText(timeStr) + clockH * 0.9f).coerceAtMost(panelW * 0.45f)
            val pillRect = RectF(rect.centerX() - pillW / 2f, topAll, rect.centerX() + pillW / 2f, topAll + clockH)
            boxPaint.color = if (clockRunning) Color.argb(235, 185, 28, 28) else Color.argb(220, 31, 41, 55)
            canvas.drawRoundRect(pillRect, clockH * 0.45f, clockH * 0.45f, boxPaint)
            clockPaint.color = Color.WHITE
            clockPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(timeStr, pillRect.centerX(), pillRect.centerY() + clockPaint.textSize * 0.35f, clockPaint)
        }

        boxPaint.color = Color.argb(210, 12, 16, 22)
        canvas.drawRoundRect(rect, panelH * 0.28f, panelH * 0.28f, boxPaint)
        boxPaint.color = Color.argb(255, 229, 57, 53)
        canvas.drawRoundRect(
            RectF(rect.left, rect.top, rect.left + panelW * 0.06f, rect.bottom),
            panelH * 0.2f, panelH * 0.2f, boxPaint
        )

        val scoreSize = panelH * 0.62f
        scorePaint.color = Color.WHITE
        scorePaint.textAlign = Paint.Align.CENTER
        scorePaint.textSize = scoreSize
        val baseY = rect.centerY() + scoreSize * 0.36f

        val scoreText = "${spec.scoreA} : ${spec.scoreB}"
        canvas.drawText(scoreText, rect.centerX(), baseY, scorePaint)

        val nameSize = panelH * 0.30f
        scorePaint.textSize = nameSize
        scorePaint.color = Color.argb(230, 255, 255, 255)
        scorePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(clip(spec.teamA, 10), rect.left + panelW * 0.09f, rect.centerY() + nameSize * 0.34f, scorePaint)
        scorePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(clip(spec.teamB, 10), rect.right - panelW * 0.03f, rect.centerY() + nameSize * 0.34f, scorePaint)
        scorePaint.textAlign = Paint.Align.CENTER
    }

    private fun drawMarquee(spec: OverlaySpec, dtSeconds: Float) {
        val text = spec.marqueeText
        if (text.isEmpty()) return
        val scaleSafe = spec.marqueeScale.coerceIn(0.5f, 2.5f)
        val textSize = height * 0.045f * scaleSafe
        marqueePaint.textSize = textSize
        marqueePaint.textAlign = Paint.Align.LEFT
        marqueePaint.color = Color.WHITE

        val textWidth = marqueePaint.measureText(text)
        val bandH = textSize * 1.9f
        val y = spec.marqueeY * height
        val top = (y - bandH / 2).coerceIn(0f, max(0f, height - bandH))
        marqueeBgPaint.color = Color.argb(150, 0, 0, 0)
        canvas.drawRect(0f, top, width.toFloat(), top + bandH, marqueeBgPaint)

        marqueeOffset -= spec.marqueeSpeed * dtSeconds
        if (marqueeOffset < -textWidth) marqueeOffset = width.toFloat()
        val baseY = top + bandH / 2 + textSize * 0.35f
        canvas.drawText(text, marqueeOffset, baseY, marqueePaint)
        if (marqueeOffset + textWidth < width) {
            canvas.drawText(text, marqueeOffset + textWidth + width * 0.08f, baseY, marqueePaint)
        }
    }

    private fun drawAt(bmp: Bitmap, xFrac: Float, yFrac: Float, scale: Float, maxFrac: Float) {
        val maxW = width * maxFrac * scale
        val ratio = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(0.0001f)
        var w = maxW
        var h = w / ratio
        val maxH = height * maxFrac * scale
        if (h > maxH) {
            h = maxH
            w = h * ratio
        }
        val cx = xFrac * width
        val cy = yFrac * height
        val dst = Rect((cx - w / 2).toInt(), (cy - h / 2).toInt(), (cx + w / 2).toInt(), (cy + h / 2).toInt())
        canvas.drawBitmap(bmp, null, dst, paint)
    }

    private fun clip(s: String, max: Int): String = if (s.length <= max) s else s.substring(0, max - 1) + "…"

    private fun loadBitmap(path: String?, isLogo: Boolean): Bitmap? {
        if (path.isNullOrEmpty()) return null
        val cached = if (isLogo) logoBitmap else imageBitmap
        val cachedFrom = if (isLogo) logoLoadedFrom else imageLoadedFrom
        if (cached != null && !cached.isRecycled && cachedFrom == path) return cached

        val maxDim = if (isLogo) 512 else 1024
        val decoded = decodeBounded(path, maxDim) ?: return null
        val prev = cached
        if (isLogo) {
            logoBitmap = decoded
            logoLoadedFrom = path
        } else {
            imageBitmap = decoded
            imageLoadedFrom = path
        }
        if (prev != null && prev !== decoded && !prev.isRecycled) {
            runCatching { prev.recycle() }
        }
        return decoded
    }

    private fun decodeBounded(path: String, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decodeRaw(path, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return null

        var sample = 1
        while (max(outW / sample, outH / sample) > maxDim) {
            sample *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sample
        }
        val bmp = decodeRaw(path, opts) ?: return null
        val largest = max(bmp.width, bmp.height)
        if (largest <= maxDim) return bmp
        val scale = maxDim.toFloat() / largest.toFloat()
        val scaled = runCatching {
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        }.getOrNull() ?: return bmp
        if (scaled !== bmp && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
        return scaled
    }

    private fun decodeRaw(path: String, opts: BitmapFactory.Options): Bitmap? {
        if (path.startsWith("content://")) {
            val resolver = appContext?.contentResolver ?: return null
            return runCatching {
                resolver.openInputStream(Uri.parse(path))?.use { BitmapFactory.decodeStream(it, null, opts) }
            }.getOrNull()
        }
        val normalized = if (path.startsWith("file://")) Uri.parse(path).path ?: path else path
        val f = File(normalized)
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(normalized, opts) }.getOrNull()
    }

    fun invalidateAssets() {
        logoLoadedFrom = null
        imageLoadedFrom = null
    }

    fun release() {
        logoLoadedFrom = null
        imageLoadedFrom = null
        runCatching { logoBitmap?.recycle() }
        runCatching { imageBitmap?.recycle() }
        runCatching { bitmap.recycle() }
        logoBitmap = null
        imageBitmap = null
    }
}
