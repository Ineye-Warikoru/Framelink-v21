package cam.frame

import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CaptureRequest as R
import android.hardware.camera2.params.MeteringRectangle
import android.media.MediaCodec
import android.net.Uri
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import android.provider.OpenableColumns
import kotlin.concurrent.thread
import android.os.*
import android.view.*
import android.widget.Toast
import androidx.compose.runtime.*
import kotlin.math.*

class Camera(val ctx: Context) : TextureView.SurfaceTextureListener {
    val manager = ctx.getSystemService(CameraManager::class.java)
    val ids = manager.cameraIdList
    val prefs = ctx.getSharedPreferences("cam", 0)
    var id by mutableStateOf(prefs.getString("id", null)?.takeIf { it in ids } ?: ids.first())
    // Asking the camera service is slow (it crosses processes), and the screen reads these values on
    // every redraw, which made zoom stutter while the quality panel was open. So read them once.
    private val infoCache = java.util.concurrent.ConcurrentHashMap<String, C>()

    fun info(i: String): C = infoCache.getOrPut(i) { manager.getCameraCharacteristics(i) }

    val c
        get() = info(id)

    private val mapCache =
        java.util.concurrent.ConcurrentHashMap<String, android.hardware.camera2.params.StreamConfigurationMap>()

    val map
        get() = mapCache.getOrPut(id) { info(id)[C.SCALER_STREAM_CONFIGURATION_MAP]!! }

    private val textureCache =
        java.util.concurrent.ConcurrentHashMap<String, List<android.util.Size>>()

    val textureSizes
        get() = textureCache.getOrPut(id) { map.getOutputSizes(SurfaceTexture::class.java).toList() }

    private val sizeCache =
        java.util.concurrent.ConcurrentHashMap<String, List<android.util.Size>>()

    val sizes: List<android.util.Size>
        get() =
            sizeCache.getOrPut(id) {
                val supported = textureSizes
                val native =
                    map.getOutputSizes(MediaCodec::class.java)
                        .filter {
                            it in supported &&
                                it.width <= 3840 &&
                                it.height >= 480 &&
                                it.width * 9 == it.height * 16
                        }
                        .sortedBy { it.width }
                // 1440p can always be produced by scaling down a 4K camera picture.
                if (
                    android.util.Size(3840, 2160) in supported && native.none { it.height == 1440 }
                )
                    (native + android.util.Size(2560, 1440)).sortedBy { it.width }
                else native
            }

    // The size the camera itself delivers for a chosen streaming size.
    fun captureSize(s: android.util.Size): android.util.Size {
        val supported = textureSizes
        val fixed =
            if (s.height <= 1080) android.util.Size(1920, 1080) else android.util.Size(3840, 2160)
        return if (fixed in supported) fixed
        else if (s in supported) s
        else
            supported
                .filter { it.width * 9 == it.height * 16 && it.width >= s.width }
                .minByOrNull { it.width } ?: s
    }

    fun defaultSize() =
        sizes.firstOrNull { it.height == prefs.getInt("height", 1080) }
            ?: sizes.firstOrNull()
            ?: textureSizes.first()

    var size by mutableStateOf(defaultSize())
    // Only the camera's ordinary frame rates, up to 30 fps.
    private val rateCache =
        java.util.concurrent.ConcurrentHashMap<String, List<android.util.Range<Int>>>()

