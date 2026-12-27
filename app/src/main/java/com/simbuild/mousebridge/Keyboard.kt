package com.simbuild.mousebridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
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
private const val VK_MUTE = 0xAD
private const val VK_VOLUME_DOWN = 0xAE
private const val VK_VOLUME_UP = 0xAF
private const val VK_MEDIA_NEXT = 0xB0
private const val VK_MEDIA_PREVIOUS = 0xB1
private const val VK_MEDIA_PLAY = 0xB3

private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 60L
private const val MAX_DELETE = 256

/** Where key presses go; implemented by the USB transport. */
internal interface KeySink {
    fun key(vk: Int, modifiers: Int)
    fun char(codeUnit: Char)
}

/**
 * One-shot sticky modifiers: tap Ctrl, then a key, and Ctrl is released again.
 * Every key is sent as a complete tap, so nothing can stay stuck on the PC.
 */
internal class Typist(private val sink: KeySink) {
    private var modifiers = 0
    var onModifiersChanged: (Int) -> Unit = {}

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

    fun text(value: CharSequence) {
        for (c in value) {
            when {
                c == '\n' -> key(VK_RETURN)
                c == '\t' -> key(VK_TAB)
                modifiers != 0 && shortcutKey(c) != 0 -> key(shortcutKey(c))
                else -> {
                    sink.char(c)
                    clear()
                }
            }
        }
    }

    fun backspace(count: Int) = repeat(count.coerceIn(0, MAX_DELETE)) { key(VK_BACK) }

    fun forwardDelete(count: Int) = repeat(count.coerceIn(0, MAX_DELETE)) { key(VK_DELETE) }

    /** Handles key events from soft keyboards and attached hardware keyboards. */
    fun keyEvent(event: KeyEvent): Boolean {
        val vk = when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> VK_BACK
            KeyEvent.KEYCODE_FORWARD_DEL -> VK_DELETE
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> VK_RETURN
            KeyEvent.KEYCODE_TAB -> VK_TAB
            KeyEvent.KEYCODE_ESCAPE -> VK_ESCAPE
            KeyEvent.KEYCODE_DPAD_LEFT -> VK_LEFT
            KeyEvent.KEYCODE_DPAD_UP -> VK_UP
            KeyEvent.KEYCODE_DPAD_RIGHT -> VK_RIGHT
            KeyEvent.KEYCODE_DPAD_DOWN -> VK_DOWN
            KeyEvent.KEYCODE_MOVE_HOME -> VK_HOME
            KeyEvent.KEYCODE_MOVE_END -> VK_END
            KeyEvent.KEYCODE_PAGE_UP -> VK_PRIOR
            KeyEvent.KEYCODE_PAGE_DOWN -> VK_NEXT
            else -> 0
        }
        var held = 0
        if (event.isCtrlPressed) held = held or MOD_CTRL
        if (event.isAltPressed) held = held or MOD_ALT
        if (event.isMetaPressed) held = held or MOD_WIN
        if (vk != 0) {
            key(vk, held or if (event.isShiftPressed) MOD_SHIFT else 0)
            return true
        }
        if (held != 0) {
            val base = shortcutKey(event.getUnicodeChar(0).toChar())
            if (base == 0) return false
            key(base, held or if (event.isShiftPressed) MOD_SHIFT else 0)
            return true
        }
        val code = event.unicodeChar
        if (code == 0 || code and android.view.KeyCharacterMap.COMBINING_ACCENT != 0) return false
        text(String(Character.toChars(code)))
        return true
    }

    private fun shortcutKey(c: Char): Int = when (c) {
        in 'a'..'z' -> c.code - 32
        in 'A'..'Z', in '0'..'9' -> c.code
        ' ' -> VK_SPACE
        else -> 0
    }
}

