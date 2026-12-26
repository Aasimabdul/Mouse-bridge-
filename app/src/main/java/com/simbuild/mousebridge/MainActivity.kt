package com.simbuild.mousebridge

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsetsController
import android.view.WindowManager
import java.io.BufferedOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot

private const val TCP_PORT = 5000
private const val UDP_PORT = 5001
private const val PACKET_SIZE = 7

private const val PKT_PING = 0
private const val PKT_MOVE = 1
private const val PKT_BUTTONS = 2
private const val PKT_WHEEL = 3

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2

private const val DISCOVER_REQ = "MOUSEBRIDGE_DISCOVER"
private const val DISCOVER_PREFIX = "MOUSEBRIDGE_HERE:"
private const val DISCOVER_SUFFIX = ":5000"
private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

private const val CLICK_HOLD_MS = 45L
private const val DOUBLE_TAP_WINDOW_MS = 260L
private const val KEEPALIVE_INTERVAL_MS = 3000L
private const val POINTER_GAIN = 1.35f

private val palettes = arrayOf(
    intArrayOf(0xFF07111F.toInt(), 0xFF35D7FF.toInt()),
    intArrayOf(0xFF111111.toInt(), 0xFFB8F34A.toInt()),
    intArrayOf(0xFF171126.toInt(), 0xFFB99BFF.toInt()),
    intArrayOf(0xFF10201C.toInt(), 0xFF6DE7B0.toInt())
)

class MainActivity : Activity() {
    private lateinit var bridge: UsbMouseBridge
    private lateinit var surface: TouchSurface

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_STATE && ::bridge.isInitialized) {
                bridge.nudge()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            bridge = UsbMouseBridge(onConnectionChanged = { connected ->
                runOnUiThread {
                    if (::surface.isInitialized) surface.setConnected(connected)
                }
            })
            surface = TouchSurface(this, bridge) { color -> applySystemBarColor(color) }
            setContentView(surface)
            surface.post { applySystemBarColor(palettes[0][0]) }

            try {
                val filter = IntentFilter(ACTION_USB_STATE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(usbReceiver, filter)
                }
                receiverRegistered = true
            } catch (_: Throwable) {
                // Reconnect loop continues polling even if the ROM blocks dynamic USB_STATE registration.
            }
            bridge.start()
        } catch (t: Throwable) {
            val tv = android.widget.TextView(this).apply {
                text = "Startup error:\n${t.javaClass.simpleName}: ${t.message}"
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0xFF111111.toInt())
                setPadding(48, 96, 48, 48)
            }
            setContentView(tv)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::bridge.isInitialized) bridge.nudge()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        if (::bridge.isInitialized) bridge.close()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarColor(color: Int) {
        try {
            window.statusBarColor = color
            window.navigationBarColor = color
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && window.peekDecorView() != null) {
                window.insetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        } catch (_: Throwable) {
        }
    }
}

