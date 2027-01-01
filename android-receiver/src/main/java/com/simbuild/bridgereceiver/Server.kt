package com.simbuild.bridgereceiver

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import com.simbuild.mousebridge.PUBLIC_LENGTH
import com.simbuild.mousebridge.PairStore
import com.simbuild.mousebridge.PhonePairing
import com.simbuild.mousebridge.SecureChannel
import java.io.Closeable
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

private const val TCP_PORT = 5000
private const val UDP_PORT = 5001
private const val PACKET_SIZE = 7
private const val HANDSHAKE_TIMEOUT_MS = 10_000
private const val CODE_TIMEOUT_MS = 90_000
private const val IDLE_TIMEOUT_MS = 15_000 // the phone pings every 3 s
private const val MAX_CONNECTIONS = 4
private const val MAX_CLIPBOARD = 20_000

/** The receiver side of PROTOCOL.md, over the local network. */
internal class Server(
    private val context: Context,
    private val input: InputInjector
) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val pairs = PairStore(context)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(MAX_CONNECTIONS)
    private val asking = Semaphore(1)
    @Volatile private var closed = false
    @Volatile private var tcp: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null
    private var multicast: WifiManager.MulticastLock? = null

    private val name: String
        get() = (Settings.Global.getString(context.contentResolver, "device_name") ?: Build.MODEL).take(30)

    fun start() {
        multicast = (context.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("bridge")?.apply { acquire() }
        thread(isDaemon = true, name = "bridge-tcp") { listen() }
        thread(isDaemon = true, name = "bridge-udp") { discovery() }
    }

    private fun listen() {
        while (!closed) {
            try {
                ServerSocket().use { server ->
                    tcp = server
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(TCP_PORT))
                    while (!closed) {
                        val client = server.accept()
                        if (!slots.tryAcquire()) {
                            client.close()
                            continue
                        }
                        clients.add(client)
                        thread(isDaemon = true) {
                            try {
                                client.use(::serve)
                            } catch (e: Exception) {
                                android.util.Log.i("DBG", "rx $e ${e.stackTrace.take(4).joinToString()}")
                                // Disconnected, or not a phone we know.
                            } finally {
                                clients.remove(client)
                                slots.release()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                if (!closed) Thread.sleep(2000)
            }
        }
    }

    private fun serve(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = HANDSHAKE_TIMEOUT_MS
        val raw = DataInputStream(client.getInputStream())
        val header = ByteArray(PACKET_SIZE).also(raw::readFully)
        if (header[0].toInt() != 7) return
        val device = ByteArray(16).also(raw::readFully)
        val id = Base64.encodeToString(device, Base64.NO_WRAP)
        when (header[1].toInt()) {
            4 -> pair(client, raw, device, id)
            3 -> session(client, raw, id)
        }
    }

    private fun pair(client: Socket, raw: DataInputStream, device: ByteArray, id: String) {
        val phone = ByteArray(PUBLIC_LENGTH).also(raw::readFully)
        val nameBytes = ByteArray(raw.readUnsignedByte()).also(raw::readFully)
        if (!asking.tryAcquire()) return
        try {
            val out = client.getOutputStream()
            android.util.Log.i("DBG", "pair state ${PairCode.state()}")
            when (PairCode.state()) {
                PairCode.State.CLOSED -> out.write('X'.code)
                PairCode.State.LOCKED -> out.write('L'.code)
                PairCode.State.OPEN -> {
                    val mine = PhonePairing() // ECDH is the same on both sides
                    val secret = mine.secret(phone, device)
                    out.write(byteArrayOf('Y'.code.toByte()) + mine.public)
                    out.flush()
                    client.soTimeout = CODE_TIMEOUT_MS
                    val proof = ByteArray(32).also(raw::readFully)
                    if (PairCode.check(secret, proof, String(nameBytes, Charsets.UTF_8).take(30))) {
                        pairs.save(id, secret)
                        out.write('K'.code)
                    } else {
                        out.write('W'.code)
                    }
                    out.flush()
                }
            }
        } finally {
            asking.release()
        }
    }

    private fun session(client: Socket, raw: DataInputStream, id: String) {
        val phoneNonce = ByteArray(16).also(raw::readFully)
        val out = client.getOutputStream()
        val secret = pairs.secret(id)
        if (secret == null) {
            out.write('U'.code)
            return
        }
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        out.write(byteArrayOf('P'.code.toByte()) + nonce)
        val secure = SecureChannel(raw, out, secret, phoneNonce, nonce, receiver = true)
        val data = DataInputStream(secure.input)
        val packet = ByteArray(PACKET_SIZE)
        data.readFully(packet) // only a phone holding the secret can make this frame
        secure.output.write('K'.code)
        secure.output.flush()
        client.soTimeout = IDLE_TIMEOUT_MS
        val clip = StringBuilder()
        try {
            while (!closed) {
                handle(packet, clip) {
                    secure.output.write(it)
                    secure.output.flush()
                }
                data.readFully(packet)
            }
        } finally {
            main.post(input::releaseAll)
        }
    }

    private fun handle(p: ByteArray, clip: StringBuilder, reply: (ByteArray) -> Unit) {
        fun short(at: Int) = ((p[at].toInt() and 0xFF) or (p[at + 1].toInt() shl 8)).toShort().toInt()
        val dx = short(2)
        val dy = short(4)
        val wheel = p[6].toInt()
        val buttons = p[1].toInt() and 7
        when (p[0].toInt()) {
            1 -> main.post { input.move(dx, dy) }
            2 -> main.post { input.buttons(buttons) }
            3 -> main.post { input.scroll(0, wheel) }
            4 -> main.post { input.scroll(wheel, 0) }
            5 -> main.post { input.key(dx, dy) }
            6 -> main.post { input.type((dx and 0xFFFF).toChar().toString()) }
            8 -> {
                val bytes = name.toByteArray(Charsets.UTF_8).let { if (it.size > 63) it.copyOf(63) else it }
                reply(byteArrayOf('N'.code.toByte(), bytes.size.toByte()) + bytes)
            }
            9 -> if (clip.length < MAX_CLIPBOARD) clip.append((dx and 0xFFFF).toChar())
            10 -> {
                val text = clip.toString()
                clip.clear()
                main.post { input.clipboard(text) }
            }
        }
    }

    /** Answers the phone's "who is there?" broadcast. */
    private fun discovery() {
        while (!closed) {
            try {
                DatagramSocket(null).use { socket ->
                    udp = socket
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(UDP_PORT))
                    val buffer = ByteArray(64)
                    while (!closed) {
                        val request = DatagramPacket(buffer, buffer.size)
                        socket.receive(request)
                        if (String(buffer, 0, request.length).trim() != "MOUSEBRIDGE_DISCOVER") continue
                        // The address of ours that faces this phone.
                        val own = DatagramSocket().use {
                            it.connect(request.socketAddress)
                            it.localAddress.hostAddress
                        }
                        val answer = "MOUSEBRIDGE_HERE:$own:$TCP_PORT:$name".toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(answer, answer.size, request.socketAddress))
                    }
                }
            } catch (_: Exception) {
                if (!closed) Thread.sleep(2000)
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { tcp?.close() }
        runCatching { udp?.close() }
        clients.forEach { runCatching { it.close() } }
        runCatching { multicast?.release() }
    }
}
