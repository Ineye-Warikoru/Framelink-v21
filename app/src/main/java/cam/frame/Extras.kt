package cam.frame

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics as C
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import java.net.Inet4Address
import kotlin.math.*

// ---------------------------------------------------------------- Vibration

object Haptics {
    var enabled by mutableStateOf(true)
        private set

    var strength by mutableFloatStateOf(0.4f) // share of the motor's maximum
        private set

    private var vibrator: android.os.Vibrator? = null
    private var prefs: android.content.SharedPreferences? = null
    private var lastStep = 0
    private var lastTime = 0L

    fun init(context: Context) {
        vibrator = context.getSystemService(android.os.Vibrator::class.java)
        val p = context.getSharedPreferences("cam", 0)
        prefs = p
        enabled = p.getBoolean("vibrate", true)
        strength = p.getFloat("vibrateLevel", 0.4f)
    }

    fun setOn(value: Boolean) {
        enabled = value
        prefs?.edit()?.putBoolean("vibrate", value)?.apply()
    }

    fun setLevel(value: Float) {
        strength = value
        prefs?.edit()?.putFloat("vibrateLevel", value)?.apply()
    }

    /** Call with a dial's position (0..1); buzzes each time it passes a notch. */
    fun moved(position: Float) {
        val step = (position * 40).toInt()
        val now = android.os.SystemClock.elapsedRealtime()
        if (step == lastStep || now - lastTime < 40) return
        lastStep = step
        lastTime = now
        val v = vibrator ?: return
        if (!enabled) return
        val amplitude =
            if (v.hasAmplitudeControl()) (strength * 255).toInt().coerceIn(1, 255)
            else android.os.VibrationEffect.DEFAULT_AMPLITUDE
        v.vibrate(android.os.VibrationEffect.createOneShot(15, amplitude))
    }
}

// ---------------------------------------------------------------- Level indicator

/** Horizon level: the line stays level with the world; lime when the phone is straight. */
@Composable
fun LevelGauge(context: Context, modifier: Modifier = Modifier) {
    // Gravity in screen coordinates: x right, y up, z out of the screen.
    val gravity = remember { mutableStateOf(floatArrayOf(0f, 9.8f, 0f)) }
    DisposableEffect(context) {
        val manager = context.getSystemService(SensorManager::class.java)
        val sensor =
            manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        @Suppress("DEPRECATION")
        val display =
            context.getSystemService(android.view.WindowManager::class.java).defaultDisplay
        val smooth = floatArrayOf(0f, 9.8f, 0f)
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(e: SensorEvent) {
                    val x = e.values[0]
                    val y = e.values[1]
                    val sx: Float
                    val sy: Float
                    when (display.rotation) {
                        1 -> {
                            sx = -y
                            sy = x
                        }
                        2 -> {
                            sx = -x
                            sy = -y
                        }
                        3 -> {
                            sx = y
                            sy = -x
                        }
                        else -> {
                            sx = x
                            sy = y
                        }
                    }
                    smooth[0] += (sx - smooth[0]) * 0.18f
                    smooth[1] += (sy - smooth[1]) * 0.18f
                    smooth[2] += (e.values[2] - smooth[2]) * 0.18f
                    gravity.value = smooth.copyOf()
                }

                override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
            }
        if (sensor != null)
            manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        onDispose { manager.unregisterListener(listener) }
    }
    // State is only read while drawing, so sensor updates never rebuild the screen.
    Canvas(modifier.size(140.dp, 100.dp)) {
        val g = gravity.value
        val flat = hypot(g[0], g[1])
        val roll = if (flat < 2f) 0f else Math.toDegrees(atan2(g[0], g[1]).toDouble()).toFloat()
        val pitch = Math.toDegrees(atan2(g[2], flat).toDouble()).toFloat()
        val level = flat >= 2f && abs(roll) < 1f && abs(pitch) < 3f
        val color = if (level) lime else Color.White.copy(.85f)
        val cx = size.width / 2
        val cy = size.height / 2
        val radius = 40.dp.toPx()
        val line = 2.dp.toPx()
        drawCircle(Color.White.copy(.6f), radius, Offset(cx, cy), style = Stroke(line))
        // fixed reference marks
        for (side in listOf(-1f, 1f))
            drawLine(
                Color.White.copy(.6f),
                Offset(cx + side * (radius + 2.dp.toPx()), cy),
                Offset(cx + side * (radius + 20.dp.toPx()), cy),
                line,
            )
        // ladder
        for (i in 1..3) {
            val half = (6 + i * 4).dp.toPx() / 2
            for (side in listOf(-1f, 1f)) {
                val y = cy + side * (i * 8).dp.toPx()
                drawLine(Color.White.copy(.5f), Offset(cx - half, y), Offset(cx + half, y), line)
            }
        }
        // moving horizon: rotates with roll, slides with pitch
        val shift = (pitch / 45f).coerceIn(-1f, 1f) * radius * .8f
        rotate(roll, Offset(cx, cy)) {
            drawLine(
                color,
                Offset(cx - radius - 18.dp.toPx(), cy + shift),
                Offset(cx + radius + 18.dp.toPx(), cy + shift),
                line * 1.4f,
            )
        }
    }
}

