package com.zaka.livecast.gl

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Bộ compose OpenGL ES 2.0: 1-2 nguồn hình (camera / luồng RTMP vào / video PiP)
 * + layer overlay (bàn tỉ số, chữ chạy, logo, ảnh) -> xuất đồng thời ra
 * Surface của preview và Surface của encoder.
 */
class GlCompositor {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesProgram = 0
    private var tex2dProgram = 0

    private var aPosOes = 0
    private var aTexOes = 0
    private var uMatrixOes = 0
    private var uOes = 0
    private var aPos2d = 0
    private var aTex2d = 0
    private var u2d = 0

    var cameraTexId = 0
        private set
    var ingestTexId = 0
        private set
    var pipTexId = 0
        private set
    var overlayTexId = 0
        private set

    private var cameraTexture: SurfaceTexture? = null
    private var ingestTexture: SurfaceTexture? = null
    private var pipTexture: SurfaceTexture? = null

    private var overlayBitmap: Bitmap? = null
    private var overlayDirty = true
    private var overlayW = 0
    private var overlayH = 0

    private val texMatrix = FloatArray(16)
    private val identity = FloatArray(16)
    private var viewW = 1280
    private var viewH = 720
    private var encW = 0
    private var encH = 0
    private var srcW = 1280
    private var srcH = 720

    @Volatile
    var ready = false
        private set

