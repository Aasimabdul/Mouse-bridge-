package com.simbuild.bridgereceiver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot

private const val LEFT = 1
private const val RIGHT = 2
private const val MIDDLE = 4
private const val CTRL = 1
private const val SHIFT = 2
private const val ALT = 4
private const val WIN = 8
private const val POINTER_HIDE_MS = 15_000L

/**
 * Turns Bridge packets into Android input. Called on the main thread only.
 * Left = tap (hold to long-press or drag), right = Back, middle = Home.
 */
internal class InputInjector(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    private val windows = service.getSystemService(WindowManager::class.java)
    private val audio = service.getSystemService(AudioManager::class.java)
    private val density = service.resources.displayMetrics.density

    private var x = -1f
    private var y = -1f
    private var held = 0
    private var downAt = 0L
    private var path: Path? = null
    private var downX = 0f
    private var downY = 0f
    private var travelled = 0f
    private var scrollX = 0
    private var scrollY = 0
    private var scrolling = false
    private var caps = false
    private var secretNode: AccessibilityNodeInfo? = null
    private val secretText = StringBuilder()

    private val pointer = Pointer(service)
    private var shown = false
    private val params = WindowManager.LayoutParams(
        (20 * density).toInt(), (28 * density).toInt(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    private val hide = Runnable { removePointer() }

    @Suppress("DEPRECATION")
    private fun screen() = Point().also { windows.defaultDisplay.getRealSize(it) }

    private fun showPointer() {
        val size = screen()
        if (x < 0) {
            x = size.x / 2f
            y = size.y / 2f
        }
        // The screen may have rotated since the last move.
        x = x.coerceIn(0f, size.x - 1f)
        y = y.coerceIn(0f, size.y - 1f)
        params.x = x.toInt()
        params.y = y.toInt()
        if (shown) windows.updateViewLayout(pointer, params) else windows.addView(pointer, params)
        shown = true
        main.removeCallbacks(hide)
        main.postDelayed(hide, POINTER_HIDE_MS)
    }

    private fun removePointer() {
        if (shown) windows.removeView(pointer)
        shown = false
    }

    fun move(dx: Int, dy: Int) {
        val oldX = x
        val oldY = y
        x = if (x < 0) x else (x + dx).coerceAtLeast(0f)
        y = if (y < 0) y else (y + dy).coerceAtLeast(0f)
        showPointer()
        if (held and LEFT != 0 && oldX >= 0) {
            travelled += hypot(x - oldX, y - oldY)
            path?.lineTo(x, y)
        }
    }

    fun buttons(next: Int) {
        val pressed = next and held.inv()
        val released = held and next.inv()
        held = next
        showPointer()
        if (pressed and LEFT != 0) {
            downAt = SystemClock.uptimeMillis()
            downX = x
            downY = y
            travelled = 0f
            path = Path().apply { moveTo(x, y) }
        }
        if (released and LEFT != 0) finishLeft()
        if (released and RIGHT != 0) global(AccessibilityService.GLOBAL_ACTION_BACK)
        if (released and MIDDLE != 0) global(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    /** The gesture is played when the button comes up: a tap, a long press or a drag. */
    private fun finishLeft() {
        val drawn = path ?: return
        path = null
        val time = SystemClock.uptimeMillis() - downAt
        if (travelled < 10 * density) {
            gesture(Path().apply { moveTo(downX, downY) }, if (time < 400) 60 else time.coerceAtMost(3000))
        } else {
            gesture(drawn, time.coerceIn(150, 3000))
        }
    }

    fun releaseAll() {
        held = 0
        path = null
        scrollX = 0
        scrollY = 0
    }

    private fun gesture(path: Path, duration: Long, done: () -> Unit = {}) {
        val description = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) = done()
            override fun onCancelled(description: GestureDescription?) = done()
        }
        if (!service.dispatchGesture(description, callback, main)) done()
    }

    /** Wheel steps become short swipes; steps arriving meanwhile are added up. */
    fun scroll(horizontal: Int, vertical: Int) {
        scrollX = (scrollX + horizontal).coerceIn(-12, 12)
        scrollY = (scrollY + vertical).coerceIn(-12, 12)
        if (!scrolling) swipe()
    }

    private fun swipe() {
        if (scrollX == 0 && scrollY == 0) return
        showPointer()
        val size = screen()
        val step = 60 * density
        // Wheel up drags the finger down; wheel right drags it left.
        val moveX = -scrollX * step
        val moveY = scrollY * step
        scrollX = 0
        scrollY = 0
        // Start away from the edges, where swipes mean Back or Home.
        val marginX = size.x * 0.1f
        val marginY = size.y * 0.15f
        val fromX = (x - moveX / 2).coerceIn(marginX, size.x - marginX)
        val fromY = (y - moveY / 2).coerceIn(marginY, size.y - marginY)
        val line = Path().apply {
            moveTo(fromX, fromY)
            lineTo((fromX + moveX).coerceIn(marginX, size.x - marginX), (fromY + moveY).coerceIn(marginY, size.y - marginY))
        }
        scrolling = true
        gesture(line, 160) {
            scrolling = false
            swipe()
        }
    }

    private fun global(action: Int) {
        service.performGlobalAction(action)
    }

    fun clipboard(text: String) {
        service.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Bridge", text))
        Toast.makeText(service, "Copied from your phone", Toast.LENGTH_SHORT).show()
    }

    /** [vk] is a Windows virtual-key code; [modifiers] as in PROTOCOL.md. */
    fun key(vk: Int, modifiers: Int) {
        val ctrl = modifiers and CTRL != 0
        val shift = modifiers and SHIFT != 0
        when {
            vk == 0x14 -> caps = !caps
            vk == 0xAD -> volume(AudioManager.ADJUST_TOGGLE_MUTE)
            vk == 0xAE -> volume(AudioManager.ADJUST_LOWER)
            vk == 0xAF -> volume(AudioManager.ADJUST_RAISE)
            vk == 0xB0 -> media(KeyEvent.KEYCODE_MEDIA_NEXT)
            vk == 0xB1 -> media(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            vk == 0xB3 -> media(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            vk == 0x1B -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            vk == 0x5B -> global(AccessibilityService.GLOBAL_ACTION_HOME)
            vk == 0x09 && modifiers and ALT != 0 -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            modifiers and WIN != 0 -> if (vk == 'L'.code && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                global(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            }
            ctrl -> shortcut(vk)
            vk == 0x08 -> erase(before = true)
            vk == 0x2E -> erase(before = false)
            vk == 0x0D -> enter()
            vk == 0x09 -> navigate(KeyEvent.KEYCODE_TAB)
            vk == 0x25 -> navigate(KeyEvent.KEYCODE_DPAD_LEFT)
            vk == 0x26 -> navigate(KeyEvent.KEYCODE_DPAD_UP)
            vk == 0x27 -> navigate(KeyEvent.KEYCODE_DPAD_RIGHT)
            vk == 0x28 -> navigate(KeyEvent.KEYCODE_DPAD_DOWN)
            vk == 0x24 -> navigate(KeyEvent.KEYCODE_MOVE_HOME)
            vk == 0x23 -> navigate(KeyEvent.KEYCODE_MOVE_END)
            else -> character(vk, shift)?.let(::type)
        }
    }

    /** The US layout, which is what the phone's keyboard draws. */
    private fun character(vk: Int, shift: Boolean): String? {
        val c = when {
            vk == 0x20 -> ' '
            vk in 'A'.code..'Z'.code -> if (shift != caps) vk.toChar() else vk.toChar().lowercaseChar()
            vk in '0'.code..'9'.code -> if (shift) ")!@#$%^&*("[vk - '0'.code] else vk.toChar()
            else -> {
                val codes = intArrayOf(0xC0, 0xBD, 0xBB, 0xDB, 0xDD, 0xDC, 0xBA, 0xDE, 0xBC, 0xBE, 0xBF)
                val at = codes.indexOf(vk)
                if (at < 0) return null
                if (shift) "~_+{}|:\"<>?"[at] else "`-=[]\\;',./"[at]
            }
        }
        return c.toString()
    }

    private fun volume(direction: Int) {
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun media(code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    // ---------- typing ----------

    @SuppressLint("NewApi")
    private fun connection() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) service.inputMethod?.takeIf { it.currentInputStarted }
            ?.currentInputConnection else null

    @SuppressLint("NewApi")
    private fun press(code: Int) {
        val link = connection() ?: return
        val now = SystemClock.uptimeMillis()
        link.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        link.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    /** Arrows move the text cursor while typing, and the focus otherwise (TV menus). */
    private fun navigate(code: Int) {
        if (connection() != null) {
            press(code)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> global(AccessibilityService.GLOBAL_ACTION_DPAD_LEFT)
                KeyEvent.KEYCODE_DPAD_UP -> global(AccessibilityService.GLOBAL_ACTION_DPAD_UP)
                KeyEvent.KEYCODE_DPAD_RIGHT -> global(AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT)
                KeyEvent.KEYCODE_DPAD_DOWN -> global(AccessibilityService.GLOBAL_ACTION_DPAD_DOWN)
            }
        }
    }

    @SuppressLint("NewApi")
    private fun enter() {
        if (connection() != null) {
            press(KeyEvent.KEYCODE_ENTER)
            return
        }
        val node = focused()
        if (node != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            global(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER)
        }
    }

    @SuppressLint("NewApi")
    private fun shortcut(vk: Int) {
        val (menu, action) = when (vk) {
            'A'.code -> android.R.id.selectAll to 0
            'C'.code -> android.R.id.copy to AccessibilityNodeInfo.ACTION_COPY
            'V'.code -> android.R.id.paste to AccessibilityNodeInfo.ACTION_PASTE
            'X'.code -> android.R.id.cut to AccessibilityNodeInfo.ACTION_CUT
            else -> return
        }
        val link = connection()
        if (link != null) {
            link.performContextMenuAction(menu)
            return
        }
        val node = focused() ?: return
        if (action != 0) {
            node.performAction(action)
        } else {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, node.text?.length ?: 0)
            })
        }
    }

    private fun focused() = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    @SuppressLint("NewApi")
    fun type(text: String) {
        val link = connection()
        if (link != null) {
            link.commitText(text, 1, null)
            return
        }
        edit { value, start, end -> value.replace(start, end, text); start + text.length }
    }

    @SuppressLint("NewApi")
    private fun erase(before: Boolean) {
        if (connection() != null) {
            press(if (before) KeyEvent.KEYCODE_DEL else KeyEvent.KEYCODE_FORWARD_DEL)
            return
        }
        edit { value, start, end ->
            when {
                start != end -> { value.delete(start, end); start }
                before && start > 0 -> { value.delete(start - 1, start); start - 1 }
                !before && start < value.length -> { value.deleteCharAt(start); start }
                else -> start
            }
        }
    }

    /** Before Android 13 the only way to type is to rewrite the whole text box. */
    private fun edit(change: (StringBuilder, Int, Int) -> Int) {
        val node = focused() ?: return
        // A password box only reports dots, so remember what was typed into it instead.
        val value = if (node.isPassword) {
            if (node != secretNode || node.text.isNullOrEmpty()) secretText.clear()
            secretNode = node
            secretText
        } else {
            StringBuilder(if (node.isShowingHintText) "" else node.text ?: "")
        }
        var start = node.textSelectionStart
        var end = node.textSelectionEnd
        if (node.isPassword || start < 0 || end < 0) {
            start = value.length
            end = value.length
        }
        val from = abs(minOf(start, end)).coerceAtMost(value.length)
        val to = maxOf(start, end).coerceIn(from, value.length)
        val caret = change(value, from, to)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value.toString())
        })
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret)
        })
    }

    fun close() {
        main.removeCallbacksAndMessages(null)
        removePointer()
    }

    /** An arrow whose tip is the top-left corner. */
    private class Pointer(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val arrow = Path().apply {
                moveTo(1f, 1f)
                lineTo(1f, h * 0.85f)
                lineTo(w * 0.32f, h * 0.66f)
                lineTo(w * 0.54f, h - 1f)
                lineTo(w * 0.76f, h * 0.9f)
                lineTo(w * 0.55f, h * 0.6f)
                lineTo(w - 1f, h * 0.6f)
                close()
            }
            paint.style = Paint.Style.FILL
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawPath(arrow, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * resources.displayMetrics.density
            paint.color = 0xFF000000.toInt()
            canvas.drawPath(arrow, paint)
        }
    }
}
