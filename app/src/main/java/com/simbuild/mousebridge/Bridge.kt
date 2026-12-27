package com.simbuild.mousebridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

private const val TCP_PORT = 5000
private const val UDP_PORT = 5001
private const val PACKET_SIZE = 7

private const val PKT_PING = 0
private const val PKT_MOVE = 1
private const val PKT_BUTTONS = 2
private const val PKT_WHEEL = 3
private const val PKT_HWHEEL = 4
private const val PKT_KEY = 5
private const val PKT_CHAR = 6
private const val PKT_AUTH = 7
private const val AUTH_OK = 'K'.code
private const val MAX_QUEUED_EVENTS = 2048

private const val BUTTON_LEFT = 1
private const val DISCOVER_REQ = "MOUSEBRIDGE_DISCOVER"
private const val DISCOVER_PREFIX = "MOUSEBRIDGE_HERE:"
private const val DISCOVER_SUFFIX = ":5000"
private const val CLICK_HOLD_MS = 45L
private const val KEEPALIVE_INTERVAL_MS = 3000L

private val BT_SERVICE: UUID = UUID.fromString("6b1f8c2a-4d3e-4a57-9c1b-7e2a5d90b4f1")

internal enum class LinkMode(val label: String) { USB("USB"), WIFI("Wi-Fi"), BLUETOOTH("BT") }

internal data class LinkConfig(
    val mode: LinkMode = LinkMode.USB,
    val host: String = "",
    val pin: String = "",
    val btAddress: String = ""
)

