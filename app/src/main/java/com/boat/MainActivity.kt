package com.boat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---------- Palette ----------
private val NavyDeep = Color(0xFF07101F)
private val NavySlate = Color(0xFF0F1D38)
private val CardBg = Color(0xFF14233F)
private val TrackBg = Color(0xFF0B1730)
private val Cyan = Color(0xFF22D3EE)
private val Teal = Color(0xFF14B8A6)
private val Emerald = Color(0xFF10B981)
private val Amber = Color(0xFFF59E0B)
private val Crimson = Color(0xFFDC2626)
private val TextDim = Color(0xFF8FA3C0)
private val TextMain = Color(0xFFE6F1FF)

private const val MAX_WHEEL_DEG = 135f
private const val TARGET_NAME = "ESP32_LAUNCH"
private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

private fun two(n: Int): String = abs(n).toString().padStart(2, '0')

@SuppressLint("MissingPermission")
class MainActivity : ComponentActivity() {

    // UI state
    private var throttle by mutableIntStateOf(0)      // -99..99  (+ = Forward, - = Backward)
    private var steer by mutableIntStateOf(0)         // -60..60  (+ = Right,   - = Left)
    private var connected by mutableStateOf(false)
    private var status by mutableStateOf("DISCONNECTED")
    private var deviceName by mutableStateOf("")
    private var showPicker by mutableStateOf(false)
    private var pairedDevices by mutableStateOf<List<BluetoothDevice>>(emptyList())

