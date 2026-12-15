package com.andoso.camera

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * Desenha o terreno 3D, a rota e as sobreposições direto na entrada do codificador de vídeo (OpenGL ES 3).
 */
class GlRenderer(surface: Surface, private val w: Int, private val h: Int) {
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    var info = ""; private set

    private var progSky = 0; private var progTerrain = 0; private var progRoute = 0; private var progOverlay = 0
    private var vaoQuad = 0; private var vboQuad = 0
    private var vaoTerrain = 0; private var vboTerrain = 0; private var iboTerrain = 0; private var terrainCount = 0
    private var vaoRoute = 0; private var vboRoute = 0; private var routeCount = 0
    private var texTerrain = 0; private var texOverlay = 0; private var overlayReady = false
    private var texDetail = 0; private var detailSize = 0
    private val detailRect = FloatArray(4)
    private var anisotropy = 1f

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw RuntimeException("EGL sem tela")
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw RuntimeException("eglInitialize falhou")
        val config = chooseConfig(24) ?: chooseConfig(16) ?: throw RuntimeException("nenhuma configuração EGL com ES3 + gravação")
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext falhou: 0x${Integer.toHexString(EGL14.eglGetError())}")
        eglSurface = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface falhou: 0x${Integer.toHexString(EGL14.eglGetError())}")
        if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) throw RuntimeException("eglMakeCurrent falhou")
        info = "${GLES30.glGetString(GLES30.GL_RENDERER)} · ${GLES30.glGetString(GLES30.GL_VERSION)}"
        progSky = program(VS_SKY, FS_SKY)
        progTerrain = program(VS_TERRAIN, FS_TERRAIN)
        progRoute = program(VS_ROUTE, FS_ROUTE)
        progOverlay = program(VS_OVERLAY, FS_OVERLAY)
        buildQuad()
    }

    private fun chooseConfig(depth: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_DEPTH_SIZE, depth,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1); val num = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) return null
        return configs[0]
    }

    // ------------------------------------------------------------------ envio dos dados

    fun uploadTerrain(scene: TerrainScene, exag: Float) {
        val gw = scene.gw; val gh = scene.gh
        val v = FloatArray(gw * gh * 5)
        var k = 0
        for (j in 0 until gh) for (i in 0 until gw) {
            val x = (i * scene.cell).toFloat(); val z = (j * scene.cell).toFloat()
            v[k++] = x; v[k++] = scene.heights[j * gw + i] * exag; v[k++] = z
            v[k++] = (x / scene.regionWm).toFloat(); v[k++] = (z / scene.regionHm).toFloat()
        }
        val idx = IntArray((gw - 1) * (gh - 1) * 6)
        k = 0
        for (j in 0 until gh - 1) for (i in 0 until gw - 1) {
            val a = j * gw + i; val b = a + 1; val c = a + gw; val d = c + 1
            idx[k++] = a; idx[k++] = c; idx[k++] = b
            idx[k++] = b; idx[k++] = c; idx[k++] = d
        }
        terrainCount = idx.size
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); vaoTerrain = ids[0]
        GLES30.glBindVertexArray(vaoTerrain)
        GLES30.glGenBuffers(1, ids, 0); vboTerrain = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboTerrain)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, v.size * 4, fb(v), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 20, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 20, 12)
        GLES30.glGenBuffers(1, ids, 0); iboTerrain = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, iboTerrain)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, idx.size * 4, ib(idx), GLES30.GL_STATIC_DRAW)
        GLES30.glBindVertexArray(0)

        GLES30.glGenTextures(1, ids, 0); texTerrain = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texTerrain)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, scene.texture, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
        if (ext.contains("GL_EXT_texture_filter_anisotropic")) {
            val maxA = FloatArray(1)
            GLES30.glGetFloatv(0x84FF, maxA, 0)   // MAX_TEXTURE_MAX_ANISOTROPY_EXT
            anisotropy = minOf(8f, maxA[0])
            GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, 0x84FE, anisotropy)
        }
        checkGl("terreno")
    }

    /** Satélite HD perto da câmera: envia a janela nova e o retângulo do mundo que ela cobre. */
    fun setDetail(bmp: Bitmap, rect: FloatArray) {
        if (texDetail == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0); texDetail = ids[0]
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texDetail)
        if (detailSize != bmp.width) {
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0); detailSize = bmp.width
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            if (anisotropy > 1f) GLES30.glTexParameterf(GLES30.GL_TEXTURE_2D, 0x84FE, anisotropy)
        } else GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, bmp)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        System.arraycopy(rect, 0, detailRect, 0, 4)
        checkGl("satélite HD")
    }

    /**
     * Rota como uma fita sobre o terreno. Para cada ponto: posição (x, y, z), direção, lado (-1/+1) e distância (m).
     */
    fun uploadRoute(xs: FloatArray, ys: FloatArray, zs: FloatArray, dist: FloatArray) {
        val n = xs.size
        val v = FloatArray(n * 2 * 8)
        var k = 0
        for (i in 0 until n) {
            val a = maxOf(0, i - 1); val b = minOf(n - 1, i + 1)
            var dx = xs[b] - xs[a]; var dz = zs[b] - zs[a]
            val l = kotlin.math.sqrt(dx * dx + dz * dz).coerceAtLeast(1e-3f); dx /= l; dz /= l
            for (side in intArrayOf(-1, 1)) {
                v[k++] = xs[i]; v[k++] = ys[i]; v[k++] = zs[i]
                v[k++] = dx; v[k++] = 0f; v[k++] = dz
                v[k++] = side.toFloat(); v[k++] = dist[i]
            }
        }
        routeCount = n * 2
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); vaoRoute = ids[0]
        GLES30.glBindVertexArray(vaoRoute)
        GLES30.glGenBuffers(1, ids, 0); vboRoute = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboRoute)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, v.size * 4, fb(v), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0); GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 32, 0)
        GLES30.glEnableVertexAttribArray(1); GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 32, 12)
        GLES30.glEnableVertexAttribArray(2); GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, 32, 24)
        GLES30.glBindVertexArray(0)
        checkGl("rota")
    }

    private fun buildQuad() {
        // x, y, u, v (v de cima para baixo, para o bitmap da sobreposição)
        val q = floatArrayOf(-1f, -1f, 0f, 1f, 1f, -1f, 1f, 1f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f)
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); vaoQuad = ids[0]
        GLES30.glBindVertexArray(vaoQuad)
        GLES30.glGenBuffers(1, ids, 0); vboQuad = ids[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vboQuad)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, q.size * 4, fb(q), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0); GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1); GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
        GLES30.glGenTextures(1, ids, 0); texOverlay = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texOverlay)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    // ------------------------------------------------------------------ um quadro

    class FrameParams(
        val mvp: FloatArray, val eye: FloatArray,
        val skyTop: FloatArray, val horizon: FloatArray,
        val fogStart: Float, val fogEnd: Float,
        val progress: Float, val halfWidth: Float, val lift: Float,
        val detailOn: Float = 0f, val lookX: Float = 0f, val lookZ: Float = 0f,
        val lineColor: FloatArray = floatArrayOf(1f, 0.72f, 0.22f), val showAhead: Float = 0f
    )

    fun draw(p: FrameParams, overlay: Bitmap?) {
        GLES30.glViewport(0, 0, w, h)
        GLES30.glClearColor(p.horizon[0], p.horizon[1], p.horizon[2], 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        // céu
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(progSky)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(progSky, "uTop"), 1, p.skyTop, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(progSky, "uHorizon"), 1, p.horizon, 0)
        GLES30.glBindVertexArray(vaoQuad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // terreno
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glUseProgram(progTerrain)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(progTerrain, "uMvp"), 1, false, p.mvp, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(progTerrain, "uEye"), 1, p.eye, 0)
        GLES30.glUniform3fv(GLES30.glGetUniformLocation(progTerrain, "uFog"), 1, p.horizon, 0)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(progTerrain, "uFogRange"), p.fogStart, p.fogEnd)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texTerrain)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progTerrain, "uTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (texDetail != 0) texDetail else texTerrain)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progTerrain, "uDetail"), 1)
        GLES30.glUniform4fv(GLES30.glGetUniformLocation(progTerrain, "uDetailRect"), 1, detailRect, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(progTerrain, "uDetailOn"), if (texDetail != 0) p.detailOn else 0f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindVertexArray(vaoTerrain)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, terrainCount, GLES30.GL_UNSIGNED_INT, 0)

        // rota
        if (routeCount > 0) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
            GLES30.glPolygonOffset(-4f, -8f)
            GLES30.glUseProgram(progRoute)
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(progRoute, "uMvp"), 1, false, p.mvp, 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uHalfW"), p.halfWidth)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uLift"), p.lift)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uProgress"), p.progress)
            GLES30.glUniform3fv(GLES30.glGetUniformLocation(progRoute, "uColor"), 1, p.lineColor, 0)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uAhead"), p.showAhead)
            GLES30.glBindVertexArray(vaoRoute)
            // brilho em volta da linha, depois a linha
            GLES30.glDepthMask(false)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uHalfW"), p.halfWidth * 2.8f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uGlow"), 1f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, routeCount)
            GLES30.glDepthMask(true)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uHalfW"), p.halfWidth)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(progRoute, "uGlow"), 0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, routeCount)
            GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)
        }

        // sobreposição (textos, fotos, marcador)
        if (overlay != null) {
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)  // o bitmap do Android é pré-multiplicado
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texOverlay)
            if (!overlayReady) { GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, overlay, 0); overlayReady = true }
            else GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, overlay)
            GLES30.glUseProgram(progOverlay)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(progOverlay, "uTex"), 0)
            GLES30.glBindVertexArray(vaoQuad)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES30.glBindVertexArray(0)
    }

    fun swap(ptsNs: Long) {
        EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)
        if (!EGL14.eglSwapBuffers(display, eglSurface)) throw RuntimeException("eglSwapBuffers falhou: 0x${Integer.toHexString(EGL14.eglGetError())}")
    }

    fun release() {
        try {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
        } catch (_: Exception) {}
        display = EGL14.EGL_NO_DISPLAY; context = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE
    }

    // ------------------------------------------------------------------ utilidades

    private fun checkGl(where: String) {
        val e = GLES30.glGetError()
        if (e != GLES30.GL_NO_ERROR) throw RuntimeException("erro OpenGL 0x${Integer.toHexString(e)} em $where")
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) { val log = GLES30.glGetShaderInfoLog(s); GLES30.glDeleteShader(s); throw RuntimeException("shader: $log") }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("programa: ${GLES30.glGetProgramInfoLog(p)}")
        return p
    }

    private fun fb(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
    private fun ib(a: IntArray): IntBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(a); position(0) }

    @Suppress("unused") private val keepGles20 = GLES20.GL_NO_ERROR

    companion object {
        private const val VS_SKY = """#version 300 es
layout(location=0) in vec2 aPos;
out float vY;
void main(){ vY = aPos.y; gl_Position = vec4(aPos, 0.0, 1.0); }"""
        private const val FS_SKY = """#version 300 es
precision mediump float;
in float vY; uniform vec3 uTop; uniform vec3 uHorizon; out vec4 o;
void main(){ float t = smoothstep(-0.1, 1.0, vY); o = vec4(mix(uHorizon, uTop, t), 1.0); }"""

        private const val VS_TERRAIN = """#version 300 es
layout(location=0) in vec3 aPos;
layout(location=1) in vec2 aUv;
uniform mat4 uMvp; uniform vec3 uEye;
out vec2 vUv; out float vDist; out vec2 vXZ;
void main(){ vUv = aUv; vXZ = aPos.xz; vDist = distance(aPos, uEye); gl_Position = uMvp * vec4(aPos, 1.0); }"""
        private const val FS_TERRAIN = """#version 300 es
precision highp float;
in vec2 vUv; in float vDist; in vec2 vXZ;
uniform sampler2D uTex; uniform sampler2D uDetail; uniform vec4 uDetailRect; uniform float uDetailOn;
uniform vec3 uFog; uniform vec2 uFogRange;
out vec4 o;
void main(){
  vec3 c = texture(uTex, vUv).rgb;
  if (uDetailOn > 0.0) {
    vec2 d = (vXZ - uDetailRect.xy) / (uDetailRect.zw - uDetailRect.xy);
    if (d.x > 0.0 && d.y > 0.0 && d.x < 1.0 && d.y < 1.0) {
      vec4 hd = texture(uDetail, d);
      float e = min(min(d.x, 1.0 - d.x), min(d.y, 1.0 - d.y));
      float w = smoothstep(0.0, 0.12, e) * hd.a * uDetailOn;
      c = mix(c, hd.rgb / max(hd.a, 0.001), w);
    }
  }
  float f = clamp((vDist - uFogRange.x) / (uFogRange.y - uFogRange.x), 0.0, 1.0);
  o = vec4(mix(c, uFog, pow(f, 1.4)), 1.0);
}"""

        private const val VS_ROUTE = """#version 300 es
layout(location=0) in vec3 aPos;
layout(location=1) in vec3 aDir;
layout(location=2) in vec2 aSideDist;
uniform mat4 uMvp; uniform float uHalfW; uniform float uLift;
out float vSide; out float vDist;
void main(){
  vec3 n = normalize(cross(aDir, vec3(0.0, 1.0, 0.0)));
  vec3 p = aPos + n * aSideDist.x * uHalfW + vec3(0.0, uLift, 0.0);
  vSide = aSideDist.x; vDist = aSideDist.y;
  gl_Position = uMvp * vec4(p, 1.0);
}"""
        private const val FS_ROUTE = """#version 300 es
precision highp float;
in float vSide; in float vDist; uniform float uProgress; uniform float uGlow; uniform vec3 uColor; uniform float uAhead; out vec4 o;
void main(){
  float e = abs(vSide);
  bool done = vDist <= uProgress;
  if (!done && uAhead < 0.5) discard;   // só a linha do que já foi andado
  if (uGlow > 0.5) {
    float g = (1.0 - e) * (1.0 - e);
    o = vec4(done ? mix(uColor, vec3(1.0), 0.25) : vec3(1.0), g * (done ? 0.6 : 0.22));
    return;
  }
  vec3 inner = done ? uColor : vec3(1.0, 1.0, 1.0);
  vec3 border = done ? uColor * 0.18 : vec3(0.25, 0.25, 0.25);
  float a = done ? 1.0 : 0.85;
  vec3 c = e > 0.62 ? border : inner;
  float edgeA = 1.0 - smoothstep(0.86, 1.0, e);
  o = vec4(c, a * edgeA);
}"""

        private const val VS_OVERLAY = """#version 300 es
layout(location=0) in vec2 aPos;
layout(location=1) in vec2 aUv;
out vec2 vUv;
void main(){ vUv = aUv; gl_Position = vec4(aPos, 0.0, 1.0); }"""
        private const val FS_OVERLAY = """#version 300 es
precision mediump float;
in vec2 vUv; uniform sampler2D uTex; out vec4 o;
void main(){ o = texture(uTex, vUv); }"""
    }
}