private class TouchSurface(
    context: Context,
    private val bridge: UsbMouseBridge,
    private val onThemeChanged: (Int) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var theme = 0
    private var connected = false

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longTriggered = false
    private var themeDotTouched = false
    private var multiTouch = false
    private var twoFingerMoved = false
    private var draggingLeft = false
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var previousCentroidY: Float? = null
    private var moveRemainderX = 0f
    private var moveRemainderY = 0f
    private var wheelRemainder = 0f
    private var longPressTask: Runnable? = null

    init {
        isFocusable = true
        setBackgroundColor(palettes[theme][0])
    }

    fun setConnected(isConnected: Boolean) {
        if (connected != isConnected) {
            connected = isConnected
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val colors = palettes[theme]
        canvas.drawColor(colors[0])

        val cx = width - 36f * density
        val cy = 40f * density
        val outerR = 19f * density
        val innerR = 5.2f * density

        if (connected) {
            paint.style = Paint.Style.FILL
            paint.color = colors[1]
            paint.alpha = 42
            canvas.drawCircle(cx, cy, outerR, paint)
            paint.alpha = 255
            canvas.drawCircle(cx, cy, innerR, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f * density
            paint.color = colors[1]
            paint.alpha = 115
            canvas.drawCircle(cx, cy, innerR + 1.5f * density, paint)
            paint.style = Paint.Style.FILL
            paint.alpha = 18
            canvas.drawCircle(cx, cy, outerR, paint)
        }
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
                twoFingerMoved = false
                draggingLeft = false
                previousCentroidY = null
                moveRemainderX = 0f
                moveRemainderY = 0f
                wheelRemainder = 0f

                themeDotTouched = event.x >= width - 76f * density && event.y <= 78f * density
                if (!themeDotTouched) {
                    val now = event.eventTime
                    val isQuickSecondTap =
                        (now - lastTapUpTime) <= DOUBLE_TAP_WINDOW_MS &&
                            hypot((event.x - lastTapX).toDouble(), (event.y - lastTapY).toDouble()) <= touchSlop * 4.5f

                    if (isQuickSecondTap) {
                        draggingLeft = true
                        bridge.setLeftButton(true)
                    } else {
                        val task = Runnable {
                            if (!moved && !multiTouch && !draggingLeft) {
                                longTriggered = true
                                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                bridge.click(BUTTON_RIGHT)
                            }
                        }
                        longPressTask = task
                        handler.postDelayed(task, longPressTimeout)
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPressTask()
                if (draggingLeft) {
                    draggingLeft = false
                    bridge.setLeftButton(false)
                }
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
                        val deltaY = previous - current
                        if (abs(deltaY) > touchSlop * 0.2f) {
                            twoFingerMoved = true
                        }
                        wheelRemainder += deltaY / (30f * density)
                        val steps = wheelRemainder.toInt()
                        if (steps != 0) {
                            bridge.wheel(steps.coerceIn(-12, 12))
                            wheelRemainder -= steps
                        }
                    }
                    previousCentroidY = current
                    return true
                }

                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y

                if (!moved && hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                    moved = true
                    cancelLongPressTask()
                }
                if (moved && !themeDotTouched && !longTriggered) {
                    moveRemainderX += dx * POINTER_GAIN
                    moveRemainderY += dy * POINTER_GAIN
                    val sendX = moveRemainderX.toInt()
                    val sendY = moveRemainderY.toInt()
                    if (sendX != 0 || sendY != 0) {
                        moveRemainderX -= sendX
                        moveRemainderY -= sendY
                        bridge.move(sendX, sendY)
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                previousCentroidY = null
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTask()
                if (draggingLeft) {
                    draggingLeft = false
                    bridge.setLeftButton(false)
                    lastTapUpTime = 0L
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (themeDotTouched && !moved) {
                        theme = (theme + 1) % palettes.size
                        setBackgroundColor(palettes[theme][0])
                        onThemeChanged(palettes[theme][0])
                        invalidate()
                    } else if (multiTouch && !twoFingerMoved && !themeDotTouched) {
                        bridge.click(BUTTON_RIGHT)
                        lastTapUpTime = 0L
                    } else if (!moved && !multiTouch && !longTriggered && !themeDotTouched) {
                        bridge.click(BUTTON_LEFT)
                        lastTapUpTime = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                    }
                }
                themeDotTouched = false
                multiTouch = false
                twoFingerMoved = false
                previousCentroidY = null
                moveRemainderX = 0f
                moveRemainderY = 0f
                wheelRemainder = 0f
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

/**
 * USB-only MouseBridge transport (v1 7-byte packet protocol).
 *
 * Connection order:
 *   1. Loopback 127.0.0.1:5000 (ADB reverse over USB cable; zero Wi-Fi/firewall needed).
 *   2. Directed subnet broadcast on USB tethering interfaces (rndis/usb/ncm/ecm/cdc).
 *
 * All socket I/O runs strictly off the Android UI thread. Rapid move/wheel deltas
 * are coalesced for low latency while button transitions remain ordered.
 */
private class UsbMouseBridge(
    private val onConnectionChanged: (Boolean) -> Unit
) : Closeable {
    private val running = AtomicBoolean(false)
    private val wakeupLock = Object()
    private val sendLock = Object()

    @Volatile private var activeSocket: Socket? = null
    @Volatile private var connected = false
    @Volatile private var nudgeRequested = false

    private var pendingDx = 0
    private var pendingDy = 0
    private var pendingWheel = 0
    private val pendingEvents = ArrayDeque<ScheduledEvent>()
    private var heldButtons = 0

    private var connectionThread: Thread? = null
    private var senderThread: Thread? = null

    private data class ScheduledEvent(val type: Int, val buttons: Int, val dueAtMs: Long)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connectionThread = Thread(::connectionLoop, "Mouse-USB-Connect").apply {
            isDaemon = true
            start()
        }
        senderThread = Thread(::senderLoop, "Mouse-USB-Sender").apply {
            isDaemon = true
            start()
        }
    }

    fun nudge() {
        synchronized(wakeupLock) {
            nudgeRequested = true
            wakeupLock.notifyAll()
        }
    }

    fun move(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        synchronized(sendLock) {
            pendingDx = (pendingDx + dx).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pendingDy = (pendingDy + dy).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            sendLock.notifyAll()
        }
    }

    fun wheel(steps: Int) {
        if (steps == 0) return
        synchronized(sendLock) {
            pendingWheel = (pendingWheel + steps).coerceIn(-127, 127)
            sendLock.notifyAll()
        }
    }

    fun setLeftButton(pressed: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(sendLock) {
            heldButtons = if (pressed) heldButtons or BUTTON_LEFT else heldButtons and BUTTON_LEFT.inv()
            pendingEvents.addLast(ScheduledEvent(PKT_BUTTONS, heldButtons, now))
            sendLock.notifyAll()
        }
    }

    fun click(button: Int) {
        val bit = if (button == BUTTON_RIGHT) BUTTON_RIGHT else BUTTON_LEFT
        val now = System.currentTimeMillis()
        synchronized(sendLock) {
            val downMask = heldButtons or bit
            val upMask = heldButtons and bit.inv()
            pendingEvents.addLast(ScheduledEvent(PKT_BUTTONS, downMask, now))
            pendingEvents.addLast(ScheduledEvent(PKT_BUTTONS, upMask, now + CLICK_HOLD_MS))
            sendLock.notifyAll()
        }
    }

    private fun connectionLoop() {
        while (running.get()) {
            var client: Socket? = null
            try {
                client = tryConnectAdbLoopback() ?: tryConnectUsbTethering()
                if (client == null) {
                    setConnected(false)
                    sleepInterruptible(900)
                    continue
                }

                activeSocket = client
                resetQueueState()
                setConnected(true)

                // Stay parked until the PC closes the socket or a write error closes it.
                client.soTimeout = 1500
                val input = client.getInputStream()
                while (running.get() && !client.isClosed) {
                    try {
                        if (input.read() == -1) break
                    } catch (_: SocketTimeoutException) {
                        // Receiver sends no payload; timeout is expected while idle.
                    }
                }
            } catch (_: Exception) {
                // Cable unplugged, receiver stopped, or USB mode changed.
            } finally {
                setConnected(false)
                activeSocket = null
                resetQueueState()
                try {
                    client?.close()
                } catch (_: Exception) {
                }
            }
            if (running.get()) {
                sleepInterruptible(600)
            }
        }
    }

    private fun tryConnectAdbLoopback(): Socket? {
        return tryConnectAndProbe(InetAddress.getByName("127.0.0.1"), 250)
    }

    private fun tryConnectUsbTethering(): Socket? {
        val host = discoverUsbTetherHost() ?: return null
        return tryConnectAndProbe(host, 1000)
    }

    private fun tryConnectAndProbe(host: InetAddress, connectTimeoutMs: Int): Socket? {
        val s = Socket()
        return try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, TCP_PORT), connectTimeoutMs)
            // Send a harmless 7-byte ping and check quickly for immediate EOF
            // (ADB reverse accepts TCP locally even when the PC receiver isn't running).
            val ping = ByteArray(PACKET_SIZE)
            val out = s.getOutputStream()
            out.write(ping)
            out.flush()
            s.soTimeout = 100
            try {
                if (s.getInputStream().read() == -1) {
                    s.close()
                    return null
                }
            } catch (_: SocketTimeoutException) {
                // Good: receiver stayed open and ignored the ping packet.
            }
            s
        } catch (_: Exception) {
            try {
                s.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    private fun discoverUsbTetherHost(): InetAddress? {
        val broadcasts = usbBroadcastAddresses()
        if (broadcasts.isEmpty()) return null
        val payload = DISCOVER_REQ.toByteArray(Charsets.US_ASCII)

        return try {
            DatagramSocket().use { udp ->
                udp.broadcast = true
                udp.soTimeout = 500
                for (target in broadcasts) {
                    try {
                        udp.send(DatagramPacket(payload, payload.size, target, UDP_PORT))
                    } catch (_: Exception) {
                    }
                }
                val buf = ByteArray(128)
                val resp = DatagramPacket(buf, buf.size)
                try {
                    udp.receive(resp)
                } catch (_: SocketTimeoutException) {
                    return null
                }
                val text = String(resp.data, resp.offset, resp.length, Charsets.US_ASCII).trim()
                if (!text.startsWith(DISCOVER_PREFIX) || !text.endsWith(DISCOVER_SUFFIX)) {
                    return null
                }
                val ipText = text.removePrefix(DISCOVER_PREFIX).removeSuffix(DISCOVER_SUFFIX)
                InetAddress.getByName(ipText)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun usbBroadcastAddresses(): List<InetAddress> {
        val result = ArrayList<InetAddress>(2)
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val isUsb = name.startsWith("rndis") ||
                    name.startsWith("usb") ||
                    name.startsWith("ncm") ||
                    name.startsWith("ecm") ||
                    name.startsWith("cdc")
                if (!isUsb) continue
                for (addr in iface.interfaceAddresses) {
                    val inet = addr.address
                    if (inet is Inet4Address) {
                        val bcast = addr.broadcast ?: computeBroadcast(inet, addr.networkPrefixLength.toInt())
                        if (bcast != null) result.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun computeBroadcast(ip: Inet4Address, prefixLen: Int): InetAddress? {
        if (prefixLen !in 1..30) return null
        val bytes = ip.address
        val ipInt = ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
        val mask = (-1) shl (32 - prefixLen)
        val bcastInt = ipInt or mask.inv()
        val out = byteArrayOf(
            ((bcastInt ushr 24) and 0xFF).toByte(),
            ((bcastInt ushr 16) and 0xFF).toByte(),
            ((bcastInt ushr 8) and 0xFF).toByte(),
            (bcastInt and 0xFF).toByte()
        )
        return try {
            InetAddress.getByAddress(out)
        } catch (_: Exception) {
            null
        }
    }

    private fun senderLoop() {
        val packet = ByteArray(PACKET_SIZE)
        var currentSocket: Socket? = null
        var out: BufferedOutputStream? = null
        var lastSendAt = 0L

        while (running.get()) {
            val sock = activeSocket
            if (sock !== currentSocket) {
                currentSocket = sock
                out = try {
                    sock?.let { BufferedOutputStream(it.getOutputStream(), 256) }
                } catch (_: Exception) {
                    null
                }
                lastSendAt = System.currentTimeMillis()
            }

            var dx = 0
            var dy = 0
            var wheel = 0
            var btnEvent: ScheduledEvent? = null
            var sendPing = false

            synchronized(sendLock) {
                while (running.get()) {
                    val now = System.currentTimeMillis()
                    if (activeSocket == null || out == null) {
                        sendLock.wait(200)
                        break
                    }
                    val nextDue = pendingEvents.peekFirst()?.dueAtMs
                    if (nextDue != null && nextDue <= now) {
                        btnEvent = pendingEvents.removeFirst()
                        break
                    }
                    if (pendingDx != 0 || pendingDy != 0 || pendingWheel != 0) {
                        dx = pendingDx
                        dy = pendingDy
                        wheel = pendingWheel
                        pendingDx = 0
                        pendingDy = 0
                        pendingWheel = 0
                        break
                    }
                    if (now - lastSendAt >= KEEPALIVE_INTERVAL_MS) {
                        sendPing = true
                        break
                    }
                    val waitMs = if (nextDue != null) {
                        (nextDue - now).coerceIn(1L, 100L)
                    } else {
                        (KEEPALIVE_INTERVAL_MS - (now - lastSendAt)).coerceIn(20L, 500L)
                    }
                    sendLock.wait(waitMs)
                }
            }

            val stream = out ?: continue
            val liveSock = currentSocket ?: continue
            if (liveSock.isClosed || !connected) continue

            try {
                var wrote = false
                if (dx != 0 || dy != 0) {
                    encodePacket(packet, PKT_MOVE, 0, dx, dy, 0)
                    stream.write(packet)
                    wrote = true
                }
                if (wheel != 0) {
                    encodePacket(packet, PKT_WHEEL, 0, 0, 0, wheel)
                    stream.write(packet)
                    wrote = true
                }
                val ev = btnEvent
                if (ev != null) {
                    encodePacket(packet, ev.type, ev.buttons, 0, 0, 0)
                    stream.write(packet)
                    wrote = true
                }
                if (sendPing && !wrote) {
                    encodePacket(packet, PKT_PING, 0, 0, 0, 0)
                    stream.write(packet)
                    wrote = true
                }
                if (wrote) {
                    stream.flush()
                    lastSendAt = System.currentTimeMillis()
                }
            } catch (_: Exception) {
                try {
                    liveSock.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun encodePacket(out: ByteArray, type: Int, buttons: Int, dx: Int, dy: Int, wheel: Int) {
        val sx = dx.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val sy = dy.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val sw = wheel.coerceIn(-127, 127)
        out[0] = type.toByte()
        out[1] = buttons.toByte()
        out[2] = (sx and 0xFF).toByte()
        out[3] = ((sx ushr 8) and 0xFF).toByte()
        out[4] = (sy and 0xFF).toByte()
        out[5] = ((sy ushr 8) and 0xFF).toByte()
        out[6] = sw.toByte()
    }

    private fun resetQueueState() {
        synchronized(sendLock) {
            pendingDx = 0
            pendingDy = 0
            pendingWheel = 0
            pendingEvents.clear()
            heldButtons = 0
            sendLock.notifyAll()
        }
    }

    private fun setConnected(value: Boolean) {
        if (connected != value) {
            connected = value
            onConnectionChanged(value)
        }
        synchronized(sendLock) { sendLock.notifyAll() }
    }

    private fun sleepInterruptible(ms: Long) {
        synchronized(wakeupLock) {
            if (nudgeRequested) {
                nudgeRequested = false
                return
            }
            try {
                wakeupLock.wait(ms)
            } catch (_: InterruptedException) {
            }
            nudgeRequested = false
        }
    }

    override fun close() {
        running.set(false)
        setConnected(false)
        resetQueueState()
        nudge()
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }
        activeSocket = null
    }
}
