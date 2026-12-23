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
import java.io.File

class OverlayComposer(
    val width: Int,
    val height: Int,
    private val appContext: Context? = null,
) {
    val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val marqueeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }

    private var logoBitmap: Bitmap? = null
    private var logoLoadedFrom: String? = null
    private var imageBitmap: Bitmap? = null
    private var imageLoadedFrom: String? = null

    private var marqueeOffset = 0f

    fun render(spec: OverlaySpec, dtSeconds: Float) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        if (spec.logoVisible) {
            loadBitmap(spec.logoPath, isLogo = true)?.let {
                drawAt(it, spec.logoX, spec.logoY, spec.logoScale, maxFrac = 0.22f)
            }
        }
        if (spec.imageVisible) {
            loadBitmap(spec.imagePath, isLogo = false)?.let {
                drawAt(it, spec.imageX, spec.imageY, spec.imageScale, maxFrac = 0.6f)
            }
        }
        if (spec.scoreVisible) drawScore(spec)
        if (spec.marqueeVisible) drawMarquee(spec, dtSeconds)
    }

    private fun drawScore(spec: OverlaySpec) {
        val s = spec.scoreScale
        val panelW = width * 0.62f * s
        val panelH = height * 0.085f * s
        val cx = spec.scoreX * width
        val cy = spec.scoreY * height
        val rect = RectF(cx - panelW / 2, cy - panelH / 2, cx + panelW / 2, cy + panelH / 2)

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
        canvas.drawText("${spec.scoreA} : ${spec.scoreB}", rect.centerX(), baseY, scorePaint)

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
        val textSize = height * 0.045f * spec.marqueeScale
        scorePaint.textSize = textSize
        scorePaint.textAlign = Paint.Align.LEFT
        scorePaint.color = Color.WHITE

        val textWidth = scorePaint.measureText(text)
        val bandH = textSize * 1.9f
        val y = spec.marqueeY * height
        val top = (y - bandH / 2).coerceIn(0f, height - bandH)
        marqueeBgPaint.color = Color.argb(150, 0, 0, 0)
        canvas.drawRect(0f, top, width.toFloat(), top + bandH, marqueeBgPaint)

        marqueeOffset -= spec.marqueeSpeed * dtSeconds
        if (marqueeOffset < -textWidth) marqueeOffset = width.toFloat()
        val baseY = top + bandH / 2 + textSize * 0.35f
        canvas.drawText(text, marqueeOffset, baseY, scorePaint)
        if (marqueeOffset + textWidth < width) {
            canvas.drawText(text, marqueeOffset + textWidth + width * 0.08f, baseY, scorePaint)
        }
    }

    private fun drawAt(bmp: Bitmap, xFrac: Float, yFrac: Float, scale: Float, maxFrac: Float) {
        val maxW = width * maxFrac * scale
        val ratio = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(0.0001f)
        var w = maxW
        var h = w / ratio
        val maxH = height * maxFrac * scale
        if (h > maxH) { h = maxH; w = h * ratio }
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

        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val decoded = decodeFromSource(path, opts) ?: return null
        if (isLogo) {
            logoBitmap = decoded
            logoLoadedFrom = path
        } else {
            imageBitmap = decoded
            imageLoadedFrom = path
        }
        return decoded
    }

    private fun decodeFromSource(path: String, opts: BitmapFactory.Options): Bitmap? {
        if (path.startsWith("content://")) {
            val resolver = appContext?.contentResolver ?: return null
            return runCatching {
                resolver.openInputStream(Uri.parse(path))?.use { BitmapFactory.decodeStream(it, null, opts) }
            }.getOrNull()
        }
        val f = File(path)
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(path, opts) }.getOrNull()
    }

    fun invalidateAssets() {
        logoLoadedFrom = null
        imageLoadedFrom = null
    }
}