    private val quad = floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)
    private var quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(quad.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quad); position(0) }

    fun attachEncoderSurface(surface: Surface, w: Int, h: Int): Boolean {
        if (!ready) return false
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, encoderSurface)
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        encoderSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        encW = w
        encH = h
        return encoderSurface != EGL14.EGL_NO_SURFACE
    }

    fun detachEncoderSurface() {
        if (!ready) return
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            try { EGL14.eglDestroySurface(display, encoderSurface) } catch (_: Exception) {}
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun init(preview: Surface, encoder: Surface?, srcWidth: Int, srcHeight: Int): Boolean {
        srcW = srcWidth
        srcH = srcHeight
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfig = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, numConfig, 0) || numConfig[0] == 0) {
            return false
        }
        config = configs[0]
        val ctxAttrs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttrs, 0)
        previewSurface = EGL14.eglCreateWindowSurface(display, config, preview, intArrayOf(EGL14.EGL_NONE), 0)
        if (previewSurface == EGL14.EGL_NO_SURFACE) return false
        if (encoder != null) {
            encoderSurface = EGL14.eglCreateWindowSurface(display, config, encoder, intArrayOf(EGL14.EGL_NONE), 0)
            encW = srcWidth
            encH = srcHeight
        }
        makeCurrent(previewSurface)
        buildPrograms()
        createTextures()
        Matrix.setIdentityM(identity, 0)
        ready = true
        return true
    }

    private fun makeCurrent(surface: EGLSurface) {
        EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun buildPrograms() {
        val oesVs = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPos;
            attribute vec4 aTex;
            varying vec2 vTex;
            void main() {
              gl_Position = aPos;
              vTex = (uTexMatrix * aTex).xy;
            }
        """.trimIndent()
        val oesFs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """.trimIndent()
        oesProgram = link(oesVs, oesFs)
        aPosOes = GLES20.glGetAttribLocation(oesProgram, "aPos")
        aTexOes = GLES20.glGetAttribLocation(oesProgram, "aTex")
        uMatrixOes = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        uOes = GLES20.glGetUniformLocation(oesProgram, "sTex")

        val v2 = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = aTex.xy; }
        """.trimIndent()
        val f2 = """
            precision mediump float;
            varying vec2 vTex;
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """.trimIndent()
        tex2dProgram = link(v2, f2)
        aPos2d = GLES20.glGetAttribLocation(tex2dProgram, "aPos")
        aTex2d = GLES20.glGetAttribLocation(tex2dProgram, "aTex")
        u2d = GLES20.glGetUniformLocation(tex2dProgram, "sTex")
    }

    private fun link(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }

    private fun createTextures() {
        cameraTexId = newOesTexture()
        ingestTexId = newOesTexture()
        pipTexId = newOesTexture()
        overlayTexId = newTex2d()
        cameraTexture = SurfaceTexture(cameraTexId).also { it.setOnFrameAvailableListener { } }
        ingestTexture = SurfaceTexture(ingestTexId).also { it.setOnFrameAvailableListener { } }
        pipTexture = SurfaceTexture(pipTexId).also { it.setOnFrameAvailableListener { } }
    }

    private fun newOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun newTex2d(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    fun cameraSurfaceTexture(): SurfaceTexture? = cameraTexture
    fun ingestSurfaceTexture(): SurfaceTexture? = ingestTexture
    fun pipSurfaceTexture(): SurfaceTexture? = pipTexture
    fun ingestSurface(): Surface? = ingestTexture?.let { Surface(it) }
    fun pipSurface(): Surface? = pipTexture?.let { Surface(it) }

    fun setViewport(w: Int, h: Int) {
        viewW = if (w > 0) w else 1
        viewH = if (h > 0) h else 1
    }

    fun setOverlay(bitmap: Bitmap?) {
        overlayBitmap = bitmap
        overlayDirty = true
    }

    fun notifyOverlayChanged() { overlayDirty = true }

    private fun uploadOverlay() {
        val bmp = overlayBitmap ?: return
        if (bmp.isRecycled) return
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        overlayW = bmp.width
        overlayH = bmp.height
        overlayDirty = false
    }

    /** Vẽ 1 khung hình ra cả preview và encoder. */
    fun draw(useIngest: Boolean, showPip: Boolean) {
        if (!ready) return
        try {
            cameraTexture?.updateTexImage()
            cameraTexture?.getTransformMatrix(texMatrix)
        } catch (_: Exception) {}
        if (useIngest) {
            try {
                ingestTexture?.updateTexImage()
                ingestTexture?.getTransformMatrix(texMatrix)
            } catch (_: Exception) {}
        }
        if (showPip) {
            try { pipTexture?.updateTexImage() } catch (_: Exception) {}
        }
        val tex = if (useIngest) ingestTexId else cameraTexId

        renderTo(previewSurface, viewW, viewH, tex, useIngest, showPip)
        if (encoderSurface != EGL14.EGL_NO_SURFACE && encW > 0 && encH > 0) {
            renderTo(encoderSurface, encW, encH, tex, useIngest, showPip)
        }
    }

    private fun renderTo(target: EGLSurface, targetW: Int, targetH: Int, tex: Int, _useIngest: Boolean, showPip: Boolean) {
        makeCurrent(target)
        GLES20.glViewport(0, 0, targetW, targetH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // 1) hình nền (camera hoặc luồng vào) — center-crop
        drawOes(tex, texMatrix, cropScale(srcW, srcH, targetW, targetH))

        // 2) video PiP
        if (showPip && pipTexture != null) {
            val m = FloatArray(16)
            val st = pipTexture
            try { st?.getTransformMatrix(m) } catch (_: Exception) { Matrix.setIdentityM(m, 0) }
            drawOesSub(pipTexId, m, 0.28f, 0.28f)
        }

        // 3) overlay
        if (overlayBitmap != null && !overlayBitmap!!.isRecycled) {
            if (overlayDirty) uploadOverlay()
            draw2d(overlayTexId)
        }
        EGL14.eglSwapBuffers(display, target)
    }

    private fun cropScale(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Float {
        if (srcW <= 0 || srcH <= 0) return 1f
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()
        // Trả về tỉ lệ phóng để phủ kín khung (crop), áp vào toạ độ vertex.
        return if (srcAspect > dstAspect) srcAspect / dstAspect else dstAspect / srcAspect
    }

    private fun drawOes(texId: Int, matrix: FloatArray, scale: Float) {
        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uOes, 0)
        GLES20.glUniformMatrix4fv(uMatrixOes, 1, false, matrix, 0)
        val verts = baseQuad(scaleAxisX(scale), scaleAxisY(scale), 0f, 0f, 1f)
        verts.position(0)
        GLES20.glEnableVertexAttribArray(aPosOes)
        GLES20.glVertexAttribPointer(aPosOes, 2, GLES20.GL_FLOAT, false, 16, verts)
        verts.position(2)
        GLES20.glEnableVertexAttribArray(aTexOes)
        GLES20.glVertexAttribPointer(aTexOes, 2, GLES20.GL_FLOAT, false, 16, verts)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosOes)
        GLES20.glDisableVertexAttribArray(aTexOes)
    }

    private fun drawOesSub(texId: Int, matrix: FloatArray, wFrac: Float, hFrac: Float) {
        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uOes, 0)
        GLES20.glUniformMatrix4fv(uMatrixOes, 1, false, matrix, 0)
        val cw = wFrac
        val ch = hFrac
        val cx = 1f - cw - 0.03f
        val cy = -1f + ch + 0.03f
        val verts = subQuad(cx, cy, cw, ch)
        verts.position(0)
        GLES20.glEnableVertexAttribArray(aPosOes)
        GLES20.glVertexAttribPointer(aPosOes, 2, GLES20.GL_FLOAT, false, 16, verts)
        verts.position(2)
        GLES20.glEnableVertexAttribArray(aTexOes)
        GLES20.glVertexAttribPointer(aTexOes, 2, GLES20.GL_FLOAT, false, 16, verts)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun draw2d(texId: Int) {
        GLES20.glUseProgram(tex2dProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glUniform1i(u2d, 0)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(aPos2d)
        GLES20.glVertexAttribPointer(aPos2d, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(aTex2d)
        GLES20.glVertexAttribPointer(aTex2d, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun scaleAxisX(scale: Float) = if (scale <= 1f) 1f else 1f / scale
    private fun scaleAxisY(scale: Float) = if (scale <= 1f) 1f else scale

    private fun baseQuad(sx: Float, sy: Float, ox: Float, oy: Float, alpha: Float): FloatBuffer {
        val a = alpha.coerceIn(0f, 1f)
        val v = floatArrayOf(
            -sx + ox, -sy + oy, 0f, 1f,
            sx + ox, -sy + oy, 1f, 1f,
            -sx + ox, sy + oy, 0f, 0f,
            sx + ox, sy + oy, 1f, 0f,
        )
        return ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(v); position(0) }
    }

    private fun subQuad(cx: Float, cy: Float, w: Float, h: Float): FloatBuffer {
        val v = floatArrayOf(
            cx, cy, 0f, 1f,
            cx + w, cy, 1f, 1f,
            cx, cy + h, 0f, 0f,
            cx + w, cy + h, 1f, 0f,
        )
        return ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(v); position(0) }
    }

    fun release() {
        ready = false
        try { cameraTexture?.release() } catch (_: Exception) {}
        try { ingestTexture?.release() } catch (_: Exception) {}
        try { pipTexture?.release() } catch (_: Exception) {}
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (previewSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewSurface)
            if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }
}
