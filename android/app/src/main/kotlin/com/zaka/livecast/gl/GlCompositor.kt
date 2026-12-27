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
    private var cachedIngestSurface: Surface? = null
    private var cachedPipSurface: Surface? = null

    @Volatile private var overlayBitmap: Bitmap? = null
    @Volatile private var overlayDirty = true
    private var overlayW = 0
    private var overlayH = 0

    private val texMatrix = FloatArray(16)
    private val identity = FloatArray(16)
    private val camTransform = FloatArray(16)
    private val combinedMatrix = FloatArray(16)
    private val pipMatrix = FloatArray(16)
    private val quadVertices = FloatArray(16)

    private var viewW = 1280
    private var viewH = 720
    private var encW = 0
    private var encH = 0
    private var srcW = 1280
    private var srcH = 720
    @Volatile private var cameraRotationDegrees = 0
    @Volatile private var rotationOffsetDegrees = -90
    @Volatile private var mirrorFrontCamera = false
    @Volatile private var externalSource = false

    @Volatile
    var ready = false
        private set

    private val quad = floatArrayOf(
        -1f, -1f, 0f, 1f,
        1f, -1f, 1f, 1f,
        -1f, 1f, 0f, 0f,
        1f, 1f, 1f, 0f,
    )
    private var quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(quad.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quad); position(0) }
    private val baseQuadBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val subQuadBuffer: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun attachEncoderSurface(surface: Surface, w: Int, h: Int): Boolean {
        if (!ready || !surface.isValid) return false
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { makeCurrent(previewSurface) }
            runCatching { EGL14.eglDestroySurface(display, encoderSurface) }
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
            runCatching { makeCurrent(previewSurface) }
            runCatching { EGL14.eglDestroySurface(display, encoderSurface) }
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        encW = 0
        encH = 0
    }

    fun init(preview: Surface, encoder: Surface?, srcWidth: Int, srcHeight: Int): Boolean {
        if (!preview.isValid) return false
        srcW = if (srcWidth > 0) srcWidth else 1280
        srcH = if (srcHeight > 0) srcHeight else 720
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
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
        if (context == EGL14.EGL_NO_CONTEXT) {
            release()
            return false
        }
        previewSurface = EGL14.eglCreateWindowSurface(display, config, preview, intArrayOf(EGL14.EGL_NONE), 0)
        if (previewSurface == EGL14.EGL_NO_SURFACE) {
            release()
            return false
        }
        if (encoder != null && encoder.isValid) {
            encoderSurface = EGL14.eglCreateWindowSurface(display, config, encoder, intArrayOf(EGL14.EGL_NONE), 0)
            encW = srcW
            encH = srcH
        }
        if (!makeCurrent(previewSurface)) {
            release()
            return false
        }
        if (!buildPrograms()) {
            release()
            return false
        }
        createTextures()
        Matrix.setIdentityM(identity, 0)
        Matrix.setIdentityM(texMatrix, 0)
        ready = true
        return true
    }

    private fun makeCurrent(surface: EGLSurface): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE) {
            return false
        }
        return EGL14.eglMakeCurrent(display, surface, surface, context)
    }

    private fun buildPrograms(): Boolean {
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
        if (oesProgram == 0) return false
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
        if (tex2dProgram == 0) return false
        aPos2d = GLES20.glGetAttribLocation(tex2dProgram, "aPos")
        aTex2d = GLES20.glGetAttribLocation(tex2dProgram, "aTex")
        u2d = GLES20.glGetUniformLocation(tex2dProgram, "sTex")
        return true
    }

    private fun link(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        if (v == 0) return 0
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        if (f == 0) {
            GLES20.glDeleteShader(v)
            return 0
        }
        val p = GLES20.glCreateProgram()
        if (p == 0) {
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
            return 0
        }
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(p)
            return 0
        }
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        if (s == 0) return 0
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val status = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            GLES20.glDeleteShader(s)
            return 0
        }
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

    fun ingestSurface(): Surface? {
        if (cachedIngestSurface?.isValid != true) {
            cachedIngestSurface = ingestTexture?.let { Surface(it) }
        }
        return cachedIngestSurface
    }

    fun pipSurface(): Surface? {
        if (cachedPipSurface?.isValid != true) {
            cachedPipSurface = pipTexture?.let { Surface(it) }
        }
        return cachedPipSurface
    }

    fun setViewport(w: Int, h: Int) {
        viewW = if (w > 0) w else 1
        viewH = if (h > 0) h else 1
    }

    fun setSourceSize(w: Int, h: Int) {
        if (w > 0 && h > 0) {
            srcW = w
            srcH = h
        }
    }

    fun setCameraRotation(degrees: Int) {
        cameraRotationDegrees = ((degrees % 360) + 360) % 360
    }

    fun setRotationOffset(degrees: Int) {
        rotationOffsetDegrees = ((degrees % 360) + 360) % 360
    }

    fun setCameraMirror(front: Boolean) {
        mirrorFrontCamera = front
    }

    fun setExternalSource(external: Boolean) {
        externalSource = external
    }

    fun setOverlay(bitmap: Bitmap?) {
        overlayBitmap = bitmap
        overlayDirty = true
    }

    fun notifyOverlayChanged() { overlayDirty = true }

    private fun uploadOverlay() {
        val bmp = overlayBitmap ?: return
        if (bmp.isRecycled || overlayTexId == 0) return
        runCatching {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
            android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            overlayW = bmp.width
            overlayH = bmp.height
            overlayDirty = false
        }.onFailure {
            overlayDirty = false
        }
    }

    fun draw(useIngest: Boolean, showPip: Boolean) {
        if (!ready) return
        if (!useIngest) {
            runCatching {
                cameraTexture?.updateTexImage()
                cameraTexture?.getTransformMatrix(texMatrix)
                applyCameraTransform()
            }
        } else {
            runCatching {
                ingestTexture?.updateTexImage()
                ingestTexture?.getTransformMatrix(texMatrix)
            }
        }
        if (showPip) {
            runCatching { pipTexture?.updateTexImage() }
        }
        val tex = if (useIngest) ingestTexId else cameraTexId

        renderTo(previewSurface, viewW, viewH, tex, useIngest, showPip)
        if (encoderSurface != EGL14.EGL_NO_SURFACE && encW > 0 && encH > 0) {
            renderTo(encoderSurface, encW, encH, tex, useIngest, showPip)
        }
    }

    /**
     * Dùng trực tiếp ma trận chuẩn hóa từ SurfaceTexture.getTransformMatrix(texMatrix),
     * chỉ áp dụng góc bù tùy chọn (rotationOffsetDegrees) cho camera máy và mirror ngang theo trục UV.
     */
    private fun applyCameraTransform() {
        val effectiveOffset = if (!externalSource && viewW > viewH) rotationOffsetDegrees else 0
        val offset = ((effectiveOffset % 360) + 360) % 360
        if (offset == 0 && !mirrorFrontCamera) return

        Matrix.setIdentityM(camTransform, 0)
        Matrix.translateM(camTransform, 0, 0.5f, 0.5f, 0f)
        if (offset != 0) {
            Matrix.rotateM(camTransform, 0, offset.toFloat(), 0f, 0f, 1f)
        }
        if (mirrorFrontCamera) {
            Matrix.scaleM(camTransform, 0, -1f, 1f, 1f)
        }
        Matrix.translateM(camTransform, 0, -0.5f, -0.5f, 0f)

        Matrix.multiplyMM(combinedMatrix, 0, texMatrix, 0, camTransform, 0)
        System.arraycopy(combinedMatrix, 0, texMatrix, 0, 16)
    }

    private fun renderTo(
        target: EGLSurface,
        targetW: Int,
        targetH: Int,
        tex: Int,
        useIngest: Boolean,
        showPip: Boolean,
    ) {
        if (!makeCurrent(target)) return
        GLES20.glViewport(0, 0, targetW, targetH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val rotated = !useIngest && !externalSource && (cameraRotationDegrees == 90 || cameraRotationDegrees == 270)
        val effSrcW = if (rotated) srcH else srcW
        val effSrcH = if (rotated) srcW else srcH
        val (sx, sy) = computeCropScale(effSrcW, effSrcH, targetW, targetH)
        drawOes(tex, texMatrix, sx, sy)

        if (showPip && pipTexture != null) {
            runCatching { pipTexture?.getTransformMatrix(pipMatrix) }
                .onFailure { Matrix.setIdentityM(pipMatrix, 0) }
            drawOesSub(pipTexId, pipMatrix, 0.28f, 0.28f)
        }

        val bmp = overlayBitmap
        if (bmp != null && !bmp.isRecycled) {
            if (overlayDirty) uploadOverlay()
            draw2d(overlayTexId)
        }
        EGL14.eglSwapBuffers(display, target)
    }

    private fun computeCropScale(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Pair<Float, Float> {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return 1f to 1f
        val srcAspect = srcW.toFloat() / srcH.toFloat()
        val dstAspect = dstW.toFloat() / dstH.toFloat()
        return if (srcAspect > dstAspect) {
            (srcAspect / dstAspect).coerceAtMost(1.25f) to 1f
        } else {
            1f to (dstAspect / srcAspect).coerceAtMost(1.25f)
        }
    }

    private fun drawOes(texId: Int, matrix: FloatArray, sx: Float, sy: Float) {
        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(uOes, 0)
        GLES20.glUniformMatrix4fv(uMatrixOes, 1, false, matrix, 0)
        val verts = baseQuad(sx, sy, 0f, 0f)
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
        val cx = 1f - wFrac - 0.03f
        val cy = -1f + hFrac + 0.03f
        val verts = subQuad(cx, cy, wFrac, hFrac)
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

    private fun draw2d(texId: Int) {
        if (texId == 0 || tex2dProgram == 0) return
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
        GLES20.glDisableVertexAttribArray(aPos2d)
        GLES20.glDisableVertexAttribArray(aTex2d)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun baseQuad(sx: Float, sy: Float, ox: Float, oy: Float): FloatBuffer {
        quadVertices[0] = -sx + ox; quadVertices[1] = -sy + oy; quadVertices[2] = 0f; quadVertices[3] = 0f
        quadVertices[4] = sx + ox;  quadVertices[5] = -sy + oy; quadVertices[6] = 1f; quadVertices[7] = 0f
        quadVertices[8] = -sx + ox; quadVertices[9] = sy + oy;  quadVertices[10] = 0f; quadVertices[11] = 1f
        quadVertices[12] = sx + ox; quadVertices[13] = sy + oy;  quadVertices[14] = 1f; quadVertices[15] = 1f
        baseQuadBuffer.clear()
        baseQuadBuffer.put(quadVertices)
        baseQuadBuffer.position(0)
        return baseQuadBuffer
    }

    private fun subQuad(cx: Float, cy: Float, w: Float, h: Float): FloatBuffer {
        quadVertices[0] = cx;     quadVertices[1] = cy;     quadVertices[2] = 0f; quadVertices[3] = 0f
        quadVertices[4] = cx + w; quadVertices[5] = cy;     quadVertices[6] = 1f; quadVertices[7] = 0f
        quadVertices[8] = cx;     quadVertices[9] = cy + h; quadVertices[10] = 0f; quadVertices[11] = 1f
        quadVertices[12] = cx + w; quadVertices[13] = cy + h; quadVertices[14] = 1f; quadVertices[15] = 1f
        subQuadBuffer.clear()
        subQuadBuffer.put(quadVertices)
        subQuadBuffer.position(0)
        return subQuadBuffer
    }

    fun release() {
        ready = false
        runCatching { cachedIngestSurface?.release() }
        runCatching { cachedPipSurface?.release() }
        cachedIngestSurface = null
        cachedPipSurface = null
        runCatching { cameraTexture?.release() }
        runCatching { ingestTexture?.release() }
        runCatching { pipTexture?.release() }
        cameraTexture = null
        ingestTexture = null
        pipTexture = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(display, previewSurface, previewSurface, context)
                val texIds = intArrayOf(cameraTexId, ingestTexId, pipTexId, overlayTexId).filter { it != 0 }.toIntArray()
                if (texIds.isNotEmpty()) GLES20.glDeleteTextures(texIds.size, texIds, 0)
                if (oesProgram != 0) GLES20.glDeleteProgram(oesProgram)
                if (tex2dProgram != 0) GLES20.glDeleteProgram(tex2dProgram)
            }
            cameraTexId = 0; ingestTexId = 0; pipTexId = 0; overlayTexId = 0
            oesProgram = 0; tex2dProgram = 0
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (previewSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, previewSurface)
            if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderSurface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        previewSurface = EGL14.EGL_NO_SURFACE
        encoderSurface = EGL14.EGL_NO_SURFACE
        encW = 0
        encH = 0
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }
}
