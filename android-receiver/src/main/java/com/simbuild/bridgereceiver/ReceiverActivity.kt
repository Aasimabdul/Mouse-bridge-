package com.simbuild.bridgereceiver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface

private const val INK = 0xFFF2F2F3.toInt()
private const val MUTED = 0xFF8D9098.toInt()
private const val CARD = 0xFF1C1D21.toInt()
private const val KEY = 0xFF26282D.toInt()
private const val GREEN = 0xFF3FB950.toInt()

/** One screen: the code to type on the phone, and how to turn the receiver on. */
class ReceiverActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var codeCard: LinearLayout
    private lateinit var codeRow: LinearLayout
    private lateinit var digits: List<TextView>
    private lateinit var note: TextView
    private lateinit var help: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            update()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun text(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        fun add(view: View, top: Int = 0) =
            page.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) })

        add(text("Bridge Receiver", 24f, INK).apply {
            gravity = Gravity.START
            typeface = Typeface.DEFAULT_BOLD
        })
        status = text("", 14f, MUTED).apply { gravity = Gravity.START }
        add(status, 8)

        codeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(CARD, 20)
            setPadding(dp(12), dp(20), dp(12), dp(20))
        }
        codeCard.addView(text("Type this code on your phone", 15f, MUTED))
        digits = List(4) {
            text("", 38f, INK).apply {
                background = rounded(KEY, 16)
                typeface = Typeface.DEFAULT_BOLD
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        codeRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, dp(20))
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            digits.forEach {
                addView(it, LinearLayout.LayoutParams(dp(64), dp(86)).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
        }
        codeCard.addView(codeRow)
        note = text("", 13f, MUTED)
        codeCard.addView(note)
        add(codeCard, 24)

        help = text("", 15f, INK)
        add(help, 20)

        fun button(label: String, action: () -> Unit) {
            add(text(label, 15f, INK).apply {
                background = rounded(CARD, 16)
                typeface = Typeface.DEFAULT_BOLD
                minHeight = dp(52)
                isClickable = true
                isFocusable = true // TV remotes
                foreground = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                    .let { a -> a.getDrawable(0).also { a.recycle() } }
                setOnClickListener { action() }
            }, 12)
        }
        button("Accessibility settings") { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("App info") {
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
            setBackgroundColor(0xFF111214.toInt())
            fitsSystemWindows = true
            addView(page)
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
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun update() {
        val on = ReceiverService.running
        status.text = if (on) "●  Receiver is on" else "○  Receiver is off"
        status.setTextColor(if (on) GREEN else MUTED)
        codeCard.visibility = if (on) View.VISIBLE else View.GONE
        help.visibility = if (on) View.GONE else View.VISIBLE
        help.text = "Open Accessibility settings and turn on \"Bridge Receiver\".\n\n" +
            "Android 13 or newer, if it is greyed out: tap App info, then ⋮ → Allow restricted settings."
        if (on) {
            val code = PairCode.show()
            digits.forEachIndexed { i, view -> view.text = code[i].toString() }
            codeRow.contentDescription = "Code $code"
            android.util.Log.i("TESTCODE", code)
            note.text = PairCode.note.ifBlank { "Same Wi-Fi · ${address()}" }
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