// ---------------------------------------------------------------- RTSP info card

fun wifiIp(context: Context): String? {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val network = manager.activeNetwork ?: return null
    if (
        manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) !=
            true
    )
        return null
    return manager
        .getLinkProperties(network)
        ?.linkAddresses
        ?.map { it.address }
        ?.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
        ?.hostAddress
}

@Composable
fun Card(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(.6f))
            .pointerInput(Unit) { detectTapGestures { close() } },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxWidth(.82f)
                .fillMaxHeight(.92f)
                .background(Color(0xf2121316), RoundedCornerShape(18.dp))
                .pointerInput(Unit) { detectTapGestures {} }
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), color = lime, fontSize = 17.sp)
                Chip("Close") { close() }
            }
            content()
        }
    }
}

@Composable
private fun InfoRow(context: Context, label: String, value: String, copy: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(90.dp), color = Color.White.copy(.65f), fontSize = 13.sp)
        Text(value, Modifier.weight(1f), fontSize = 14.sp)
        if (copy)
            Chip("Copy") {
                context
                    .getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(label, value))
            }
    }
}

@Composable
fun InfoCard(m: Camera, close: () -> Unit, setup: () -> Unit) {
    val context: Context = m.ctx
    val live = m.stream != null
    val ip = remember(live) { wifiIp(context) }
    val password = m.password
    val port = m.port
    Card("RTSP network info", close) {
        Text(
            if (live) "Streaming now" else "Not streaming yet",
            color = if (live) lime else Color.White,
            fontSize = 13.sp,
        )
        InfoRow(context, "IP", ip ?: "Connect to Wi-Fi", ip != null)
        InfoRow(context, "Port", "$port", true)
        InfoRow(context, "Username", "camera", true)
        InfoRow(
            context,
            "Password",
            if (password.isEmpty()) "Not set yet (set it in stream setup)" else password,
            password.isNotEmpty(),
        )
        if (ip != null) {
            InfoRow(context, "Link", "rtsp://$ip:$port/live", true)
            if (password.isNotEmpty())
                InfoRow(
                    context,
                    "Full link",
                    "rtsp://camera:${Uri.encode(password)}@$ip:$port/live",
                    true,
                )
        }
        Chip(if (live) "Stream controls" else "Stream setup", true) { setup() }
    }
}

// ---------------------------------------------------------------- Settings menu

