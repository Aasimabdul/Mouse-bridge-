package com.simbuild.mousebridge

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val MAX_FRAME = 4096

/** AES-256-GCM framing for Wi-Fi: `u16 length, ciphertext+tag`, counter nonces. */
internal class SecureChannel(
    rawInput: InputStream,
    rawOutput: OutputStream,
    key: String,
    clientNonce: ByteArray,
    serverNonce: ByteArray
) {
    private val sealKey = derive(key, "bridge c2s", clientNonce, serverNonce)
    private val openKey = derive(key, "bridge s2c", clientNonce, serverNonce)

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

    private fun derive(key: String, label: String, client: ByteArray, server: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        mac.update(label.toByteArray(Charsets.US_ASCII))
        mac.update(client)
        mac.update(server)
        return SecretKeySpec(mac.doFinal(), "AES")
    }
}

/** Upper-cases a typed key, drops dashes and fixes look-alike letters. */
internal fun normalizeKey(typed: String): String =
    typed.uppercase().filter { it.isLetterOrDigit() }
        .replace('O', '0').replace('I', '1').replace('L', '1')
