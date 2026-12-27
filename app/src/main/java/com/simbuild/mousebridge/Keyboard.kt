package com.simbuild.mousebridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.TextView

internal const val MOD_CTRL = 1
internal const val MOD_SHIFT = 2
internal const val MOD_ALT = 4
internal const val MOD_WIN = 8

// Windows virtual-key codes.
private const val VK_BACK = 0x08
private const val VK_TAB = 0x09
private const val VK_RETURN = 0x0D
private const val VK_ESCAPE = 0x1B
private const val VK_SPACE = 0x20
private const val VK_PRIOR = 0x21
private const val VK_NEXT = 0x22
private const val VK_END = 0x23
private const val VK_HOME = 0x24
private const val VK_LEFT = 0x25
private const val VK_UP = 0x26
private const val VK_RIGHT = 0x27
private const val VK_DOWN = 0x28
private const val VK_DELETE = 0x2E
private const val VK_LWIN = 0x5B
private const val VK_F1 = 0x70
private const val VK_CAPITAL = 0x14
private const val VK_SNAPSHOT = 0x2C
private const val VK_INSERT = 0x2D
private const val VK_APPS = 0x5D
private const val VK_MUTE = 0xAD
private const val VK_VOLUME_DOWN = 0xAE
private const val VK_VOLUME_UP = 0xAF
private const val VK_MEDIA_NEXT = 0xB0
private const val VK_MEDIA_PREVIOUS = 0xB1
private const val VK_MEDIA_PLAY = 0xB3

private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 60L

/** Where key presses go; implemented by the USB transport. */
internal interface KeySink {
    fun key(vk: Int, modifiers: Int)
}

/**
 * One-shot sticky modifiers: tap Ctrl, then a key, and Ctrl is released again.
 * Every key is sent as a complete tap, so nothing can stay stuck on the PC.
 */
internal class Typist(private val sink: KeySink) {
    private var modifiers = 0
    var onModifiersChanged: (Int) -> Unit = {}

    fun isHeld(modifier: Int) = modifiers and modifier != 0

    fun toggle(modifier: Int) {
        modifiers = modifiers xor modifier
        onModifiersChanged(modifiers)
    }

    fun clear() {
        if (modifiers == 0) return
        modifiers = 0
        onModifiersChanged(0)
    }

    fun key(vk: Int, extraModifiers: Int = 0) {
        sink.key(vk, modifiers or extraModifiers)
        clear()
    }
}

