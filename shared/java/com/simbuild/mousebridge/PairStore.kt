package com.simbuild.mousebridge

import android.content.Context
import android.util.Base64
import java.security.SecureRandom

/** This phone's identity and the secret shared with each paired PC. Private to the app, never backed up. */
internal class PairStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairs", Context.MODE_PRIVATE)

    @Synchronized
    fun deviceId(): ByteArray = read("device") ?: ByteArray(16).also {
        SecureRandom().nextBytes(it)
        write("device", it)
    }

    fun secret(pc: String): ByteArray? = read("pc:$pc")

    fun save(pc: String, secret: ByteArray) = write("pc:$pc", secret)

    private fun read(key: String): ByteArray? =
        prefs.getString(key, null)?.let { Base64.decode(it, Base64.NO_WRAP) }

    private fun write(key: String, value: ByteArray) {
        prefs.edit().putString(key, Base64.encodeToString(value, Base64.NO_WRAP)).apply()
    }
}
