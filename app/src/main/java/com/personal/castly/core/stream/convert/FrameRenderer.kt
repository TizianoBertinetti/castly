package com.personal.castly.core.stream.convert

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Lleva cada cuadro del decodificador a la entrada del codificador, girado y escalado, con el
 * subtítulo encima. Todo se llama desde el mismo hilo, el dueño del contexto EGL.
 */
internal class FrameRenderer(private val rotation: Int) {

    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: android.opengl.EGLContext
    private val idleSurface: android.opengl.EGLSurface
    private var encoderEgl = EGL14.EGL_NO_SURFACE
    private var encoderSurface: Surface? = null

    private val frames = Semaphore(0)
    private val callbacks = HandlerThread("cuadros-convertidos")
    private val videoTexture: Int
    private val surfaceTexture: SurfaceTexture
    /** Donde escribe el decodificador. */
    val decoderSurface: Surface

    private val videoProgram: Int
    private val textProgram: Int
    private val textTexture: Int
    private var width = 0
    private var height = 0
    private var painter: SubtitlePainter? = null
    private var shownText: String? = null
    /** Alto del subtítulo respecto del cuadro; 0 = no hay nada que dibujar. */
    private var textHeight = 0f

    private val textureMatrix = FloatArray(16)
    private val vertexMatrix = FloatArray(16)
    private val quad = floats(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)

    init {
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "no se pudo iniciar EGL" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        EGL14.eglChooseConfig(
            display,
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            ), 0, configs, 0, 1, count, 0
        )
        config = configs[0] ?: throw ConversionException("la placa de video del celular no permite convertir")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        idleSurface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(display, idleSurface, idleSurface, context)) throw ConversionException("no se pudo usar la placa de video")

        val textures = IntArray(2)
        GLES20.glGenTextures(2, textures, 0)
        videoTexture = textures[0]
        textTexture = textures[1]
        setUpTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)
        setUpTexture(GLES20.GL_TEXTURE_2D, textTexture)
        videoProgram = program("#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES")
        textProgram = program("", "sampler2D")
        surfaceTexture = SurfaceTexture(videoTexture)
        callbacks.start() // al final: si algo de arriba falla, no queda un hilo suelto
        surfaceTexture.setOnFrameAvailableListener({ frames.release() }, Handler(callbacks.looper))
        decoderSurface = Surface(surfaceTexture)
    }

    fun attachEncoder(surface: Surface, width: Int, height: Int) {
        this.width = width
        this.height = height
        encoderSurface = surface
        encoderEgl = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (encoderEgl == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, encoderEgl, encoderEgl, context)) {
            throw ConversionException("no se pudo conectar el codificador")
        }
        painter = SubtitlePainter(width, height)
    }

    /** Espera el cuadro que acaba de soltar el decodificador y lo manda a codificar. */
    fun draw(timeNs: Long, text: String?) {
        if (!frames.tryAcquire(FRAME_WAIT_MS, TimeUnit.MILLISECONDS)) throw ConversionException("el celular no entregó un cuadro a tiempo")
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(textureMatrix)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glDisable(GLES20.GL_BLEND)
        Matrix.setIdentityM(vertexMatrix, 0)
        if (rotation != 0) Matrix.rotateM(vertexMatrix, 0, -rotation.toFloat(), 0f, 0f, 1f)
        drawQuad(videoProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, videoTexture)

        if (text != shownText) showText(text)
        if (textHeight > 0f) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            // Franja de abajo, con un margen por si la TV recorta los bordes
            Matrix.setIdentityM(vertexMatrix, 0)
            Matrix.translateM(vertexMatrix, 0, 0f, -1f + textHeight + 2 * BOTTOM_MARGIN, 0f)
            Matrix.scaleM(vertexMatrix, 0, 1f, textHeight, 1f)
            // El bitmap tiene el origen arriba y OpenGL abajo
            Matrix.setIdentityM(textureMatrix, 0)
            Matrix.translateM(textureMatrix, 0, 0f, 1f, 0f)
            Matrix.scaleM(textureMatrix, 0, 1f, -1f, 1f)
            drawQuad(textProgram, GLES20.GL_TEXTURE_2D, textTexture)
        }
        EGLExt.eglPresentationTimeANDROID(display, encoderEgl, timeNs)
        if (!EGL14.eglSwapBuffers(display, encoderEgl)) throw ConversionException("el codificador no aceptó un cuadro")
    }

    private fun showText(text: String?) {
        shownText = text
        val bitmap: Bitmap? = text?.let { painter?.paint(it) }
        if (bitmap == null) {
            textHeight = 0f
            return
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textTexture)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        textHeight = bitmap.height.toFloat() / height
        bitmap.recycle()
    }

    private fun drawQuad(program: Int, target: Int, texture: Int) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, texture)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "vertices"), 1, false, vertexMatrix, 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "textura"), 1, false, textureMatrix, 0)
        val position = GLES20.glGetAttribLocation(program, "posicion")
        val coordinate = GLES20.glGetAttribLocation(program, "punto")
        quad.position(0)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(position)
        quad.position(2)
        GLES20.glVertexAttribPointer(coordinate, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(coordinate)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun setUpTexture(target: Int, texture: Int) {
        GLES20.glBindTexture(target, texture)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(header: String, sampler: String): Int {
        fun shader(type: Int, code: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, code)
            GLES20.glCompileShader(it)
        }
        val vertex = shader(
            GLES20.GL_VERTEX_SHADER,
            "uniform mat4 vertices; uniform mat4 textura; attribute vec4 posicion; attribute vec4 punto; varying vec2 uv;" +
                "void main() { gl_Position = vertices * posicion; uv = (textura * punto).xy; }"
        )
        val fragment = shader(
            GLES20.GL_FRAGMENT_SHADER,
            "${header}precision mediump float; varying vec2 uv; uniform $sampler imagen; void main() { gl_FragColor = texture2D(imagen, uv); }"
        )
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) throw ConversionException("la placa de video rechazó el conversor: ${GLES20.glGetProgramInfoLog(program)}")
        return program
    }

    private fun floats(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(values).apply { position(0) }

    fun release() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (encoderEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderEgl)
        EGL14.eglDestroySurface(display, idleSurface)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        encoderSurface?.release()
        decoderSurface.release()
        surfaceTexture.release()
        callbacks.quitSafely()
    }

    private companion object {
        /** Pide un formato que el codificador de video acepte (constante de Android, sin nombre público en EGL14). */
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val FRAME_WAIT_MS = 2_500L
        const val BOTTOM_MARGIN = 0.05f
    }
}
