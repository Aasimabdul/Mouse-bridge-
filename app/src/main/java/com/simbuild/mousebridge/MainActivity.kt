package com.simbuild.mousebridge

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

private val palettes = listOf(
    Color(0xFF07111F) to Color(0xFF35D7FF),
    Color(0xFF111111) to Color(0xFFB8F34A),
    Color(0xFF171126) to Color(0xFFB99BFF),
    Color(0xFF10201C) to Color(0xFF6DE7B0)
)

class MainActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bridge by mutableStateOf(MouseBridgeConnection())
    private var connected by mutableStateOf(false)
    private var paletteIndex by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bridge.start { state -> mainHandler.post { connected = state } }
        setContent {
            val (background, accent) = palettes[paletteIndex]
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = background) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(10.dp)
                            .background(background)
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    bridge.move(dragAmount.x.roundToInt(), dragAmount.y.roundToInt())
                                }
                            }
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onTap = { bridge.click(BUTTON_LEFT) },
                                    onLongPress = { bridge.click(BUTTON_RIGHT) }
                                )
                            }
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    var previousY: Float? = null
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.size < 2) break
                                        val averageY = pressed.map { it.position.y }.average().toFloat()
                                        val previous = previousY
                                        if (previous != null) {
                                            val steps = ((previous - averageY) / 36f).toInt()
                                            if (steps != 0) bridge.wheel(steps.coerceIn(-8, 8))
                                        }
                                        previousY = averageY
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(8.dp)
                                .background(accent.copy(alpha = 0.14f), CircleShape)
                                .pointerInput(Unit) {
                                    detectTapGestures { paletteIndex = (paletteIndex + 1) % palettes.size }
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("●", color = accent, fontSize = 13.sp)
                        }
                        Text(
                            text = "●",
                            color = if (connected) accent else accent.copy(alpha = 0.35f),
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        bridge.close()
        super.onDestroy()
    }
}

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2
private const val BUTTON_MIDDLE = 4

/**
 * Fixed 7-byte protocol sender. It discovers the Windows receiver on UDP/5001
 * and streams packets to TCP/5000. Connection retries run in the background.
 */
private class MouseBridgeConnection : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var output: BufferedOutputStream? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var stateCallback: ((Boolean) -> Unit)? = null
    @Volatile private var currentButtons = 0

    fun start(onState: (Boolean) -> Unit) {
        stateCallback = onState
        if (!running.compareAndSet(false, true)) return
        thread(name = "MouseBridge-Discovery", isDaemon = true) {
            while (running.get()) {
                try {
                    onState(false)
                    val host = discoverHost()
                    if (host == null) {
                        Thread.sleep(1200)
                        continue
                    }
                    val client = Socket()
                    client.tcpNoDelay = true
                    client.soTimeout = 1500
                    client.connect(java.net.InetSocketAddress(host, 5000), 1800)
                    socket = client
                    output = BufferedOutputStream(client.getOutputStream())
                    currentButtons = 0
                    onState(true)
                    // Read until the receiver closes the connection; timeout lets us
                    // periodically notice app shutdown without blocking forever.
                    while (running.get() && !client.isClosed) {
                        try {
                            if (client.getInputStream().read() == -1) break
                        } catch (_: java.net.SocketTimeoutException) {
                            // Normal: the receiver does not send data back.
                        }
                    }
                } catch (_: Exception) {
                    // A disconnect is expected during roaming or PC sleep.
                } finally {
                    releaseAllButtons()
                    try { output?.close() } catch (_: Exception) {}
                    try { socket?.close() } catch (_: Exception) {}
                    output = null
                    socket = null
                    stateCallback?.invoke(false)
                }
                if (running.get()) Thread.sleep(900)
            }
        }
    }

    private fun discoverHost(): InetAddress? {
        val message = "MOUSEBRIDGE_DISCOVER".toByteArray(Charsets.US_ASCII)
        DatagramSocket().use { udp ->
            udp.broadcast = true
            udp.soTimeout = 1200
            val target = InetAddress.getByName("255.255.255.255")
            udp.send(DatagramPacket(message, message.size, target, 5001))
            val buffer = ByteArray(128)
            val response = DatagramPacket(buffer, buffer.size)
            try {
                udp.receive(response)
            } catch (_: java.net.SocketTimeoutException) {
                return null
            }
            val text = String(response.data, response.offset, response.length, Charsets.US_ASCII)
            if (!text.startsWith("MOUSEBRIDGE_HERE:") || !text.endsWith(":5000")) return null
            return try { InetAddress.getByName(text.removePrefix("MOUSEBRIDGE_HERE:").removeSuffix(":5000")) }
            catch (_: Exception) { null }
        }
    }

    @Synchronized fun move(dx: Int, dy: Int) {
        val safeX = dx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val safeY = dy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        send(1, 0, safeX, safeY, 0)
    }

    @Synchronized fun wheel(steps: Int) {
        send(3, 0, 0, 0, steps.coerceIn(-127, 127))
    }

    @Synchronized fun click(button: Int) {
        val bit = when (button) { BUTTON_LEFT -> 1; BUTTON_RIGHT -> 2; else -> 4 }
        setButtons(currentButtons or bit)
        thread(isDaemon = true) {
            try { Thread.sleep(65) } catch (_: InterruptedException) {}
            synchronized(this) { setButtons(currentButtons and bit.inv()) }
        }
    }

    @Synchronized private fun setButtons(next: Int) {
        currentButtons = next
        send(2, next, 0, 0, 0)
    }

    private fun releaseAllButtons() {
        synchronized(this) {
            currentButtons = 0
            send(2, 0, 0, 0, 0)
        }
    }

    @Synchronized private fun send(type: Int, buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val stream = output ?: return
        val packet = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .put(type.toByte())
            .put(buttons.toByte())
            .putShort(dx.toShort())
            .putShort(dy.toShort())
            .put(wheel.toByte())
            .array()
        try {
            stream.write(packet)
            stream.flush()
        } catch (_: Exception) {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    override fun close() {
        running.set(false)
        releaseAllButtons()
        try { output?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
    }
}