@Composable
fun SettingsMenu(
    m: Camera,
    side: Boolean,
    level: Boolean,
    grid: Boolean,
    onSide: () -> Unit,
    onLevel: () -> Unit,
    onGrid: () -> Unit,
    close: () -> Unit,
) {
    val live = m.stream != null
    Card("Settings", close) {
        Section("Layout and guides")
        Strip {
            Chip("Side controls", side) { onSide() }
            Chip("Level indicator", level) { onLevel() }
            Chip("Grid", grid) { onGrid() }
        }
        Section("Vibration on dials")
        Strip {
            Chip("Vibration", Haptics.enabled) { Haptics.setOn(!Haptics.enabled) }
        }
        if (Haptics.enabled)
            Param("Intensity", Haptics.strength, 0.05f, 1f) { Haptics.setLevel(it) }
        Section("Camera")
        Strip {
            Chip("AE/WB lock", m.aeLock) {
                m.aeLock = !m.aeLock
                m.update()
            }
            Chip(
                "Stabilisation",
                m.steady,
                m.c[C.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES]?.contains(1) == true,
            ) {
                m.steady = !m.steady
                m.update()
            }
            Chip("Flash", m.torch, m.c[C.FLASH_INFO_AVAILABLE] == true) {
                m.torch = !m.torch
                m.update()
            }
            Chip("Focus peaking", m.assist) { m.assist = !m.assist }
            Chip("2× preview", m.magnify) { m.magnify = !m.magnify }
        }
        if (live) Text("Stop streaming to change lens or format", fontSize = 12.sp)
        Section("Lens")
        Strip {
            m.ids.forEach { i ->
                val focal =
                    m.info(i)[C.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]
                        ?.firstOrNull()
                Chip("$i • $focal mm", i == m.id, !live) { m.change(i) }
            }
        }
        Section("Resolution")
        Strip {
            m.sizes.forEach { s ->
                Chip("${s.height}p", s == m.size, !live) {
                    m.setQuality(s)
                }
            }
        }
        Section("Frame rate")
        Strip {
            m.rates.forEach { r ->
                Chip("${r.upper} fps", m.fps == r.upper, !live) {
                    m.setFrameRate(r.upper)
                }
            }
        }
        Section("Stream")
        Strip {
            listOf(2, 4, 6, 10, 16, 24).forEach { b ->
                Chip("$b Mbps", b == m.mbps, !live) {
                    m.mbps = b
                    m.prefs.edit().putInt("mb", b).apply()
                }
            }
        }
        Strip { Chip("ONVIF beta", m.discover, !live) { m.discover = !m.discover } }
    }
}

@Composable
private fun Section(name: String) {
    Text(name, color = Color.White.copy(.65f), fontSize = 12.sp)
}

// ---------------------------------------------------------------- Side ("Pro") controls

val rulerPanels = listOf("ISO", "SPEED", "EV", "FOCUS", "WB", "ZOOM")

