package com.simbuild.bridgereceiver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

/** One screen: is the receiver on, how to turn it on, and where the phone finds it. */
class ReceiverActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }
        status = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad)
        }
        list.addView(status)
        fun button(label: String, action: () -> Unit) {
            list.addView(Button(this).apply {
                text = label
                setOnClickListener { action() }
            })
        }
        button("Open Accessibility settings") { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("App info (allow restricted settings)") {
            open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        button("Forget paired phones") {
            val prefs = getSharedPreferences("pairs", Context.MODE_PRIVATE)
            val edit = prefs.edit()
            prefs.all.keys.filter { it.startsWith("pc:") }.forEach { edit.remove(it) }
            edit.apply()
            Toast.makeText(this, "Paired phones removed.", Toast.LENGTH_SHORT).show()
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        })
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Open it from the device's Settings.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        status.text = if (ReceiverService.running) {
            "Receiver is on.\n\nOn your phone: Bridge → More → Connect device.\nSame Wi-Fi (or hotspot).\n\nAddress: ${address()}"
        } else {
            "Receiver is off.\n\nOpen Accessibility settings and turn on \"Bridge Receiver\".\n\n" +
                "Android 13 or newer, if it is greyed out: tap App info, then ⋮ → Allow restricted settings."
        }
    }

    private fun address(): String = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .joinToString { it.hostAddress.orEmpty() }
    }.getOrDefault("").ifBlank { "not on a network" }
}