/** Invisible focus target that receives what the phone's own keyboard types. */
internal class ImeCatcher(context: Context, private val typist: Typist) : View(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    private var wanted = false

    fun showKeyboard() {
        wanted = true
        requestFocus()
        // A closing menu still owns the window focus; if so, wait for it to come back.
        if (hasWindowFocus()) openIme()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && wanted) openIme()
    }

    private fun openIme() {
        post {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideKeyboard() {
        wanted = false
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        typist.keyEvent(event) || super.onKeyDown(keyCode, event)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // "Visible password" turns off autocorrect and prediction on most keyboards.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE

        return object : BaseInputConnection(this, false) {
            private var composing = ""

            private fun replaceComposing(value: String) {
                val (erase, add) = TextDiff.between(composing, value)
                typist.backspace(erase)
                typist.text(add)
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                val value = text.toString()
                replaceComposing(value)
                composing = value
                return true
            }

            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                replaceComposing(text.toString())
                composing = ""
                return true
            }

            override fun finishComposingText(): Boolean {
                composing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                composing = ""
                typist.backspace(beforeLength)
                typist.forwardDelete(afterLength)
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                deleteSurroundingText(beforeLength, afterLength)

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    composing = ""
                    typist.keyEvent(event)
                }
                return true
            }

            override fun performEditorAction(actionCode: Int): Boolean {
                composing = ""
                typist.key(VK_RETURN)
                return true
            }
        }
    }
}

/** PC keys that a phone keyboard does not have. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility", "SetTextI18n")
internal class KeyPanel(
    context: Context,
    private val typist: Typist,
    media: Boolean = false
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val keys = ArrayList<TextView>()
    private val modifierKeys = HashMap<Int, TextView>()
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

    private fun buildPcKeys() {
        val pad = dp(3)
        val shortcuts = LinearLayout(context)
        fun shortcut(label: String, vk: Int, modifiers: Int) {
            shortcuts.addView(
                keyView(label) { typist.key(vk, modifiers) },
                LayoutParams(dp(68), dp(40)).apply { setMargins(pad, pad, pad, pad) }
            )
        }
        shortcut("Copy", 'C'.code, MOD_CTRL)
        shortcut("Paste", 'V'.code, MOD_CTRL)
        shortcut("Cut", 'X'.code, MOD_CTRL)
        shortcut("Undo", 'Z'.code, MOD_CTRL)
        shortcut("Redo", 'Y'.code, MOD_CTRL)
        shortcut("All", 'A'.code, MOD_CTRL)
        shortcut("Save", 'S'.code, MOD_CTRL)
        shortcut("Alt+Tab", VK_TAB, MOD_ALT)
        shortcut("Desktop", 'D'.code, MOD_WIN)
        shortcut("Lock", 'L'.code, MOD_WIN)
        for (n in 1..12) shortcut("F$n", VK_F1 + n - 1, 0)
        addView(HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(shortcuts)
        })

        row(
            keyView("Esc") { typist.key(VK_ESCAPE) },
            keyView("Tab") { typist.key(VK_TAB) },
            modifier("Ctrl", MOD_CTRL),
            modifier("Alt", MOD_ALT),
            modifier("Shift", MOD_SHIFT),
            modifier("Win", MOD_WIN),
            keyView("⊞") { typist.key(VK_LWIN) }
        )
        row(
            keyView("Home") { typist.key(VK_HOME) },
            keyView("End") { typist.key(VK_END) },
            keyView("PgUp") { typist.key(VK_PRIOR) },
            keyView("PgDn") { typist.key(VK_NEXT) },
            keyView("Del", repeats = true) { typist.key(VK_DELETE) },
            keyView("⌫", repeats = true) { typist.key(VK_BACK) }
        )
        row(
            keyView("←", repeats = true) { typist.key(VK_LEFT) },
            keyView("↓", repeats = true) { typist.key(VK_DOWN) },
            keyView("↑", repeats = true) { typist.key(VK_UP) },
            keyView("→", repeats = true) { typist.key(VK_RIGHT) },
            keyView("Space", repeats = true) { typist.key(VK_SPACE) },
            keyView("Enter") { typist.key(VK_RETURN) }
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

    private fun row(vararg views: TextView) {
        val line = LinearLayout(context)
        val gap = dp(3)
        for (view in views) {
            line.addView(view, LayoutParams(0, dp(42), 1f).apply { setMargins(gap, gap, gap, gap) })
        }
        addView(line)
    }

    private fun modifier(label: String, bit: Int): TextView =
        keyView(label) { typist.toggle(bit) }.also { modifierKeys[bit] = it }

    private fun keyView(label: String, repeats: Boolean = false, action: () -> Unit): TextView {
        val view = TextView(context)
        view.text = label
        view.textSize = 13f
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
            val selected = key in active
            key.background = GradientDrawable().apply {
                cornerRadius = 8 * density
                setColor(if (selected) ink else keyColor)
            }
            key.setTextColor(if (selected) keyColor else ink)
        }
    }
}
