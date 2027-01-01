package com.simbuild.mousebridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.Build
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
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
import java.security.SecureRandom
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
private const val PKT_AUTH = 7
private const val PKT_HELLO = 8
private const val AUTH_OK = 'K'.code
private const val NAME_REPLY = 'N'.code
private const val PKT_CLIP = 9
private const val PKT_CLIP_END = 10
private const val WIFI_VERSION = 3
private const val PAIR_VERSION = 5
private const val PAIRED = 'P'.code
private const val PAIR_YES = 'Y'.code
private const val PAIR_LOCKED = 'L'.code
private const val PAIR_ANSWER_TIMEOUT_MS = 5000
internal const val MAX_CLIPBOARD = 20_000
private const val MAX_QUEUED_EVENTS = 2048

private const val DISCOVER_REQ = "MOUSEBRIDGE_DISCOVER"
private const val DISCOVER_PREFIX = "MOUSEBRIDGE_HERE:"
private const val DISCOVER_PORT_FIELD = "5000"
private const val CLICK_HOLD_MS = 45L
private const val KEEPALIVE_INTERVAL_MS = 3000L

private val BT_SERVICE: UUID = UUID.fromString("6b1f8c2a-4d3e-4a57-9c1b-7e2a5d90b4f1")

internal enum class LinkMode(val label: String) { USB("USB"), WIFI("Wi-Fi"), BLUETOOTH("BT") }

internal data class LinkConfig(
    val mode: LinkMode = LinkMode.USB,
    val host: String = "",
    val btAddress: String = "",
    val pcName: String = ""
)

