package camaraxvr.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import camaraxvr.core.MediaStream
import camaraxvr.core.VideoCodec
import camaraxvr.core.VideoInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

const val FPS = 30

/** Cámara trasera → textura GL → codificador principal, codificador secundario y vista previa. Todo corre en un hilo GL. */
class VideoPipeline(private val context: Context, private val cfg: VideoConfig, private val main: MediaStream, private val sub: MediaStream, private val onError: (String) -> Unit) {
    private class Target(val egl: EGLSurface, val width: Int, val height: Int, val every: Int, val timed: Boolean, val smooth: Boolean)

    private val gl = HandlerThread("gl").apply { start() }
    private val handler = Handler(gl.looper)
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private lateinit var eglConfig: EGLConfig
    private var context3 = EGL14.EGL_NO_CONTEXT
    private var pbuffer = EGL14.EGL_NO_SURFACE
    private lateinit var texture: SurfaceTexture
    private lateinit var cameraSurface: Surface
    private var program = 0
    private var frame = 0L
    private var clockOffset = Long.MIN_VALUE
    private val targets = ArrayList<Target>()
    private var preview: Target? = null
    private var device: CameraDevice? = null
    private var released = false
    lateinit var mainEncoder: VideoEncoder; private set
    private lateinit var subEncoder: VideoEncoder
    /** 1 = todos los cuadros; 2 = la mitad, para enfriar el teléfono. */
    @Volatile var throttle = 1

    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    fun start() = handler.post {
        try { initGl(); openCamera() } catch (e: Exception) { Log.e(TAG, "video", e); onError("Video: ${e.message}") }
    }

