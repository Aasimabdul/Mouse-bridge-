package com.simbuild.mousebridge

import android.app.Activity
import android.app.Dialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val CODE_LENGTH = 4

/** Full-screen "Enter the code" page with its own number pad. */
internal class CodePrompt(private val activity: Activity) {
    @Volatile private var pending: CountDownLatch? = null
    private var dialog: Dialog? = null

    /** Called on a network thread; returns the 4 digits, or null if cancelled. */
    fun ask(pc: String, note: String): String? {
        val latch = CountDownLatch(1)
        pending = latch
        var result: String? = null
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed || latch.count == 0L) {
                latch.countDown()
            } else {
                dialog = show(pc, note) { code ->
                    result = code
                    latch.countDown()
                }
            }
        }
        // The PC stops waiting after 90 seconds.
        latch.await(85, TimeUnit.SECONDS)
        activity.runOnUiThread {
            if (pending === latch || pending == null) {
                dialog?.takeIf { it.isShowing && !activity.isDestroyed }?.dismiss()
                dialog = null
            }
        }
        return result
    }

    fun cancel() {
        pending?.countDown()
        pending = null
        dialog?.takeIf { it.isShowing }?.dismiss()
        dialog = null
    }

    private fun show(pc: String, note: String, done: (String?) -> Unit): Dialog {
        val dark = activity.getSharedPreferences("bridge", Activity.MODE_PRIVATE).getBoolean("dark", true)
        val background = if (dark) 0xFF111214.toInt() else 0xFFF4F4F5.toInt()
        val card = if (dark) 0xFF1C1D21.toInt() else 0xFFFFFFFF.toInt()
        val key = if (dark) 0xFF26282D.toInt() else 0xFFE6E7EA.toInt()
        val ink = if (dark) 0xFFF2F2F3.toInt() else 0xFF1B1C1F.toInt()
        val muted = if (dark) 0xFF8D9098.toInt() else 0xFF6B6E76.toInt()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun rounded(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(16).toFloat()
        }
        fun text(value: String, size: Float, color: Int) = TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
        }

        val sheet = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
        val digits = StringBuilder()
        val boxes = List(CODE_LENGTH) {
            text("", 32f, ink).apply {
                background = rounded(card)
                typeface = Typeface.DEFAULT_BOLD
            }
        }
        fun paint() = boxes.forEachIndexed { i, box -> box.text = digits.getOrNull(i)?.toString().orEmpty() }
        fun finish(code: String?) {
            done(code)
            sheet.dismiss()
        }
        fun type(digit: Char) {
            if (digits.length >= CODE_LENGTH) return
            digits.append(digit)
            paint()
            if (digits.length == CODE_LENGTH) finish(digits.toString())
        }
        fun erase() {
            if (digits.isNotEmpty()) digits.deleteCharAt(digits.length - 1)
            paint()
        }

        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        page.addView(text("Enter the code", 26f, ink).apply { typeface = Typeface.DEFAULT_BOLD })
        page.addView(text("Open Bridge on $pc and type the 4 digits it shows", 14f, muted).apply {
            setPadding(0, dp(10), 0, 0)
        })
        page.addView(text(note, 14f, 0xFFE5534B.toInt()).apply { setPadding(0, dp(10), 0, dp(10)) })
        page.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            boxes.forEach {
                addView(it, LinearLayout.LayoutParams(dp(62), dp(76)).apply { setMargins(dp(4), 0, dp(4), 0) })
            }
        })
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "Cancel", "0", "⌫")
        labels.chunked(3).forEachIndexed { index, row ->
            page.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER
                if (index == 0) setPadding(0, dp(32), 0, 0)
                row.forEach { label ->
                    val cancel = label == "Cancel"
                    addView(text(label, if (cancel) 15f else 24f, if (cancel) muted else ink).apply {
                        if (!cancel) background = rounded(key)
                        if (label == "⌫") contentDescription = "Delete"
                        setOnClickListener {
                            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            when (label) {
                                "Cancel" -> finish(null)
                                "⌫" -> erase()
                                else -> type(label[0])
                            }
                        }
                    }, LinearLayout.LayoutParams(dp(88), dp(64)).apply { setMargins(dp(6), dp(6), dp(6), dp(6)) })
                }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        sheet.setContentView(ScrollView(activity).apply {
            setBackgroundColor(background)
            isFillViewport = true
            fitsSystemWindows = true
            addView(page)
        })
        sheet.setOnCancelListener { done(null) }
        // Hardware keyboards work too.
        sheet.setOnKeyListener { _, code, event ->
            val digit = event.unicodeChar.toChar()
            when {
                event.action != KeyEvent.ACTION_DOWN -> false
                digit in '0'..'9' -> { type(digit); true }
                code == KeyEvent.KEYCODE_DEL -> { erase(); true }
                else -> false
            }
        }
        sheet.show()
        return sheet
    }
}