/** A PC that answered Wi-Fi or USB discovery. */
internal data class Pc(val name: String, val address: String)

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
    private val onPcName: (String) -> Unit,
    private val onProblem: (String) -> Unit,
    private val onNotice: (String) -> Unit,
    /** Blocks until the code on the PC's screen is typed; null means cancelled. */
    private val askCode: (pc: String, note: String) -> String?
) : Closeable, KeySink {
    @Volatile private var codeNote = ""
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
    private val pairs = PairStore(context)

    private var connectionThread: Thread? = null
    private var senderThread: Thread? = null

    private data class ScheduledEvent(
        val type: Int,
        val buttons: Int,
        val dueAtMs: Long,
        val dx: Int = 0,
        val dy: Int = 0,
        val bulk: ByteArray? = null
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

    /** Puts [text] on the PC clipboard. Returns false if not connected. */
    fun sendClipboard(text: String): Boolean {
        if (!connected) return false
        val cut = text.take(MAX_CLIPBOARD).replace("\r\n", "\n")
        val packets = ByteArray((cut.length + 1) * PACKET_SIZE)
        val one = ByteArray(PACKET_SIZE)
        for (i in cut.indices) {
            encodePacket(one, PKT_CLIP, 0, cut[i].code.toShort().toInt(), 0, 0)
            one.copyInto(packets, i * PACKET_SIZE)
        }
        packets[cut.length * PACKET_SIZE] = PKT_CLIP_END.toByte()
        synchronized(sendLock) {
            pendingEvents.addLast(ScheduledEvent(PKT_CLIP, 0, System.currentTimeMillis(), bulk = packets))
            sendLock.notifyAll()
        }
        return true
    }

    fun setButton(button: Int, pressed: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(sendLock) {
            heldButtons = if (pressed) heldButtons or button else heldButtons and button.inv()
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
        codeNote = ""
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
                queueKeyboard(PKT_HELLO, 0, 0) // ask the PC for its name

                // Stay parked until the PC closes the link or a write error closes it.
                while (running.get() && !link.closed) {
                    try {
                        val reply = link.input.read()
                        if (reply == -1) break
                        if (reply == NAME_REPLY) readName(link.input)?.let(onPcName)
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

    private fun readName(input: InputStream): String? {
        val length = input.read()
        if (length <= 0) return null
        val bytes = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(bytes, got, length - got)
            if (n < 0) return null
            got += n
        }
        return String(bytes, Charsets.UTF_8)
    }

    /** PCs on this Wi-Fi network that have Wi-Fi allowed. Blocks for about a second. */
    fun findPcs(): List<Pc> = discover(usbOnly = false)

    private fun open(target: LinkConfig): Link? = when (target.mode) {
        LinkMode.USB -> openUsb(target)
        LinkMode.WIFI -> openWifi(target)
        LinkMode.BLUETOOTH -> openBluetooth(target)
    }

    private fun openUsb(target: LinkConfig): Link? {
        openSecure(target, InetAddress.getByName("127.0.0.1"), "usb", 250)?.let { return it }
        if (rejected == target) return null
        val pc = discover(usbOnly = true).firstOrNull() ?: return null
        return openSecure(target, InetAddress.getByName(pc.address), pc.name, 1000)
    }

    private fun openWifi(target: LinkConfig): Link? {
        var name = target.pcName
        val host = if (target.host.isNotBlank()) {
            InetAddress.getByName(target.host)
        } else {
            val found = discover(usbOnly = false)
            val pc = found.firstOrNull { it.name == target.pcName }
                ?: found.firstOrNull().takeIf { target.pcName.isBlank() }
                ?: return null
            name = pc.name
            InetAddress.getByName(pc.address)
        }
        return openSecure(target, host, name.ifBlank { target.host }, 1500)
    }

    /** Logs in with the secret shared with this PC, pairing first if there is none. */
    private fun openSecure(target: LinkConfig, host: InetAddress, id: String, connectTimeoutMs: Int): Link? {
        val secret = pairs.secret(id) ?: return pair(target, host, id, connectTimeoutMs)
        val s = Socket()
        connecting = s
        return try {
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(host, TCP_PORT), connectTimeoutMs)
            s.soTimeout = 3000
            val client = ByteArray(16).also { SecureRandom().nextBytes(it) }
            s.getOutputStream().write(header(WIFI_VERSION) + pairs.deviceId() + client)
            val data = DataInputStream(s.getInputStream())
            if (data.readByte().toInt() != PAIRED) {
                // The PC no longer knows this phone.
                closeQuietly(s)
                return pair(target, host, id, connectTimeoutMs)
            }
            val server = ByteArray(16)
            data.readFully(server)
            val secure = SecureChannel(s.getInputStream(), s.getOutputStream(), secret, client, server)
            secure.output.write(ByteArray(PACKET_SIZE)) // proves we hold the secret
            if (secure.input.read() != AUTH_OK) throw EOFException()
            s.soTimeout = 0 // a timeout in the middle of a frame would corrupt the stream
            Link(secure.input, secure.output, s)
        } catch (_: EOFException) {
            // Over USB, adb accepts the connection even when the receiver is not running: keep trying.
            if (target.mode == LinkMode.WIFI) {
                rejected = target
                onProblem("PC refused the connection. Update Bridge on the PC (run install.bat again).")
            }
            closeQuietly(s)
            null
        } catch (_: Exception) {
            closeQuietly(s)
            null
        }
    }

    private fun header(version: Int) = ByteArray(PACKET_SIZE).also {
        it[0] = PKT_AUTH.toByte()
        it[1] = version.toByte()
    }

    /** Pairs using the 4-digit code the PC shows. Returns null; the next attempt logs in. */
    private fun pair(target: LinkConfig, host: InetAddress, id: String, connectTimeoutMs: Int): Link? {
        val s = Socket()
        connecting = s
        var asked = false
        fun refuse(message: String) {
            rejected = target
            onProblem(message)
        }
        try {
            s.connect(InetSocketAddress(host, TCP_PORT), connectTimeoutMs)
            val pairing = PhonePairing()
            val name = Build.MODEL.take(30).toByteArray(Charsets.UTF_8)
            s.getOutputStream().write(
                header(PAIR_VERSION) + pairs.deviceId() + pairing.public + byteArrayOf(name.size.toByte()) + name
            )
            val data = DataInputStream(s.getInputStream())
            s.soTimeout = PAIR_ANSWER_TIMEOUT_MS
            android.util.Log.i("DBG", "tx sent pair")
            when (data.readByte().toInt()) {
                PAIR_YES -> {}
                PAIR_LOCKED -> {
                    codeNote = ""
                    refuse("Too many wrong codes. Wait a minute, then choose the PC again.")
                    return null
                }
                else -> {
                    refuse("Open Bridge on the other device so it shows the code, then choose it again.")
                    return null
                }
            }
            val pc = ByteArray(PUBLIC_LENGTH)
            data.readFully(pc)
            asked = true
            val code = askCode(if (id == "usb" || id == "127.0.0.1") "your PC" else id, codeNote)
            if (code == null) {
                rejected = target
                return null
            }
            val secret = pairing.secret(pc, pairs.deviceId())
            s.getOutputStream().write(codeProof(secret, code))
            if (data.readByte().toInt() == AUTH_OK) {
                pairs.save(id, secret)
                codeNote = ""
                onNotice("Paired.")
            } else {
                codeNote = "Wrong code, try again"
            }
            nudge()
        } catch (e: EOFException) {
            android.util.Log.i("DBG", "tx $e asked=$asked")
            if (asked) refuse("The code expired. Choose the PC again.")
            else if (target.mode == LinkMode.WIFI) refuse("Update Bridge on the other device.")
        } catch (e: Exception) {
            android.util.Log.i("DBG", "tx $e ${e.stackTrace.take(4).joinToString()}")
            if (asked && config == target) refuse("The code expired. Choose the PC again.")
        } finally {
            closeQuietly(s)
        }
        return null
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

    private fun discover(usbOnly: Boolean): List<Pc> {
        val broadcasts = broadcastAddresses(usbOnly)
        if (broadcasts.isEmpty()) return emptyList()
        val payload = DISCOVER_REQ.toByteArray(Charsets.US_ASCII)
        val found = LinkedHashMap<String, Pc>()

        try {
            DatagramSocket().use { udp ->
                udp.broadcast = true
                udp.soTimeout = 300
                for (target in broadcasts) {
                    try {
                        udp.send(DatagramPacket(payload, payload.size, target, UDP_PORT))
                    } catch (_: Exception) {
                    }
                }
                // Several PCs may answer, so keep listening for a moment.
                val end = System.currentTimeMillis() + 900
                while (System.currentTimeMillis() < end) {
                    val response = DatagramPacket(ByteArray(256), 256)
                    try {
                        udp.receive(response)
                    } catch (_: SocketTimeoutException) {
                        if (found.isNotEmpty()) break
                        continue
                    }
                    val text = String(response.data, 0, response.length, Charsets.UTF_8).trim()
                    if (!text.startsWith(DISCOVER_PREFIX)) continue
                    val parts = text.removePrefix(DISCOVER_PREFIX).split(":", limit = 3)
                    if (parts.size < 2 || parts[1] != DISCOVER_PORT_FIELD) continue
                    found[parts[0]] = Pc(parts.getOrElse(2) { parts[0] }, parts[0])
                }
            }
        } catch (_: Exception) {
        }
        return found.values.toList()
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
                    val bulk = ev.bulk
                    if (bulk != null) {
                        stream.write(bulk)
                    } else {
                        encodePacket(packet, ev.type, ev.buttons, ev.dx, ev.dy, 0)
                        stream.write(packet)
                    }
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