/** One open connection to the PC, whichever radio or cable carries it. */
private class Link(
    val input: InputStream,
    val output: OutputStream,
    private val socket: Closeable
) : Closeable {
    @Volatile var closed = false
        private set

    override fun close() {
        closed = true
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * MouseBridge transport over USB, Wi-Fi or Bluetooth (same 7-byte packets on all).
 * All I/O runs off the UI thread. Move and wheel deltas are coalesced; clicks
 * and keys stay ordered.
 */
internal class MouseBridge(
    private val context: Context,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onProblem: (String) -> Unit
) : Closeable, KeySink {
    private val running = AtomicBoolean(false)
    private val wakeupLock = Object()
    private val sendLock = Object()

    @Volatile private var activeLink: Link? = null
    @Volatile private var connecting: Closeable? = null
    @Volatile private var config = LinkConfig()
    @Volatile private var rejected: LinkConfig? = null
    @Volatile private var connected = false
    @Volatile private var nudgeRequested = false

    private var pendingDx = 0
    private var pendingDy = 0
    private var pendingWheel = 0
    private var pendingHWheel = 0
    private val pendingEvents = ArrayDeque<ScheduledEvent>()
    private var heldButtons = 0

    private var connectionThread: Thread? = null
    private var senderThread: Thread? = null

    private data class ScheduledEvent(
        val type: Int,
        val buttons: Int,
        val dueAtMs: Long,
        val dx: Int = 0,
        val dy: Int = 0
    )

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

    fun horizontalWheel(steps: Int) {
        if (steps == 0) return
        synchronized(sendLock) {
            pendingHWheel = (pendingHWheel + steps).coerceIn(-127, 127)
            sendLock.notifyAll()
        }
    }

    override fun key(vk: Int, modifiers: Int) = queueKeyboard(PKT_KEY, vk, modifiers)

    override fun char(codeUnit: Char) = queueKeyboard(PKT_CHAR, codeUnit.code, 0)

    private fun queueKeyboard(type: Int, code: Int, modifiers: Int) {
        // Never buffer typing while disconnected: it must not replay later into another window.
        if (!connected) return
        synchronized(sendLock) {
            if (pendingEvents.size >= MAX_QUEUED_EVENTS) return
            // toShort() keeps all 16 bits of UTF-16 units above 0x7FFF through encodePacket.
            pendingEvents.addLast(
                ScheduledEvent(type, 0, System.currentTimeMillis(), code.toShort().toInt(), modifiers)
            )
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
        val bit = button
        val now = System.currentTimeMillis()
        synchronized(sendLock) {
            val downMask = heldButtons or bit
            val upMask = heldButtons and bit.inv()
            pendingEvents.addLast(ScheduledEvent(PKT_BUTTONS, downMask, now))
            pendingEvents.addLast(ScheduledEvent(PKT_BUTTONS, upMask, now + CLICK_HOLD_MS))
            sendLock.notifyAll()
        }
    }

    fun configure(next: LinkConfig) {
        config = next
        rejected = null
        closeQuietly(connecting)
        activeLink?.close()
        nudge()
    }

    private fun connectionLoop() {
        while (running.get()) {
            val wanted = config
            var link: Link? = null
            try {
                if (rejected != wanted) link = open(wanted)
                if (link == null || config != wanted) {
                    link?.close()
                    setConnected(false)
                    sleepInterruptible(900)
                    continue
                }
                resetQueueState()
                activeLink = link
                setConnected(true)

                // Stay parked until the PC closes the link or a write error closes it.
                while (running.get() && !link.closed) {
                    try {
                        if (link.input.read() == -1) break
                    } catch (_: SocketTimeoutException) {
                        // The PC sends nothing while idle.
                    }
                }
            } catch (_: Exception) {
                // Cable unplugged, out of range, or receiver stopped.
            } finally {
                setConnected(false)
                activeLink = null
                resetQueueState()
                link?.close()
            }
            if (running.get()) sleepInterruptible(600)
        }
    }

    private fun open(target: LinkConfig): Link? = when (target.mode) {
        LinkMode.USB -> openUsb()
        LinkMode.WIFI -> openWifi(target)
        LinkMode.BLUETOOTH -> openBluetooth(target)
    }

    private fun openUsb(): Link? {
        openTcp(InetAddress.getByName("127.0.0.1"), 250)?.let { return it }
        val host = discover(usbOnly = true) ?: return null
        return openTcp(host, 1000)
    }

    private fun openTcp(host: InetAddress, connectTimeoutMs: Int): Link? {
        val s = Socket()
        connecting = s
        return try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, TCP_PORT), connectTimeoutMs)
            // ADB reverse accepts TCP even when the PC receiver is not running,
            // so send a ping and check for an immediate EOF.
            s.getOutputStream().write(ByteArray(PACKET_SIZE))
            s.soTimeout = 100
            try {
                if (s.getInputStream().read() == -1) {
                    s.close()
                    return null
                }
            } catch (_: SocketTimeoutException) {
                // Good: the receiver stayed open.
            }
            s.soTimeout = 1500
            Link(s.getInputStream(), s.getOutputStream(), s)
        } catch (_: Exception) {
            closeQuietly(s)
            null
        }
    }

    private fun openWifi(target: LinkConfig): Link? {
        if (target.pin.length != 6) return null
        val host = if (target.host.isNotBlank()) {
            InetAddress.getByName(target.host)
        } else {
            discover(usbOnly = false) ?: return null
        }
        val s = Socket()
        connecting = s
        return try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, TCP_PORT), 1500)
            val auth = ByteArray(PACKET_SIZE)
            auth[0] = PKT_AUTH.toByte()
            for (i in 0 until 6) auth[i + 1] = target.pin[i].code.toByte()
            s.getOutputStream().write(auth)
            s.soTimeout = 3000
            if (s.getInputStream().read() != AUTH_OK) {
                // Stop retrying, or repeated wrong PINs would lock Wi-Fi on the PC.
                rejected = target
                onProblem("PC refused the connection. Check the PIN and that Wi-Fi is allowed (tray icon).")
                s.close()
                return null
            }
            s.soTimeout = 1500
            Link(s.getInputStream(), s.getOutputStream(), s)
        } catch (_: Exception) {
            closeQuietly(s)
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openBluetooth(target: LinkConfig): Link? {
        if (target.btAddress.isBlank()) return null
        return try {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return null
            if (!adapter.isEnabled) return null
            val socket = adapter.getRemoteDevice(target.btAddress)
                .createRfcommSocketToServiceRecord(BT_SERVICE)
            connecting = socket
            try {
                socket.connect()
                Link(socket.inputStream, socket.outputStream, socket)
            } catch (_: Exception) {
                closeQuietly(socket)
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun closeQuietly(target: Closeable?) {
        try {
            target?.close()
        } catch (_: Exception) {
        }
    }

    private fun discover(usbOnly: Boolean): InetAddress? {
        val broadcasts = broadcastAddresses(usbOnly)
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

    private fun broadcastAddresses(usbOnly: Boolean): List<InetAddress> {
        val result = ArrayList<InetAddress>(2)
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val isWifi = name.startsWith("wlan") ||
                    name.startsWith("swlan") ||
                    name.startsWith("ap")
                val isUsb = name.startsWith("rndis") ||
                    name.startsWith("usb") ||
                    name.startsWith("ncm") ||
                    name.startsWith("ecm") ||
                    name.startsWith("cdc")
                if (if (usbOnly) !isUsb else !isWifi) continue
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
        var currentLink: Link? = null
        var out: BufferedOutputStream? = null
        var lastSendAt = 0L

        while (running.get()) {
            val link = activeLink
            if (link !== currentLink) {
                currentLink = link
                out = link?.let { BufferedOutputStream(it.output, 256) }
                lastSendAt = System.currentTimeMillis()
            }

            var dx = 0
            var dy = 0
            var wheel = 0
            var hWheel = 0
            var btnEvent: ScheduledEvent? = null
            var sendPing = false

            synchronized(sendLock) {
                while (running.get()) {
                    val now = System.currentTimeMillis()
                    if (activeLink == null || out == null) {
                        sendLock.wait(200)
                        break
                    }
                    val nextDue = pendingEvents.peekFirst()?.dueAtMs
                    if (nextDue != null && nextDue <= now) {
                        btnEvent = pendingEvents.removeFirst()
                        break
                    }
                    if (pendingDx != 0 || pendingDy != 0 || pendingWheel != 0 || pendingHWheel != 0) {
                        dx = pendingDx
                        dy = pendingDy
                        wheel = pendingWheel
                        hWheel = pendingHWheel
                        pendingHWheel = 0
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
            val live = currentLink ?: continue
            if (live.closed || !connected) continue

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
                if (hWheel != 0) {
                    encodePacket(packet, PKT_HWHEEL, 0, 0, 0, hWheel)
                    stream.write(packet)
                    wrote = true
                }
                val ev = btnEvent
                if (ev != null) {
                    encodePacket(packet, ev.type, ev.buttons, ev.dx, ev.dy, 0)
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
                live.close()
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
            pendingHWheel = 0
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
        closeQuietly(connecting)
        activeLink?.close()
        activeLink = null
    }
}