    // Bluetooth state
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var outStream: OutputStream? = null

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res.isNotEmpty() && res.values.all { it }) {
                openPicker()
            } else {
                Toast.makeText(this, "Bluetooth permission is required", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            // 100 ms sender loop: send on change + keepalive every 500 ms
            LaunchedEffect(Unit) {
                var last = ""
                var lastTime = 0L
                while (true) {
                    delay(100)
                    if (connected) {
                        val pkt = packet()
                        val now = SystemClock.elapsedRealtime()
                        if (pkt != last || now - lastTime >= 500) {
                            val ok = withContext(Dispatchers.IO) { write(pkt) }
                            if (ok) {
                                last = pkt
                                lastTime = now
                            } else {
                                connectionLost()
                            }
                        }
                    } else {
                        last = ""
                    }
                }
            }

            BoatApp(
                status = status,
                connected = connected,
                deviceName = deviceName,
                throttle = throttle,
                steer = steer,
                onThrottle = { throttle = it },
                onSteer = { steer = it },
                onConnect = { onConnectClick() },
                onStop = { emergencyStop() }
            )

            if (showPicker) {
                AlertDialog(
                    onDismissRequest = { showPicker = false },
                    containerColor = CardBg,
                    title = { Text("Select paired device", color = TextMain) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            pairedDevices.forEach { d ->
                                val name = d.name ?: d.address
                                val isTarget = name == TARGET_NAME
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip2(RoundedCornerShape(10.dp))
                                        .background(if (isTarget) Teal.copy(alpha = 0.25f) else TrackBg)
                                        .border(1.dp, if (isTarget) Cyan else TextDim.copy(alpha = 0.3f), RoundedCornerShape(10.dp))
                                        .clickable { connectTo(d) }
                                        .padding(12.dp)
                                ) {
                                    Column {
                                        Text(name, color = TextMain, fontWeight = FontWeight.Bold)
                                        Text(d.address, color = TextDim, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showPicker = false }) {
                            Text("Cancel", color = Cyan)
                        }
                    }
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        closeQuiet()
    }

    // ---------- Protocol ----------
    private fun packet(): String {
        val t = throttle
        val s = steer
        return (if (t >= 0) "F" else "B") + two(t) + (if (s >= 0) "R" else "L") + two(s)
    }

    @Synchronized
    private fun write(text: String): Boolean {
        val o = outStream ?: return false
        return try {
            o.write(text.toByteArray(Charsets.US_ASCII))
            o.flush()
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun emergencyStop() {
        throttle = 0
        if (connected) Thread { write("S") }.start()
    }

    // ---------- Bluetooth ----------
    private fun onConnectClick() {
        if (connected) {
            disconnect()
            return
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val need = arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (need.isNotEmpty()) {
                permLauncher.launch(need.toTypedArray())
                return
            }
        }
        openPicker()
    }

    private fun openPicker() {
        val adapter: BluetoothAdapter? = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth not available on this device", Toast.LENGTH_LONG).show()
            return
        }
        if (!adapter.isEnabled) {
            Toast.makeText(this, "Turn Bluetooth on first", Toast.LENGTH_LONG).show()
            return
        }
        val list = adapter.bondedDevices.orEmpty()
            .sortedWith(compareBy({ it.name != TARGET_NAME }, { it.name ?: "" }))
        if (list.isEmpty()) {
            Toast.makeText(
                this,
                "No paired devices. Pair $TARGET_NAME in Android Bluetooth settings first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        pairedDevices = list
        showPicker = true
    }

    private fun connectTo(d: BluetoothDevice) {
        showPicker = false
        status = "CONNECTING..."
        deviceName = d.name ?: d.address
        throttle = 0
        steer = 0
        Thread {
            try {
                val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
                adapter?.cancelDiscovery()
                val s = d.createRfcommSocketToServiceRecord(SPP_UUID)
                s.connect()
                socket = s
                outStream = s.outputStream
                connected = true
                status = "CONNECTED"
            } catch (e: Exception) {
                closeQuiet()
                connected = false
                status = "FAILED - TAP CONNECT"
            }
        }.start()
    }

    private fun disconnect() {
        throttle = 0
        steer = 0
        status = "DISCONNECTING..."
        Thread {
            write("S")
            closeQuiet()
            connected = false
            status = "DISCONNECTED"
        }.start()
    }

    private fun connectionLost() {
        closeQuiet()
        connected = false
        throttle = 0
        steer = 0
        status = "CONNECTION LOST"
    }

    private fun closeQuiet() {
        try { outStream?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        outStream = null
        socket = null
    }
}

// small helper so the picker rows clip to their rounded shape
private fun Modifier.clip2(shape: androidx.compose.ui.graphics.Shape): Modifier =
    this.then(Modifier.androidxClip(shape))

private fun Modifier.androidxClip(shape: androidx.compose.ui.graphics.Shape): Modifier =
    androidx.compose.ui.draw.clip(shape)

// ---------- UI ----------
@Composable
fun BoatApp(
    status: String,
    connected: Boolean,
    deviceName: String,
    throttle: Int,
    steer: Int,
    onThrottle: (Int) -> Unit,
    onSteer: (Int) -> Unit,
    onConnect: () -> Unit,
    onStop: () -> Unit
) {
    MaterialTheme {
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(NavyDeep, NavySlate)))
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // ---- LEFT: latching throttle ----
                Row(
                    Modifier
                        .fillMaxHeight()
                        .width(150.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ThrottleSlider(
                        value = throttle,
                        onChange = onThrottle,
                        modifier = Modifier
                            .width(72.dp)
                            .fillMaxHeight()
                    )
                    Column(
                        Modifier
                            .fillMaxHeight()
                            .padding(vertical = 14.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("FWD\n99", color = Emerald, fontSize = 13.sp, fontWeight = FontWeight.Bold, lineHeight = 15.sp)
                        Text("STOP\n0", color = Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold, lineHeight = 15.sp)
                        Text("BACK\n99", color = Amber, fontSize = 13.sp, fontWeight = FontWeight.Bold, lineHeight = 15.sp)
                    }
                }

                // ---- CENTER: steering wheel ----
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    contentAlignment = Alignment.Center
                ) {
                    SteeringWheel(
                        onSteer = onSteer,
                        modifier = Modifier
                            .fillMaxHeight()
                            .aspectRatio(1f, matchHeightConstraintsFirst = true)
                    )
                    Text(
                        "L", color = TextDim, fontSize = 22.sp, fontWeight = FontWeight.Black,
                        modifier = Modifier.align(Alignment.CenterStart)
                    )
                    Text(
                        "R", color = TextDim, fontSize = 22.sp, fontWeight = FontWeight.Black,
                        modifier = Modifier.align(Alignment.CenterEnd)
                    )
                }

                // ---- RIGHT: readouts and actions ----
                Column(
                    Modifier
                        .width(210.dp)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val dot = when {
                        connected -> Emerald
                        status.startsWith("CONNECTING") || status.startsWith("DISCONNECTING") -> Amber
                        status.startsWith("FAILED") || status.startsWith("CONNECTION LOST") -> Crimson
                        else -> TextDim
                    }
                    InfoCard(accent = dot) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("CONNECTION", color = TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(10.dp).background(dot, CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Text(status, color = TextMain, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            }
                            if (deviceName.isNotEmpty() && connected) {
                                Text(deviceName, color = Cyan, fontSize = 11.sp)
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val fbLetter = when {
                            throttle > 0 -> "F"
                            throttle < 0 -> "B"
                            else -> "S"
                        }
                        val fbColor = when {
                            throttle > 0 -> Emerald
                            throttle < 0 -> Amber
                            else -> Cyan
                        }
                        InfoCard(accent = fbColor, modifier = Modifier.weight(1f)) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("F/B", color = TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(fbLetter + two(throttle), color = fbColor, fontSize = 26.sp, fontWeight = FontWeight.Black)
                            }
                        }
                        val stLetter = when {
                            steer > 0 -> "R"
                            steer < 0 -> "L"
                            else -> "C"
                        }
                        InfoCard(accent = Cyan, modifier = Modifier.weight(1f)) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("STEER", color = TextDim, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                Text(stLetter + two(steer), color = Cyan, fontSize = 26.sp, fontWeight = FontWeight.Black)
                            }
                        }
                    }

                    Button(
                        onClick = onConnect,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (connected) Color(0xFF334155) else Teal,
                            contentColor = Color.White
                        )
                    ) {
                        Text(
                            if (connected) "DISCONNECT" else "CONNECT",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                    }

                    Button(
                        onClick = onStop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .border(2.dp, Color(0xFFFF6B6B).copy(alpha = 0.8f), RoundedCornerShape(16.dp)),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Crimson,
                            contentColor = Color.White
                        )
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("S", fontSize = 44.sp, fontWeight = FontWeight.Black, textAlign = TextAlign.Center)
                            Text("EMERGENCY STOP", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun InfoCard(
    accent: Color,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier
            .background(CardBg, RoundedCornerShape(14.dp))
            .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        content()
    }
}

private fun yToValue(y: Float, h: Float, pad: Float): Int {
    val t = ((y - pad) / (h - 2f * pad)).coerceIn(0f, 1f)
    val v = ((0.5f - t) * 2f * 99f).roundToInt().coerceIn(-99, 99)
    return if (abs(v) <= 2) 0 else v
}

@Composable
fun ThrottleSlider(
    value: Int,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val pad = 22.dp.toPx()
                val h = size.height.toFloat()
                val down = awaitFirstDown()
                onChange(yToValue(down.position.y, h, pad))
                down.consume()
                do {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull()
                    if (c != null) {
                        onChange(yToValue(c.position.y, h, pad))
                        c.consume()
                    }
                } while (ev.changes.any { it.pressed })
                // NO auto-return: value stays latched
            }
        }
    ) {
        val w = size.width
        val h = size.height
        val pad = 22.dp.toPx()
        val cx = w / 2f
        val trackW = 16.dp.toPx()
        val accent = when {
            value > 0 -> Emerald
            value < 0 -> Amber
            else -> Cyan
        }

        // track
        drawRoundRect(
            color = TrackBg,
            topLeft = Offset(cx - trackW / 2f, pad),
            size = Size(trackW, h - 2f * pad),
            cornerRadius = CornerRadius(trackW / 2f)
        )
        drawRoundRect(
            color = Cyan.copy(alpha = 0.35f),
            topLeft = Offset(cx - trackW / 2f, pad),
            size = Size(trackW, h - 2f * pad),
            cornerRadius = CornerRadius(trackW / 2f),
            style = Stroke(1.5.dp.toPx())
        )

        // ticks
        val tickValues = listOf(99, 66, 33, 0, -33, -66, -99)
        for (tv in tickValues) {
            val ty = pad + (0.5f - tv / 198f) * (h - 2f * pad)
            val len = if (tv == 0) 20.dp.toPx() else 10.dp.toPx()
            val col = if (tv == 0) Cyan else TextDim.copy(alpha = 0.6f)
            drawLine(col, Offset(cx - trackW / 2f - len, ty), Offset(cx - trackW / 2f - 3.dp.toPx(), ty), 2.dp.toPx(), StrokeCap.Round)
            drawLine(col, Offset(cx + trackW / 2f + 3.dp.toPx(), ty), Offset(cx + trackW / 2f + len, ty), 2.dp.toPx(), StrokeCap.Round)
        }

        // fill from center to thumb
        val midY = h / 2f
        val thumbY = pad + (0.5f - value / 198f) * (h - 2f * pad)
        val top = min(midY, thumbY)
        val bottom = max(midY, thumbY)
        if (bottom - top > 1f) {
            drawRoundRect(
                brush = Brush.verticalGradient(
                    listOf(accent.copy(alpha = 0.95f), accent.copy(alpha = 0.55f)),
                    startY = top, endY = bottom
                ),
                topLeft = Offset(cx - trackW / 2f, top),
                size = Size(trackW, bottom - top),
                cornerRadius = CornerRadius(trackW / 2f)
            )
        }

        // thumb with glow
        val center = Offset(cx, thumbY)
        drawCircle(
            brush = Brush.radialGradient(
                listOf(accent.copy(alpha = 0.55f), Color.Transparent),
                center = center, radius = 30.dp.toPx()
            ),
            radius = 30.dp.toPx(), center = center
        )
        drawCircle(accent, radius = 17.dp.toPx(), center = center)
        drawCircle(NavyDeep, radius = 12.dp.toPx(), center = center)
        drawCircle(accent, radius = 5.dp.toPx(), center = center)
    }
}

@Composable
fun SteeringWheel(
    onSteer: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var deg by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                job?.cancel()
                val cx = size.width / 2f
                val cy = size.height / 2f
                fun ang(p: Offset): Float =
                    Math.toDegrees(atan2((p.x - cx).toDouble(), -(p.y - cy).toDouble())).toFloat()

                val base = deg
                val start = ang(down.position)
                down.consume()
                do {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull()
                    if (c != null) {
                        var d = ang(c.position) - start
                        while (d > 180f) d -= 360f
                        while (d < -180f) d += 360f
                        deg = (base + d).coerceIn(-MAX_WHEEL_DEG, MAX_WHEEL_DEG)
                        onSteer((deg / MAX_WHEEL_DEG * 60f).roundToInt().coerceIn(-60, 60))
                        c.consume()
                    }
                } while (ev.changes.any { it.pressed })

                // Auto-center: steering value goes to 0 instantly, wheel springs back visually
                onSteer(0)
                job = scope.launch {
                    animate(
                        initialValue = deg,
                        targetValue = 0f,
                        animationSpec = spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium)
                    ) { v, _ -> deg = v }
                }
            }
        }
    ) {
        val s = size.minDimension
        val c = center
        val r = s / 2f * 0.86f
        val grip = r * 0.17f

        // glow
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Cyan.copy(alpha = 0.22f), Color.Transparent),
                center = c, radius = s / 2f
            ),
            radius = s / 2f, center = c
        )

        // fixed reference tick at top
        drawLine(
            Cyan, Offset(c.x, c.y - s / 2f * 0.995f), Offset(c.x, c.y - s / 2f * 0.935f),
            4.dp.toPx(), StrokeCap.Round
        )

        rotate(degrees = deg, pivot = c) {
            // outer grip ring
            drawCircle(
                brush = Brush.sweepGradient(
                    listOf(
                        Color(0xFF1E3A5F), Color(0xFF3B6EA5), Color(0xFF1E3A5F),
                        Color(0xFF3B6EA5), Color(0xFF1E3A5F)
                    ),
                    center = c
                ),
                radius = r, center = c, style = Stroke(grip)
            )
            // rim edges
            drawCircle(Cyan.copy(alpha = 0.7f), radius = r + grip / 2f, center = c, style = Stroke(1.5.dp.toPx()))
            drawCircle(Cyan.copy(alpha = 0.35f), radius = r - grip / 2f, center = c, style = Stroke(1.5.dp.toPx()))

            // spokes: left, right, down
            val spokeEnd = r - grip / 2f
            val dirs = listOf(Offset(-1f, 0f), Offset(1f, 0f), Offset(0f, 1f))
            for (d in dirs) {
                val end = Offset(c.x + d.x * spokeEnd, c.y + d.y * spokeEnd)
                drawLine(Color(0xFF2B4F7C), c, end, r * 0.13f, StrokeCap.Round)
                drawLine(Cyan.copy(alpha = 0.45f), c, end, r * 0.035f, StrokeCap.Round)
            }

            // top marker on the grip (rotates with wheel)
            drawLine(
                Cyan,
                Offset(c.x, c.y - r - grip / 2f),
                Offset(c.x, c.y - r + grip / 2f),
                6.dp.toPx(), StrokeCap.Round
            )

            // center hub
            val hubR = r * 0.24f
            drawCircle(
                brush = Brush.radialGradient(
                    listOf(Color(0xFF3B6EA5), Color(0xFF0E1F3D)),
                    center = c, radius = hubR
                ),
                radius = hubR, center = c
            )
            drawCircle(Cyan, radius = hubR, center = c, style = Stroke(3.dp.toPx()))
            drawCircle(Teal, radius = hubR * 0.38f, center = c)
            drawCircle(NavyDeep, radius = hubR * 0.18f, center = c)
        }
    }
}