    val rates: List<android.util.Range<Int>>
        get() {
            val capture = captureSize(size)
            return rateCache.getOrPut("$id:$capture") {
                c[C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                    .orEmpty()
                    .filter {
                        it.upper in 15..30 &&
                            it.upper *
                                map.getOutputMinFrameDuration(SurfaceTexture::class.java, capture) <=
                                1010000000L
                    }
                    .sortedByDescending { it.lower }
                    .distinctBy { it.upper }
            }
        }

    var fps by mutableIntStateOf(prefs.getInt("fps", 30))
    var mbps by mutableIntStateOf(prefs.getInt("mb", 6))
    var port by mutableIntStateOf(prefs.getInt("port", 8554))
    var discover by mutableStateOf(false)
    var password by mutableStateOf("")
    var iso by mutableIntStateOf(0)
    var speed by mutableLongStateOf(0)
    var lastIso = 100
    var lastTime = 16666666L
    var focus by mutableFloatStateOf(-1f)
    var zoom by mutableFloatStateOf(1f)
    @Volatile var zoomOverride: Float? = null
    var ev by mutableIntStateOf(0)
    var wb by mutableIntStateOf(1)
    var kelvin by mutableIntStateOf(0) // 0 = use the camera's white balance mode
    var actualFps by mutableIntStateOf(0)
    var aeLock by mutableStateOf(false)
    var assist by mutableStateOf(false)
    var magnify by mutableStateOf(false)
    var torch by mutableStateOf(false)
    var steady by mutableStateOf(false)
    // Look: colour correction + LUT, applied to the preview and to the RTSP stream.
    var exposure by mutableFloatStateOf(0f)
    var contrast by mutableFloatStateOf(1f)
    var saturation by mutableFloatStateOf(1f)
    var temp by mutableFloatStateOf(0f)
    var tint by mutableFloatStateOf(0f)
    var gamma by mutableFloatStateOf(1f)
    var lutName by mutableStateOf("Off")
    var lutMix by mutableFloatStateOf(1f)
    var pickLut: () -> Unit = {}
    val gl = Gl(this)
    var glInput: Surface? = null
    val lookActive
        get() =
            exposure != 0f ||
                contrast != 1f ||
                saturation != 1f ||
                temp != 0f ||
                tint != 0f ||
                gamma != 1f ||
                lutName != "Off"

    fun resetLook() {
        exposure = 0f
        contrast = 1f
        saturation = 1f
        temp = 0f
        tint = 0f
        gamma = 1f
        lutMix = 1f
        applyLut("Off")
    }

    fun applyLut(name: String) {
        if (name == "Off") {
            gl.setLut(null)
            lutName = "Off"
            return
        }
        val lut = Luts.preset(name) ?: return
        gl.setLut(lut)
        lutName = name
        lutMix = 1f
    }

    var saveLut: (String) -> Unit = {}

    fun exportCube(uri: Uri) {
        val ex = exposure
        val co = contrast
        val sa = saturation
        val te = temp
        val ti = tint
        val ga = gamma
        val lut = gl.lut
        val mix = lutMix
        val title = if (lutName == "Off") "FrameLink look" else "FrameLink look on $lutName"
        thread {
            runCatching {
                    val text = Luts.bake(33, ex, co, sa, te, ti, ga, lut, mix, title)
                    ctx.contentResolver.openOutputStream(uri, "wt")!!.bufferedWriter().use {
                        it.write(text)
                    }
                }
                .onSuccess { handler.post { message("Saved .cube LUT (33x33x33)") } }
                .onFailure { e -> handler.post { message(e.message ?: "Could not save LUT") } }
        }
    }

    fun importLut(uri: Uri) {
        thread {
            runCatching {
                    val label =
                        ctx.contentResolver
                            .query(uri, null, null, null, null)
                            ?.use { q ->
                                if (q.moveToFirst()) {
                                    val col = q.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    if (col >= 0) q.getString(col) else null
                                } else null
                            }
                            ?.removeSuffix(".cube")
                            ?.removeSuffix(".CUBE") ?: "Custom LUT"
                    val lines =
                        ctx.contentResolver.openInputStream(uri)!!.bufferedReader().use {
                            it.readLines()
                        }
                    Luts.parseCube(lines, label)
                }
                .onSuccess { lut ->
                    handler.post {
                        gl.setLut(lut)
                        lutName = lut.name
                        lutMix = 1f
                    }
                }
                .onFailure { e -> handler.post { message(e.message ?: "Could not load LUT") } }
        }
    }

    var stream by mutableStateOf<Stream?>(null)
    var ready by mutableStateOf(false)
    val manual
        get() =
            c[C.REQUEST_AVAILABLE_CAPABILITIES]?.contains(
                C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            ) == true

    val near: Float
        get() = if (teleOn) min(lensNear, 6.85f) else lensNear

    val lensNear: Float
        get() =
            if (
                c[C.CONTROL_AF_AVAILABLE_MODES]?.contains(0) == true &&
                    R.LENS_FOCUS_DISTANCE in c.availableCaptureRequestKeys
            )
                c[C.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
            else 0f

    val limits
        get() = c[C.CONTROL_ZOOM_RATIO_RANGE] ?: android.util.Range(1f, 1f)

    val front
        get() = c[C.LENS_FACING] == 0

    val handler = Handler(Looper.getMainLooper())
    var device: CameraDevice? = null
    var session: CameraCaptureSession? = null
    var generation = 0
    var config = 0
    var active = false
    var view: TextureView? = null
    var preview: Surface? = null

    fun message(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

    fun change(next: String) {
        close()
        id = next
        prefs.edit().putString("id", id).apply()
        size = defaultSize()
        zoom = 1f
        teleMode = false
        focus = -1f
        iso = 0
        speed = 0
        ev = 0
        wb = 1
        kelvin = 0
        torch = false
        steady = false
        aeLock = false
        assist = false
        magnify = false
        open()
    }

    // Size of the footage as shown inside a view of w x h (letterboxed, nothing cropped).
    fun shown(w: Float, h: Float): Pair<Float, Float> {
        val rot = view?.display?.rotation ?: 0
        val vertical = (c[C.SENSOR_ORIENTATION]!! / 90 + rot) % 2 == 1
        val a = if (vertical) size.height.toFloat() else size.width.toFloat()
        val b = if (vertical) size.width.toFloat() else size.height.toFloat()
        val k = min(w / a, h / b)
        return Pair(a * k, b * k)
    }

    val backIds by lazy {
        ids.filter {
            runCatching { info(it)[C.LENS_FACING] == C.LENS_FACING_BACK }
                .getOrDefault(false)
        }
    }

    fun focalOf(i: String): Float =
        runCatching {
                info(i)[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.minOrNull()
            }
            .getOrNull() ?: 0f

    val mainId by lazy { backIds.firstOrNull() ?: ids.first() }

    // A separate back camera with a clearly longer focal length, if the phone exposes one.
    val teleId: String? by lazy {
        val main = focalOf(mainId)
        val best = backIds.maxByOrNull { focalOf(it) }
        if (best != null && best != mainId && main > 0f && focalOf(best) >= main * 1.6f) best
        else null
    }

    // Zoom ratio where the main (logical) camera hands over to the telephoto lens.
    val teleRatio: Float by lazy {
        val base = focalOf(mainId)
        val longest =
            runCatching {
                    info(mainId).physicalCameraIds.maxOfOrNull {
                        focalOf(it)
                    }
                }
                .getOrNull() ?: 0f
        val r = if (base > 0f && longest >= base * 1.6f) longest / base else 3f
        round(r * 2f) / 2f
    }

    var teleMode by mutableStateOf(false)
    val minZoom: Float
        get() = if (teleMode && teleId == null && !front) limits.clamp(teleRatio) else limits.lower

    val teleOn
        get() = if (teleId != null) id == teleId else teleMode

    fun telephoto() {
        val t = teleId
        if (t != null) {
            if (id == t) {
                change(mainId)
                message("Main lens")
            } else {
                change(t)
                message("Telephoto lens (camera $t)")
            }
            return
        }
        if (teleMode) {
            teleMode = false
            zoom = 1f
            update()
            message("Main lens")
            return
        }
        teleMode = true
        wakeTele()
    }

    fun setFrameRate(value: Int) {
        if (value == fps) return
        fps = value
        prefs.edit().putInt("fps", value).apply()
        update() // same session, only a new request
    }

    // The camera keeps capturing at one resolution and the colour engine scales it to the chosen
    // quality, so the camera only restarts when crossing between 1080p-and-below and above.
    fun setQuality(value: android.util.Size) {
        if (value == size) return
        val before = captureSize(size)
        size = value
        prefs.edit().putInt("height", value.height).apply()
        if (captureSize(value) != before) {
            close() // a clean restart, the same as opening the app
            open()
        }
    }

    private var wakeId = 0

    fun wakeTele() {
        val wake = ++wakeId // a newer wake-up cancels the timers of older ones
        // The phone only wakes its telephoto lens after reaching maximum zoom, so do that
        // while the picture is frozen: the viewer sees one steady frame, then the 3x lens.
        val g = generation
        gl.frozen = true
        zoom = limits.clamp(teleRatio) // what the UI shows
        zoomOverride = limits.clamp(10f) // what the camera is actually told, hidden
        update()
        handler.postDelayed(
            {
                if (g == generation && wake == wakeId) {
                    zoomOverride = null
                    update()
                }
            },
            700,
        )
        handler.postDelayed(
            {
                if (wake != wakeId) return@postDelayed
                gl.frozen = false
                if (zoomOverride != null) {
                    zoomOverride = null
                    update()
                }
            },
            1300,
        )
    }

    fun transform() {
        val v = view ?: return
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w * h == 0f) return
        // The colour engine writes the raw sensor-oriented frame into the view, so rotate it
        // here to match how the phone is held, then fit it without cropping.
        val rot = v.display?.rotation ?: 0
        val deg = (c[C.SENSOR_ORIENTATION]!! + (if (front) 1 else -1) * rot * 90 + 360) % 360
        val turned = deg % 180 != 0
        // Portrait keeps whichever landscape direction was last used for the stream.
        if (!turned) gl.flipStream = deg == 180
        val bw = size.width.toFloat()
        val bh = size.height.toFloat()
        val a = if (turned) bh else bw
        val b = if (turned) bw else bh
        val k = min(w / a, h / b)
        v.setTransform(
            Matrix().apply {
                postScale(bw * k / w, bh * k / h, w / 2, h / 2)
                postRotate(deg.toFloat(), w / 2, h / 2)
                if (front) postScale(-1f, 1f, w / 2, h / 2)
            }
        )
    }

    private val rotationWatcher =
        object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}

            override fun onDisplayRemoved(displayId: Int) {}

            override fun onDisplayChanged(displayId: Int) {
                transform()
            }
        }

    init {
        Haptics.init(ctx)
        ctx.getSystemService(android.hardware.display.DisplayManager::class.java)
            .registerDisplayListener(rotationWatcher, Handler(Looper.getMainLooper()))
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) {
        open()
    }

    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = transform()

    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}

    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        preview?.release()
        preview = null
        if (stream == null) close() else configure()
        return true
    }

    fun close() {
        generation++
        config++
        ready = false
        session?.close()
        session = null
        device?.close()
        device = null
        preview?.release()
        preview = null
        glInput = null
        gl.detach()
    }

    @Suppress("MissingPermission")
    fun open() {
        if (!active || view?.isAvailable != true) return
        if (device != null) {
            configure()
            return
        }
        val g = ++generation
        runCatching {
                manager.openCamera(
                    id,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(cam: CameraDevice) {
                            if (g != generation) {
                                cam.close()
                                return
                            }
                            device = cam
                            configure()
                        }

                        override fun onDisconnected(cam: CameraDevice) {
                            cam.close()
                            if (g == generation) {
                                stop()
                                close()
                            }
                        }

                        override fun onError(cam: CameraDevice, error: Int) {
                            onDisconnected(cam)
                            message("Camera error $error")
                        }
                    },
                    handler,
                )
            }
            .onFailure { message(it.toString()) }
    }

    fun outputs() =
        glInput?.let { listOf(it) } ?: listOfNotNull(preview, stream?.surface)

    fun configure() {
        val d = device ?: return
        val seq = ++config
        ready = false
        session?.close()
        session = null
        if (rates.none { it.upper == fps })
            fps = rates.firstOrNull { it.upper == 30 }?.upper ?: rates.firstOrNull()?.upper ?: 30
        preview?.release()
        preview =
            view?.surfaceTexture?.let {
                // the phone screen never needs more than 1080p, even when streaming 4K
                it.setDefaultBufferSize(min(size.width, 1920), min(size.height, 1080))
                Surface(it)
            }
        transform()
        glInput =
            if (preview != null || stream != null)
                captureSize(size).let { gl.prepare(it.width, it.height, preview, stream?.surface) }
            else null
        if (glInput == null && (preview != null || stream != null))
            message("Colour engine unavailable, using plain camera")
        if (outputs().isEmpty()) return
        runCatching {
                val callback =
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (seq != config) {
                                s.close()
                                return
                            }
                            session = s
                            ready = true
                            update()
                            // a new session drops the telephoto lens, so wake it again
                            if (teleMode && teleId == null) wakeTele()
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            if (seq == config) {
                                message("Unsupported output combination. Try 720p.")
                                if (stream != null) stop()
                            }
                        }
                    }
                d.createCaptureSession(outputs(), callback, handler)
            }
            .onFailure {
                message(it.toString())
                if (stream != null) stop()
            }
    }

    val monitor =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: R, x: TotalCaptureResult) {
                lastIso = x[CaptureResult.SENSOR_SENSITIVITY] ?: lastIso
                lastTime = x[CaptureResult.SENSOR_EXPOSURE_TIME] ?: lastTime
            }
        }

    fun exposure() {
        val range = c[C.SENSOR_INFO_SENSITIVITY_RANGE] ?: return
        val times = c[C.SENSOR_INFO_EXPOSURE_TIME_RANGE] ?: return
        iso = range.clamp(lastIso)
        speed = times.clamp(min(lastTime, 1000000000L / fps))
    }

    // Slider drags fire dozens of changes per second. Applying each one as a new camera request
    // stalls the preview, so changes are merged and sent about 20 times a second off the UI thread.
    private val reqThread = HandlerThread("cam-requests").apply { start() }
    private val reqHandler = Handler(reqThread.looper)
    private val queued = AtomicBoolean(false)
    @Volatile private var pendingTap: PointF? = null
    @Volatile private var lastApply = 0L

    fun update(tap: PointF? = null) {
        if (tap != null) pendingTap = tap
        if (queued.compareAndSet(false, true)) {
            val wait = (lastApply + 50 - SystemClock.uptimeMillis()).coerceAtLeast(0L)
            reqHandler.postDelayed(
                {
                    queued.set(false)
                    lastApply = SystemClock.uptimeMillis()
                    val t = pendingTap
                    pendingTap = null
                    applyRequest(t)
                },
                wait,
            )
        }
    }

    private fun applyRequest(tap: PointF?) {
        val d = device ?: return
        val s = session ?: return
        val caps = c
        runCatching {
                val r = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                outputs().forEach { r.addTarget(it) }
                fun <T> put(key: R.Key<T>, value: T) {
                    if (key in caps.availableCaptureRequestKeys) r.set(key, value)
                }
                rates.find { it.upper == fps }?.let { put(R.CONTROL_AE_TARGET_FPS_RANGE, it) }
                if (iso > 0 && manual) {
                    put(R.CONTROL_AE_MODE, 0)
                    put(R.SENSOR_SENSITIVITY, iso)
                    put(R.SENSOR_EXPOSURE_TIME, speed)
                    put(R.SENSOR_FRAME_DURATION, max(speed, 1000000000L / fps))
                } else {
                    put(R.CONTROL_AE_MODE, 1)
                    put(R.CONTROL_AE_EXPOSURE_COMPENSATION, ev)
                }
                put(R.CONTROL_ZOOM_RATIO, limits.clamp(zoomOverride ?: max(zoom, minZoom)))
                put(R.CONTROL_AWB_MODE, if (kelvin > 0) 5 else wb)
                if (caps[C.FLASH_INFO_AVAILABLE] == true) put(R.FLASH_MODE, if (torch) 2 else 0)
                if (caps[C.CONTROL_AE_LOCK_AVAILABLE] == true)
                    put(R.CONTROL_AE_LOCK, aeLock && iso == 0)
                if (caps[C.CONTROL_AWB_LOCK_AVAILABLE] == true)
                    put(R.CONTROL_AWB_LOCK, aeLock)
                if (caps[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.contains(1) == true)
                    put(R.CONTROL_VIDEO_STABILIZATION_MODE, if (steady) 1 else 0)
                val modes = caps[C.CONTROL_AF_AVAILABLE_MODES] ?: intArrayOf()
                if (focus >= 0 && near > 0) {
                    put(R.CONTROL_AF_MODE, 0)
                    put(R.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, near))
                } else if (tap != null && 1 in modes) {
                    put(R.CONTROL_AF_MODE, 1)
                    if ((caps[C.CONTROL_MAX_REGIONS_AF] ?: 0) > 0) {
                        val a = caps[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!
                        val radius = min(a.width(), a.height()) / 20
                        val deg =
                            (caps[C.SENSOR_ORIENTATION]!! +
                                (if (front) 1 else -1) * (view?.display?.rotation ?: 0) * 90 +
                                360) % 360
                        val x = if (front) 1 - tap.x else tap.x
                        val y = tap.y
                        val u =
                            when (deg) {
                                90 -> y
                                180 -> 1 - x
                                270 -> 1 - y
                                else -> x
                            }
                        val v =
                            when (deg) {
                                90 -> 1 - x
                                180 -> 1 - y
                                270 -> x
                                else -> y
                            }
                        val px = (u * a.width()).toInt().coerceIn(radius, a.width() - radius)
                        val py = (v * a.height()).toInt().coerceIn(radius, a.height() - radius)
                        put(
                            R.CONTROL_AF_REGIONS,
                            arrayOf(
                                MeteringRectangle(
                                    a.left + px - radius,
                                    a.top + py - radius,
                                    radius * 2,
                                    radius * 2,
                                    1000,
                                )
                            ),
                        )
                    }
                    put(R.CONTROL_AF_TRIGGER, 1)
                    s.capture(r.build(), null, handler)
                    put(R.CONTROL_AF_TRIGGER, 0)
                } else if (3 in modes) put(R.CONTROL_AF_MODE, 3)
                else if (4 in modes) put(R.CONTROL_AF_MODE, 4)
                s.setRepeatingRequest(r.build(), monitor, handler)
            }
            .onFailure { e ->
                handler.post { if (device === d) message(e.message ?: "Request failed") }
            }
    }

    fun stop() {
        val old = stream ?: return
        stream = null
        configure()
        old.close()
        ctx.stopService(android.content.Intent(ctx, Broadcast::class.java))
    }
}
