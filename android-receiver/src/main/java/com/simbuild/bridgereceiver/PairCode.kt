package com.simbuild.bridgereceiver

import android.os.SystemClock
import com.simbuild.mousebridge.codeProof
import java.security.MessageDigest
import java.security.SecureRandom

private const val OPEN_FOR_MS = 300_000L
private const val LOCKED_FOR_MS = 60_000L
private const val TRIES = 5

/** The 4-digit code on this device's screen. Pairing works for 5 minutes after it was last shown. */
internal object PairCode {
    enum class State { OPEN, CLOSED, LOCKED }

    private var code = fresh()
    private var shownAt = -OPEN_FOR_MS
    private var lockedAt = -LOCKED_FOR_MS
    private var wrong = 0

    @get:Synchronized var note = ""
        private set

    private fun fresh() = "%04d".format(java.util.Locale.ROOT, SecureRandom().nextInt(10_000))

    @Synchronized
    fun show(): String {
        shownAt = SystemClock.elapsedRealtime()
        return code
    }

    @Synchronized
    fun state(): State {
        val now = SystemClock.elapsedRealtime()
        return when {
            now - lockedAt < LOCKED_FOR_MS -> State.LOCKED
            now - shownAt < OPEN_FOR_MS -> State.OPEN
            else -> State.CLOSED
        }
    }

    @Synchronized
    fun check(secret: ByteArray, proof: ByteArray, phone: String): Boolean {
        if (state() != State.OPEN) return false
        if (MessageDigest.isEqual(proof, codeProof(secret, code))) {
            wrong = 0
            code = fresh()
            note = "Paired with $phone"
            return true
        }
        note = "Wrong code, try again"
        if (++wrong % TRIES == 0) {
            lockedAt = SystemClock.elapsedRealtime()
            code = fresh()
            note = "Too many wrong codes. Wait a minute."
        }
        return false
    }
}
