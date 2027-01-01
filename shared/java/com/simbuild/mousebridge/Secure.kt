package com.simbuild.mousebridge

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val MAX_FRAME = 4096

/** AES-256-GCM framing for Wi-Fi: `u16 length, ciphertext+tag`, counter nonces. */
internal class SecureChannel(
    rawInput: InputStream,
    rawOutput: OutputStream,
    key: ByteArray,
    clientNonce: ByteArray,
    serverNonce: ByteArray,
    receiver: Boolean = false
) {
    private val sealKey = derive(key, if (receiver) "bridge s2c" else "bridge c2s", clientNonce, serverNonce)
    private val openKey = derive(key, if (receiver) "bridge c2s" else "bridge s2c", clientNonce, serverNonce)

    val input: InputStream = object : InputStream() {
        private val data = DataInputStream(rawInput)
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var counter = 0L
        private var plain = ByteArray(0)
        private var used = 0

        /** Returns false at end of stream; a forged frame throws. */
        private fun fill(): Boolean {
            while (used == plain.size) {
                val sealed: ByteArray
                try {
                    val length = data.readUnsignedShort()
                    require(length in 17..MAX_FRAME + 16)
                    sealed = ByteArray(length)
                    data.readFully(sealed)
                } catch (_: EOFException) {
                    return false
                }
                cipher.init(Cipher.DECRYPT_MODE, openKey, nonce(counter++))
                plain = cipher.doFinal(sealed)
                used = 0
            }
            return true
        }

        override fun read(): Int = if (fill()) plain[used++].toInt() and 0xFF else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, plain.size - used)
            plain.copyInto(b, off, used, used + n)
            used += n
            return n
        }
    }

    val output: OutputStream = object : OutputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var counter = 0L

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) {
                val n = minOf(MAX_FRAME, off + len - at)
                cipher.init(Cipher.ENCRYPT_MODE, sealKey, nonce(counter++))
                val sealed = cipher.doFinal(b, at, n)
                val frame = ByteBuffer.allocate(2 + sealed.size).putShort(sealed.size.toShort()).put(sealed)
                rawOutput.write(frame.array())
                at += n
            }
        }

        override fun flush() = rawOutput.flush()
    }

    private fun nonce(counter: Long) =
        GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(counter).array())

    private fun derive(key: ByteArray, label: String, client: ByteArray, server: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        mac.update(client)
        mac.update(server)
        return SecretKeySpec(mac.doFinal(), "AES")
    }
}

/** Shows the PC that this phone's owner read the 4-digit code off its screen. */
internal fun codeProof(secret: ByteArray, code: String): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(secret, "HmacSHA256"))
    update("bridge code".toByteArray(Charsets.US_ASCII))
    doFinal(code.toByteArray(Charsets.US_ASCII))
}

/** An uncompressed P-256 point. */
internal const val PUBLIC_LENGTH = 65

/** The phone's half of an ECDH pairing: no password to type, nothing secret on the wire. */
internal class PhonePairing {
    private val pair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    val public: ByteArray = (pair.public as ECPublicKey).w.let { point ->
        byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY)
    }

    fun secret(pc: ByteArray, deviceId: ByteArray): ByteArray {
        val point = ECPoint(BigInteger(1, pc.copyOfRange(1, 33)), BigInteger(1, pc.copyOfRange(33, 65)))
        val params = (pair.public as ECPublicKey).params
        val other = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        val shared = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(other, true)
            generateSecret()
        }
        return MessageDigest.getInstance("SHA-256").run {
            update("bridge pair".toByteArray(Charsets.US_ASCII))
            update(shared)
            digest(deviceId)
        }
    }

    private fun fixed(value: BigInteger): ByteArray {
        val raw = value.toByteArray() // may carry a sign byte, or be short
        val out = ByteArray(32)
        val n = minOf(raw.size, 32)
        raw.copyInto(out, 32 - n, raw.size - n)
        return out
    }
}