/** The on-screen Windows keyboard, or the media and slide keys. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility", "SetTextI18n")
internal class KeyPanel(
    context: Context,
    private val typist: Typist,
    private val media: Boolean = false
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val keys = ArrayList<TextView>()
    private val modifierKeys = HashMap<Int, TextView>()
    private val faces = HashMap<TextView, Pair<String, String>>()
    private var ink = 0
    private var keyColor = 0

    init {
        orientation = VERTICAL
        val pad = dp(3)
        setPadding(pad, pad, pad, pad)

        if (media) buildMediaKeys() else buildPcKeys()
    }

    private fun buildMediaKeys() {
        row(
            keyView("⏮ Previous") { typist.key(VK_MEDIA_PREVIOUS) },
            keyView("⏯ Play / Pause") { typist.key(VK_MEDIA_PLAY) },
            keyView("Next ⏭") { typist.key(VK_MEDIA_NEXT) }
        )
        row(
            keyView("Volume −", repeats = true) { typist.key(VK_VOLUME_DOWN) },
            keyView("Mute") { typist.key(VK_MUTE) },
            keyView("Volume +", repeats = true) { typist.key(VK_VOLUME_UP) }
        )
        row(
            keyView("Start slides") { typist.key(VK_F1 + 4) },
            keyView("◀ Slide") { typist.key(VK_LEFT) },
            keyView("Slide ▶") { typist.key(VK_RIGHT) },
            keyView("End show") { typist.key(VK_ESCAPE) }
        )
    }

    /** A full Windows keyboard. Keys are virtual-key codes, so the PC's own layout applies. */
    private fun buildPcKeys() {
        fun key(label: String, vk: Int, weight: Float = 1f, shifted: String? = null, repeats: Boolean = true) =
            keyView(label, repeats) { typist.key(vk) }.also {
                it.tag = weight
                if (shifted != null) faces[it] = label to shifted
            }

        fun letters(text: String) = text.map { c ->
            key(c.toString(), c.uppercaseChar().code, shifted = c.uppercaseChar().toString())
        }

        fun sticky(label: String, bit: Int, weight: Float = 1f) =
            modifier(label, bit).also { it.tag = weight }

        row(listOf(key("Esc", VK_ESCAPE, repeats = false)) +
            (1..12).map { key("F$it", VK_F1 + it - 1, repeats = false) })
        row(
            key("PrtSc", VK_SNAPSHOT, repeats = false), key("Ins", VK_INSERT, repeats = false),
            key("Del", VK_DELETE), key("Home", VK_HOME), key("End", VK_END),
            key("PgUp", VK_PRIOR), key("PgDn", VK_NEXT),
            keyView("Lock") { typist.key('L'.code, MOD_WIN) },
            keyView("Alt+Tab") { typist.key(VK_TAB, MOD_ALT) }
        )
        row(
            listOf(key("`", 0xC0, shifted = "~")) +
                "1234567890".mapIndexed { i, c -> key(c.toString(), c.code, shifted = "!@#$%^&*()"[i].toString()) } +
                listOf(key("-", 0xBD, shifted = "_"), key("=", 0xBB, shifted = "+"), key("⌫", VK_BACK, 1.6f))
        )
        row(
            listOf(key("Tab", VK_TAB, 1.5f)) + letters("qwertyuiop") +
                listOf(key("[", 0xDB, shifted = "{"), key("]", 0xDD, shifted = "}"), key("\\", 0xDC, 1.1f, shifted = "|"))
        )
        row(
            listOf(key("Caps", VK_CAPITAL, 1.8f, repeats = false)) + letters("asdfghjkl") +
                listOf(key(";", 0xBA, shifted = ":"), key("'", 0xDE, shifted = "\""), key("Enter", VK_RETURN, 1.8f))
        )
        row(
            listOf(sticky("Shift", MOD_SHIFT, 2.3f)) + letters("zxcvbnm") +
                listOf(key(",", 0xBC, shifted = "<"), key(".", 0xBE, shifted = ">"), key("/", 0xBF, shifted = "?"),
                    key("↑", VK_UP), sticky("Shift", MOD_SHIFT, 1.3f))
        )
        // Tapping Win twice presses the Windows key by itself (Start menu).
        val win = keyView("⊞ Win") {
            val armed = typist.isHeld(MOD_WIN)
            typist.toggle(MOD_WIN)
            if (armed) typist.key(VK_LWIN)
        }.also { modifierKeys[MOD_WIN] = it; it.tag = 1.3f }
        row(
            sticky("Ctrl", MOD_CTRL, 1.5f), win, sticky("Alt", MOD_ALT, 1.3f),
            key("Space", VK_SPACE, 5.5f),
            key("Menu", VK_APPS, repeats = false),
            key("←", VK_LEFT), key("↓", VK_DOWN), key("→", VK_RIGHT)
        )

        typist.onModifiersChanged = { active -> paintKeys(active) }
    }

    fun setColors(text: Int, key: Int) {
        ink = text
        keyColor = key
        typist.clear()
        paintKeys(0)
    }

    private fun dp(value: Int) = (value * density).toInt()

    private fun row(vararg views: TextView) = row(views.asList())

    /** A view's tag, if set, is its relative width. */
    private fun row(views: List<TextView>) {
        val line = LinearLayout(context)
        val gap = dp(1)
        for (view in views) {
            val weight = view.tag as? Float ?: 1f
            line.addView(view, LayoutParams(0, dp(if (media) 42 else 34), weight).apply { setMargins(gap, gap, gap, gap) })
        }
        addView(line)
    }

    private fun modifier(label: String, bit: Int): TextView =
        keyView(label) { typist.toggle(bit) }.also { modifierKeys[bit] = it }

    private fun keyView(label: String, repeats: Boolean = false, action: () -> Unit): TextView {
        val view = TextView(context)
        view.text = label
        view.textSize = 13f
        view.maxLines = 1
        view.isAllCaps = false
        view.gravity = Gravity.CENTER
        view.isClickable = true
        view.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            action()
        }
        if (repeats) {
            val repeater = object : Runnable {
                override fun run() {
                    action()
                    view.postDelayed(this, REPEAT_INTERVAL_MS)
                }
            }
            view.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        action()
                        v.postDelayed(repeater, REPEAT_DELAY_MS)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        v.removeCallbacks(repeater)
                    }
                }
                true
            }
        }
        keys.add(view)
        return view
    }

    private fun paintKeys(activeModifiers: Int) {
        val active = modifierKeys.filterKeys { activeModifiers and it != 0 }.values
        for (key in keys) {
            val selected = key in active || (modifierKeys[MOD_SHIFT] != null && key.text == "Shift" &&
                activeModifiers and MOD_SHIFT != 0)
            faces[key]?.let { (plain, shifted) ->
                key.text = if (activeModifiers and MOD_SHIFT != 0) shifted else plain
            }
            key.background = GradientDrawable().apply {
                cornerRadius = 8 * density
                setColor(if (selected) ink else keyColor)
            }
            key.setTextColor(if (selected) keyColor else ink)
        }
    }
}