@Composable
fun SideColumn(
    names: List<String>,
    values: List<String>,
    selected: String,
    modifier: Modifier = Modifier,
    select: (String) -> Unit,
) {
    Column(
        modifier
            .width(72.dp)
            .fillMaxHeight()
            .padding(vertical = 8.dp)
            .background(Color.Black.copy(.35f), RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        names.forEachIndexed { i, name ->
            val color = if (name == selected) lime else Color.White
            Column(
                Modifier.fillMaxWidth().clickable { select(name) }.padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(name, color = color, fontSize = 11.sp)
                Text(values[i], color = color, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}

/** One notch on a dial: where it sits (0..1) and its label, if it is a major value. */
class Mark(val pos: Float, val label: String?)

/** Labelled major values with [minor] plain notches between each pair. */
fun marks(
    values: List<Float>,
    position: (Float) -> Float,
    label: (Float) -> String,
    minor: Int = 2,
): List<Mark> {
    val majors = values.map { Mark(position(it).coerceIn(0f, 1f), label(it)) }.sortedBy { it.pos }
    val between =
        majors.zipWithNext().flatMap { (a, b) ->
            (1..minor).map { Mark(a.pos + (b.pos - a.pos) * it / (minor + 1), null) }
        }
    return majors + between
}

/**
 * A dial with fixed ends. The scale follows the finger: drag up (or left) to increase.
 * [position] runs from 0 to 1 and [span] is the on-screen length of the whole scale.
 */
@Composable
fun Dial(
    key: String,
    value: String,
    position: Float,
    notches: List<Mark>,
    span: Dp,
    vertical: Boolean,
    auto: Boolean,
    modifier: Modifier = Modifier,
    autoLabel: String = "AUTO",
    onAuto: () -> Unit,
    onMove: (Float) -> Unit,
) {
    val current by rememberUpdatedState(position)
    val move by rememberUpdatedState(onMove)
    val drag =
        Modifier.pointerInput(key, vertical) {
            var p = 0f
            val step = { delta: Float ->
                p = (p - delta / span.toPx()).coerceIn(0f, 1f)
                Haptics.moved(p)
                move(p)
            }
            if (vertical)
                detectVerticalDragGestures(onDragStart = { p = current }) { change, dy ->
                    change.consume()
                    step(dy)
                }
            else
                detectHorizontalDragGestures(onDragStart = { p = current }) { change, dx ->
                    change.consume()
                    step(dx)
                }
        }
    val face: @Composable (Modifier) -> Unit = { size ->
        Canvas(
            size.background(Color.Black.copy(.45f), RoundedCornerShape(14.dp)).clipToBounds().then(drag)
        ) {
            val length = if (vertical) this.size.height else this.size.width
            val middle = length / 2
            val total = span.toPx()
            val paint =
                android.graphics.Paint().apply {
                    isAntiAlias = true
                    textSize = 11.sp.toPx()
                    textAlign =
                        if (vertical) android.graphics.Paint.Align.RIGHT
                        else android.graphics.Paint.Align.CENTER
                }
            val room = if (vertical) 15.dp.toPx() else 36.dp.toPx()
            var lastLabel = -10000f
            for (mark in notches.sortedBy { it.pos }) {
                val at = middle + (mark.pos - current) * total
                if (at < 0 || at > length) continue
                val major = mark.label != null
                val fade = (1f - (abs(at - middle) / middle) * .7f).coerceIn(.25f, 1f)
                val tick = (if (major) 14 else 7).dp.toPx()
                val color = Color.White.copy(fade)
                if (vertical)
                    drawLine(
                        color,
                        Offset(this.size.width - tick - 4.dp.toPx(), at),
                        Offset(this.size.width - 4.dp.toPx(), at),
                        (if (major) 2 else 1).dp.toPx(),
                    )
                else
                    drawLine(
                        color,
                        Offset(at, this.size.height - tick - 4.dp.toPx()),
                        Offset(at, this.size.height - 4.dp.toPx()),
                        (if (major) 2 else 1).dp.toPx(),
                    )
                val label = mark.label
                if (label != null && at - lastLabel >= room) {
                    lastLabel = at
                    paint.color = android.graphics.Color.argb((fade * 255).toInt(), 255, 255, 255)
                    drawIntoCanvas {
                        if (vertical)
                            it.nativeCanvas.drawText(
                                label,
                                this.size.width - 22.dp.toPx(),
                                at + 4.dp.toPx(),
                                paint,
                            )
                        else it.nativeCanvas.drawText(label, at, 16.dp.toPx(), paint)
                    }
                }
            }
            if (vertical)
                drawLine(
                    lime,
                    Offset(this.size.width - 24.dp.toPx(), middle),
                    Offset(this.size.width, middle),
                    3.dp.toPx(),
                )
            else
                drawLine(
                    lime,
                    Offset(middle, this.size.height - 24.dp.toPx()),
                    Offset(middle, this.size.height),
                    3.dp.toPx(),
                )
        }
    }
    if (vertical)
        Column(
            modifier.width(92.dp).fillMaxHeight().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(value, color = lime, fontSize = 13.sp, maxLines = 1)
            face(Modifier.weight(1f).fillMaxWidth())
            Chip(autoLabel, auto) { onAuto() }
        }
    else
        Column(modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(value, color = lime, fontSize = 14.sp)
                Spacer(Modifier.width(14.dp))
                Chip(autoLabel, auto) { onAuto() }
            }
            face(Modifier.fillMaxWidth(.9f).height(52.dp))
        }
}

/** The dial for whichever camera control is selected. */
@Composable
fun DialFor(m: Camera, panel: String, value: String, vertical: Boolean, modifier: Modifier = Modifier) {
    with(m) {
        val caps = c
        when (panel) {
            "ISO",
            "SPEED" -> {
                val ir = caps[C.SENSOR_INFO_SENSITIVITY_RANGE]
                val tr = caps[C.SENSOR_INFO_EXPOSURE_TIME_RANGE]
                if (manual && ir != null && tr != null) {
                    val isIso = panel == "ISO"
                    val shortest = if (isIso) ir.lower.toDouble() else tr.lower.toDouble()
                    val longest =
                        if (isIso) ir.upper.toDouble()
                        else min(tr.upper, 1000000000L / fps).toDouble()
                    val low = ln(shortest)
                    val high = ln(longest)
                    val at = { v: Double -> ((ln(max(v, 1.0)) - low) / (high - low)).toFloat() }
                    val now =
                        if (isIso) (if (iso == 0) lastIso else iso).toDouble()
                        else (if (speed == 0L) lastTime else speed).toDouble()
                    val notches =
                        if (isIso)
                            marks(
                                listOf(
                                        50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800,
                                        1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400,
                                    )
                                    .filter { it >= ir.lower && it <= ir.upper }
                                    .map { it.toFloat() },
                                { at(it.toDouble()) },
                                { "${it.toInt()}" },
                                1,
                            )
                        else
                            marks(
                                listOf(
                                        15, 30, 50, 60, 100, 125, 250, 500, 1000, 2000, 4000, 8000,
                                        12000,
                                    )
                                    .filter { 1e9 / it >= shortest && 1e9 / it <= longest * 1.001 }
                                    .map { it.toFloat() },
                                { at(1e9 / it) },
                                { "1/${it.toInt()}" },
                                2,
                            )
                    Dial(
                        panel,
                        value,
                        at(now).coerceIn(0f, 1f),
                        notches,
                        640.dp,
                        vertical,
                        iso == 0,
                        modifier,
                        onAuto = {
                            iso = 0
                            speed = 0
                            update()
                        },
                    ) { p ->
                        if (iso == 0) exposure()
                        val target = exp(low + p * (high - low))
                        if (isIso) iso = ir.clamp(target.roundToInt())
                        else speed = tr.clamp(target.toLong())
                        update()
                    }
                } else Text("Manual sensor control unavailable")
            }
            "EV" -> {
                val r = caps[C.CONTROL_AE_COMPENSATION_RANGE]
                val step = caps[C.CONTROL_AE_COMPENSATION_STEP]?.toFloat() ?: 0f
                if (r != null && r.upper > r.lower && step > 0f) {
                    val span = (r.upper - r.lower).toFloat()
                    val halves =
                        (-10..10)
                            .map { it * 0.5f }
                            .filter { it / step >= r.lower - .01f && it / step <= r.upper + .01f }
                    Dial(
                        panel,
                        if (iso != 0) "AE off" else value,
                        (ev - r.lower) / span,
                        marks(halves, { (it / step - r.lower) / span }, { "%+.1f".format(it) }, 4),
                        460.dp,
                        vertical,
                        ev == 0,
                        modifier,
                        autoLabel = "ZERO",
                        onAuto = {
                            ev = 0
                            update()
                        },
                    ) { p ->
                        if (iso == 0) {
                            ev = (r.lower + p * span).roundToInt()
                            update()
                        }
                    }
                }
            }
            "FOCUS" -> {
                val limit = near
                if (limit > 0) {
                    // square-root scale gives far distances more room
                    val at = { d: Float -> sqrt((d / limit).coerceIn(0f, 1f)) }
                    val majors =
                        listOf(0f, 0.25f, 0.5f, 1f, 2f, 3f, 4f, 5f, 6f, 8f)
                            .filter { it < limit - .3f } + limit
                    Dial(
                        panel,
                        value,
                        at(max(focus, 0f)),
                        marks(
                            majors,
                            at,
                            { if (it == 0f) "∞" else "%.2f".format(it).trimEnd('0').trimEnd('.') },
                            3,
                        ),
                        560.dp,
                        vertical,
                        focus < 0,
                        modifier,
                        onAuto = {
                            focus = -1f
                            update()
                        },
                    ) { p ->
                        focus = p * p * limit
                        update()
                    }
                } else Text("Fixed focus lens")
            }
            "WB" -> {
                Dial(
                    panel,
                    value,
                    ((if (kelvin == 0) 5500 else kelvin) - 2300) / 7700f,
                    marks(
                        listOf(
                            2500f, 3000f, 3500f, 4000f, 4500f, 5000f, 5500f, 6000f, 6500f, 7000f,
                            7500f, 8000f, 9000f, 10000f,
                        ),
                        { (it - 2300f) / 7700f },
                        { "${it.toInt()}K" },
                        4,
                    ),
                    720.dp,
                    vertical,
                    kelvin == 0 && wb == 1,
                    modifier,
                    onAuto = {
                        kelvin = 0
                        wb = 1
                        update()
                    },
                ) { p ->
                    val next = ((2300 + p * 7700) / 100f).roundToInt() * 100
                    if (next != kelvin) {
                        kelvin = next
                        update()
                    }
                }
            }
            "ZOOM" -> {
                val low = ln(minZoom)
                val high = ln(limits.upper)
                if (high > low) {
                    val at = { z: Float -> (ln(z) - low) / (high - low) }
                    val majors =
                        listOf(0.6f, 1f, 2f, 3f, 5f, 10f, 20f, 50f, 100f)
                            .filter { it >= minZoom - .01f && it <= limits.upper + .01f }
                    Dial(
                        panel,
                        value,
                        at(max(zoom, minZoom)).coerceIn(0f, 1f),
                        marks(
                            majors,
                            at,
                            { if (it < 1f) "%.1f×".format(it) else "${it.toInt()}×" },
                            4,
                        ),
                        600.dp,
                        vertical,
                        false,
                        modifier,
                        autoLabel = "1×",
                        onAuto = {
                            zoom = max(1f, minZoom)
                            update()
                        },
                    ) { p ->
                        zoom = max(exp(low + p * (high - low)), minZoom)
                        update()
                    }
                }
            }
        }
    }
}

/** LOOK: pick a setting, then turn its dial. */
@Composable
fun LookDial(m: Camera) {
    var selected by remember { mutableStateOf("Exposure") }
    val names =
        listOf("Exposure", "Contrast", "Saturation", "Temperature", "Tint", "Gamma") +
            if (m.lutName != "Off") listOf("LUT strength") else emptyList()
    val name = if (selected in names) selected else "Exposure"
    Strip { names.forEach { n -> Chip(n, n == name) { selected = n } } }
    val low: Float
    val high: Float
    val normal: Float
    val now: Float
    val set: (Float) -> Unit
    val majors: List<Float>
    when (name) {
        "Contrast" -> {
            low = .5f; high = 1.5f; normal = 1f; now = m.contrast; set = { m.contrast = it }
            majors = listOf(.5f, .75f, 1f, 1.25f, 1.5f)
        }
        "Saturation" -> {
            low = 0f; high = 2f; normal = 1f; now = m.saturation; set = { m.saturation = it }
            majors = listOf(0f, .5f, 1f, 1.5f, 2f)
        }
        "Temperature" -> {
            low = -1f; high = 1f; normal = 0f; now = m.temp; set = { m.temp = it }
            majors = listOf(-1f, -.5f, 0f, .5f, 1f)
        }
        "Tint" -> {
            low = -1f; high = 1f; normal = 0f; now = m.tint; set = { m.tint = it }
            majors = listOf(-1f, -.5f, 0f, .5f, 1f)
        }
        "Gamma" -> {
            low = .6f; high = 1.6f; normal = 1f; now = m.gamma; set = { m.gamma = it }
            majors = listOf(.6f, .8f, 1f, 1.2f, 1.4f, 1.6f)
        }
        "LUT strength" -> {
            low = 0f; high = 1f; normal = 1f; now = m.lutMix; set = { m.lutMix = it }
            majors = listOf(0f, .25f, .5f, .75f, 1f)
        }
        else -> {
            low = -2f; high = 2f; normal = 0f; now = m.exposure; set = { m.exposure = it }
            majors = listOf(-2f, -1f, 0f, 1f, 2f)
        }
    }
    Dial(
        name,
        "%.2f".format(now),
        ((now - low) / (high - low)).coerceIn(0f, 1f),
        marks(majors, { (it - low) / (high - low) }, { "%.2f".format(it).trimEnd('0').trimEnd('.') }, 4),
        480.dp,
        false,
        now == normal,
        autoLabel = "RESET",
        onAuto = { set(normal) },
    ) { p ->
        set(low + p * (high - low))
    }
}
