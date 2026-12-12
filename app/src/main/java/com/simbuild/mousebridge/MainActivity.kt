package com.simbuild.mousebridge

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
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
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2
private const val BUTTON_MIDDLE = 4

private val palettes = arrayOf(
    intArrayOf(0xFF07111F.toInt(), 0xFF35D7FF.toInt()),
    intArrayOf(0xFF111111.toInt(), 0xFFB8F34A.toInt()),
    intArrayOf(0xFF171126.toInt(), 0xFFB99BFF.toInt()),
    intArrayOf(0xFF10201C.toInt(), 0xFF6DE7B0.toInt())
)

class MainActivity : Activity() {
    private lateinit var bridge: MouseBridgeConnection

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = palettes[0][0]
        window.navigationBarColor = palettes[0][0]
        bridge = MouseBridgeConnection()
        bridge.start()
        setContentView(TouchSurface(this, bridge) { color ->
            window.statusBarColor = color
            window.navigationBarColor = color
        })
    }

    override fun onDestroy() {
        if (::bridge.isInitialized) bridge.close()
        super.onDestroy()
    }
}

private class TouchSurface(
    context: android.content.Context,
    private val bridge: MouseBridgeConnection,
    private val onThemeChanged: (Int) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var theme = 0
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longTriggered = false
    private var themeDotTouched = false
    private var multiTouch = false
    private var previousCentroidY: Float? = null
    private var wheelRemainder = 0f
    private var longPressTask: Runnable? = null

    init {
        isFocusable = true
        setBackgroundColor(palettes[theme][0])
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val colors = palettes[theme]
        canvas.drawColor(colors[0])
        paint.color = colors[1]
        paint.alpha = 34
        val radius = 22f * density
        val dot = RectF(width - 58f * density, 18f * density, width - 14f * density, 62f * density)
        canvas.drawOval(dot, paint)
        paint.alpha = 255
        canvas.drawCircle(width - 36f * density, 40f * density, radius * 0.22f, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                moved = false
                longTriggered = false
                multiTouch = false
                previousCentroidY = null
                wheelRemainder = 0f
                themeDotTouched = event.x >= width - 76f * density && event.y <= 78f * density
                if (!themeDotTouched) {
                    val task = Runnable {
                        if (!moved && !multiTouch) {
                            longTriggered = true
                            bridge.click(BUTTON_RIGHT)
                        }
                    }
                    longPressTask = task
                    handler.postDelayed(task, ViewConfiguration.getLongPressTimeout().toLong())
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPressTask()
                multiTouch = true
                moved = true
                previousCentroidY = centroidY(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2 || multiTouch) {
                    cancelLongPressTask()
                    multiTouch = true
                    val current = centroidY(event)
                    val previous = previousCentroidY
                    if (previous != null) {
                        wheelRemainder += (previous - current) / (36f * density)
                        val steps = wheelRemainder.toInt()
                        if (steps != 0) {
                            bridge.wheel(steps.coerceIn(-8, 8))
                            wheelRemainder -= steps
                        }
                    }
                    previousCentroidY = current
                    return true
                }
                val dx = event.x - lastX
                val dy = event.y - lastY
                if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                    moved = true
                    cancelLongPressTask()
                    if (!themeDotTouched) bridge.move(dx.roundToInt(), dy.roundToInt())
                }
                lastX = event.x
                lastY = event.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                previousCentroidY = null
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTask()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (themeDotTouched && !moved) {
                        theme = (theme + 1) % palettes.size
                        setBackgroundColor(palettes[theme][0])
                        onThemeChanged(palettes[theme][0])
                        invalidate()
                    } else if (!moved && !multiTouch && !longTriggered) {
                        bridge.click(BUTTON_LEFT)
                    }
                }
                themeDotTouched = false
                multiTouch = false
                previousCentroidY = null
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun centroidY(event: MotionEvent): Float {
        var total = 0f
        for (i in 0 until event.pointerCount) total += event.getY(i)
        return total / event.pointerCount
    }

    private fun cancelLongPressTask() {
        longPressTask?.let(handler::removeCallbacks)
        longPressTask = null
    }
}

/** Shared fixed-size packet protocol: 7 bytes per event. */
private class MouseBridgeConnection : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var output: BufferedOutputStream? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var currentButtons = 0

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "Mouse-Discovery", isDaemon = true) {
            while (running.get()) {
                try {
                    val host = discoverHost()
                    if (host == null) {
                        Thread.sleep(1000)
                        continue
                    }
                    val client = Socket()
                    client.tcpNoDelay = true
                    client.soTimeout = 1500
                    client.connect(java.net.InetSocketAddress(host, 5000), 1800)
                    socket = client
                    output = BufferedOutputStream(client.getOutputStream())
                    currentButtons = 0
                    while (running.get() && !client.isClosed) {
                        try {
                            if (client.getInputStream().read() == -1) break
                        } catch (_: java.net.SocketTimeoutException) {
                            // The receiver sends no response data; timeout is expected.
                        }
                    }
                } catch (_: Exception) {
                    // Retry after Wi-Fi changes or PC sleep.
                } finally {
                    releaseAllButtons()
                    try { output?.close() } catch (_: Exception) {}
                    try { socket?.close() } catch (_: Exception) {}
                    output = null
                    socket = null
                }
                if (running.get()) Thread.sleep(800)
            }
        }
    }

    private fun discoverHost(): InetAddress? {
        val message = "MOUSEBRIDGE_DISCOVER".toByteArray(Charsets.US_ASCII)
        DatagramSocket().use { udp ->
            udp.broadcast = true
            udp.soTimeout = 1000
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
            return try {
                InetAddress.getByName(text.removePrefix("MOUSEBRIDGE_HERE:").removeSuffix(":5000"))
            } catch (_: Exception) {
                null
            }
        }
    }

    @Synchronized fun move(dx: Int, dy: Int) {
        send(1, 0, dx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()), dy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()), 0)
    }

    @Synchronized fun wheel(steps: Int) = send(3, 0, 0, 0, steps.coerceIn(-127, 127))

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
            .put(type.toByte()).put(buttons.toByte())
            .putShort(dx.toShort()).putShort(dy.toShort()).put(wheel.toByte()).array()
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