    private fun initGl() {
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "EGL no inicia" }
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE), 0, configs, 0, 1, v, 0)
        eglConfig = configs[0] ?: error("sin configuración EGL")
        context3 = EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        pbuffer = EGL14.eglCreatePbufferSurface(display, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context3)
        program = buildProgram()

        val q = cfg.quality
        mainEncoder = VideoEncoder(VideoInfo(cfg.codec, q.width, q.height, FPS, cfg.bitrateMbps * 1000), main, onError)
        targets += Target(window(mainEncoder.surface), q.width, q.height, 1, timed = true, smooth = false)
        subEncoder = VideoEncoder(VideoInfo(VideoCodec.H264, 640, 360, FPS / 2, 768), sub, onError)
        targets += Target(window(subEncoder.surface), 640, 360, 2, timed = true, smooth = true)

        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_LINEAR)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, p, GLES20.GL_CLAMP_TO_EDGE)
        texture = SurfaceTexture(id[0])
        // 6 MP no es un tamaño nativo de la cámara: se captura en 4K y la GPU reduce.
        if (q == Quality.QHD || q == Quality.FHD) texture.setDefaultBufferSize(q.width, q.height) else texture.setDefaultBufferSize(3840, 2160)
        texture.setOnFrameAvailableListener({ draw() }, handler)
        cameraSurface = Surface(texture)
    }

    private fun window(s: Surface) = EGL14.eglCreateWindowSurface(display, eglConfig, s, intArrayOf(EGL14.EGL_NONE), 0).also { check(it != EGL14.EGL_NO_SURFACE) { "superficie EGL" } }

    private val st = FloatArray(16)
    private val rot = FloatArray(16)
    private val tex = FloatArray(16)

    private fun draw() {
        if (released) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context3)
        texture.updateTexImage()
        texture.getTransformMatrix(st)
        val ts = texture.timestamp
        if (clockOffset == Long.MIN_VALUE) clockOffset = System.nanoTime() - ts // mismo reloj que el audio
        val n = frame++
        // La matriz deja la imagen en vertical; el teléfono va acostado, así que se gira de vuelta.
        Matrix.setIdentityM(rot, 0)
        Matrix.translateM(rot, 0, .5f, .5f, 0f)
        Matrix.rotateM(rot, 0, if (cfg.flip) 90f else -90f, 0f, 0f, 1f)
        Matrix.translateM(rot, 0, -.5f, -.5f, 0f)
        Matrix.multiplyMM(tex, 0, st, 0, rot, 0)
        for (t in targets) if (n % (t.every * throttle) == 0L) render(t, ts + clockOffset)
        preview?.let { if (n % 2 == 0L) render(it, 0) }
    }

    private fun render(t: Target, tsNs: Long) {
        if (!EGL14.eglMakeCurrent(display, t.egl, t.egl, context3)) return
        GLES20.glViewport(0, 0, t.width, t.height)
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "p")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, tex, 0)
        val d = if (t.smooth) .25f else 0f // promedia 4 muestras al reducir mucho
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "d"), d / t.width, d / t.height)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (t.timed) EGLExt.eglPresentationTimeANDROID(display, t.egl, tsNs)
        EGL14.eglSwapBuffers(display, t.egl)
    }

    private fun buildProgram(): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
            val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GLES20.glGetShaderInfoLog(it) }
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; uniform mat4 m; varying vec2 a,b,c,e; uniform vec2 d; vec2 t(vec2 o){return (m*vec4(p*.5+.5+o,0.,1.)).xy;} void main(){gl_Position=vec4(p,0.,1.);a=t(d);b=t(-d);c=t(vec2(d.x,-d.y));e=t(vec2(-d.x,d.y));}"))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\nprecision highp float; varying vec2 a,b,c,e; uniform samplerExternalOES s; void main(){gl_FragColor=(texture2D(s,a)+texture2D(s,b)+texture2D(s,c)+texture2D(s,e))*.25;}"))
        GLES20.glLinkProgram(p)
        return p
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (released) return
        val mgr = context.getSystemService(CameraManager::class.java)
        val id = mgr.cameraIdList.first { mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val ch = mgr.getCameraCharacteristics(id)
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { if (released) return d.close(); device = d; startSession(d, ch) }
            override fun onDisconnected(d: CameraDevice) = retry(d, "La cámara la tomó otra app")
            override fun onError(d: CameraDevice, e: Int) = retry(d, "Error de cámara $e")
        }, handler)
    }

    private fun retry(d: CameraDevice, why: String) {
        d.close(); device = null
        if (released) return
        onError("$why. Reintentando…")
        handler.postDelayed({ runCatching { openCamera() }.onFailure { onError("Cámara: ${it.message}") } }, 4000)
    }

    private fun startSession(d: CameraDevice, ch: CameraCharacteristics) {
        d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(cameraSurface)), handler::post, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (released) return
                val ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
                val r = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(cameraSurface)
                    // Hasta 30 fps; de noche baja a 15 para captar más luz, salvo que se pida velocidad fija.
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, ranges.firstOrNull { !cfg.fixedFps && it == Range(15, FPS) } ?: Range(FPS, FPS))
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    if (1 in (ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty())) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 1)
                }
                runCatching { s.setRepeatingRequest(r.build(), null, handler) }.onFailure { onError("Cámara: ${it.message}") }
            }
            override fun onConfigureFailed(s: CameraCaptureSession) = onError("La cámara no aceptó ${cfg.quality.label}")
        }))
    }

    /** Se llama desde la interfaz; espera a que GL suelte la superficie anterior. */
    fun setPreview(s: Surface?, w: Int = 0, h: Int = 0) {
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                preview?.let { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context3); EGL14.eglDestroySurface(display, it.egl) }
                preview = null
                if (s != null && s.isValid && !released && context3 != EGL14.EGL_NO_CONTEXT) preview = Target(window(s), w, h, 1, timed = false, smooth = true)
            } catch (e: Exception) { Log.w(TAG, "vista previa", e) } finally { done.countDown() }
        }
        if (posted) done.await(1, TimeUnit.SECONDS)
    }

    fun release() {
        val done = CountDownLatch(1)
        handler.post {
            released = true
            runCatching { device?.close() }
            if (::texture.isInitialized) { cameraSurface.release(); texture.release() }
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            (targets + listOfNotNull(preview)).forEach { EGL14.eglDestroySurface(display, it.egl) }
            if (::mainEncoder.isInitialized) mainEncoder.release()
            if (::subEncoder.isInitialized) subEncoder.release()
            if (context3 != EGL14.EGL_NO_CONTEXT) { EGL14.eglDestroySurface(display, pbuffer); EGL14.eglDestroyContext(display, context3) }
            done.countDown()
        }
        done.await(4, TimeUnit.SECONDS)
        gl.quitSafely()
    }

    val stats get() = if (::mainEncoder.isInitialized) mainEncoder.bytes.get() to mainEncoder.frames.get() else 0L to 0L
}
