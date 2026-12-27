package com.simbuild.mousebridge

import android.app.Activity
import android.widget.Toast
import android.widget.EditText
import android.text.InputType
import android.text.InputFilter
import android.content.pm.PackageManager
import android.bluetooth.BluetoothManager
import android.app.AlertDialog
import android.annotation.SuppressLint
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.ViewConfiguration
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.hypot



private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2
private const val BUTTON_MIDDLE = 4
private const val REQUEST_BLUETOOTH = 1

private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"

private const val DOUBLE_TAP_WINDOW_MS = 260L
private const val POINTER_GAIN = 1.35f

private val palettes = arrayOf(
    intArrayOf(0xFF07111F.toInt(), 0xFF35D7FF.toInt()),
    intArrayOf(0xFF111111.toInt(), 0xFFB8F34A.toInt()),
    intArrayOf(0xFF171126.toInt(), 0xFFB99BFF.toInt()),
    intArrayOf(0xFF10201C.toInt(), 0xFF6DE7B0.toInt())
)

class MainActivity : Activity() {
    private lateinit var bridge: MouseBridge
    private lateinit var surface: TouchSurface
    private lateinit var root: LinearLayout
    private lateinit var typist: Typist
    private lateinit var imeCatcher: ImeCatcher
    private lateinit var keyPanel: KeyPanel
    private var keyboardOpen = false

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_STATE && ::bridge.isInitialized) {
                bridge.nudge()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            bridge = MouseBridge(
                context = applicationContext,
                onConnectionChanged = { connected ->
                    runOnUiThread {
                        if (::surface.isInitialized) surface.setConnected(connected)
                    }
                },
                onProblem = { message ->
                    runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
                }
            )
            typist = Typist(bridge)
            imeCatcher = ImeCatcher(this, typist)
            keyPanel = KeyPanel(this, typist).apply {
                setAccent(palettes[0][1])
                visibility = View.GONE
            }
            surface = TouchSurface(
                this,
                bridge,
                onKeyboardToggle = { setKeyboardOpen(!keyboardOpen) },
                onLinkTapped = { chooseLink() }
            ) { colors ->
                root.setBackgroundColor(colors[0])
                keyPanel.setAccent(colors[1])
                applySystemBarColor(colors[0])
            }
            root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(palettes[0][0])
                addView(surface, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                addView(keyPanel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(imeCatcher, LinearLayout.LayoutParams(1, 1))
            }
            applyWindowInsets()
            setContentView(root)
            surface.post { applySystemBarColor(palettes[0][0]) }

            try {
                val filter = IntentFilter(ACTION_USB_STATE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(usbReceiver, filter)
                }
                receiverRegistered = true
            } catch (_: Throwable) {
                // Reconnect loop continues polling even if the ROM blocks dynamic USB_STATE registration.
            }
            applyLink(savedLink())
            bridge.start()
        } catch (t: Throwable) {
            val tv = android.widget.TextView(this).apply {
                text = "Startup error:\n${t.javaClass.simpleName}: ${t.message}"
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0xFF111111.toInt())
                setPadding(48, 96, 48, 48)
            }
            setContentView(tv)
        }
    }

    private fun savedLink(): LinkConfig {
        val prefs = getSharedPreferences("link", MODE_PRIVATE)
        val mode = LinkMode.values().firstOrNull { it.name == prefs.getString("mode", null) } ?: LinkMode.USB
        return LinkConfig(
            mode,
            prefs.getString("host", "").orEmpty(),
            prefs.getString("pin", "").orEmpty(),
            prefs.getString("bt", "").orEmpty()
        )
    }

    private fun applyLink(config: LinkConfig) {
        getSharedPreferences("link", MODE_PRIVATE).edit()
            .putString("mode", config.mode.name)
            .putString("host", config.host)
            .putString("pin", config.pin)
            .putString("bt", config.btAddress)
            .apply()
        surface.setLinkLabel(config.mode.label)
        bridge.configure(config)
    }

    private fun chooseLink() {
        AlertDialog.Builder(this)
            .setTitle("Connect using")
            .setItems(arrayOf("USB", "Wi-Fi", "Bluetooth")) { _, which ->
                when (which) {
                    0 -> applyLink(savedLink().copy(mode = LinkMode.USB))
                    1 -> askWifi()
                    else -> askBluetooth()
                }
            }
            .show()
    }

    private fun askWifi() {
        val saved = savedLink()
        val pin = EditText(this).apply {
            hint = "6-digit PIN from the PC tray icon"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(6))
            setText(saved.pin)
        }
        val host = EditText(this).apply {
            hint = "PC IP address (empty = find automatically)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(saved.host)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(pin)
            addView(host)
        }
        AlertDialog.Builder(this)
            .setTitle("Wi-Fi")
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Connect") { _, _ ->
                applyLink(
                    saved.copy(
                        mode = LinkMode.WIFI,
                        pin = pin.text.toString().trim(),
                        host = host.text.toString().trim()
                    )
                )
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun askBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_BLUETOOTH)
            return
        }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val devices = if (adapter?.isEnabled == true) adapter.bondedDevices.toList() else emptyList()
        if (devices.isEmpty()) {
            Toast.makeText(this, "Turn on Bluetooth and pair your PC first.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Choose your PC")
            .setItems(devices.map { it.name ?: it.address }.toTypedArray()) { _, which ->
                applyLink(savedLink().copy(mode = LinkMode.BLUETOOTH, btAddress = devices[which].address))
            }
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            askBluetooth()
        }
    }

    private fun setKeyboardOpen(open: Boolean) {
        keyboardOpen = open
        keyPanel.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            imeCatcher.showKeyboard()
        } else {
            typist.clear()
            imeCatcher.hideKeyboard()
        }
    }

    /** Keeps the touchpad and PC keys above the phone keyboard (Android 15 is edge-to-edge). */
    @Suppress("DEPRECATION")
    private fun applyWindowInsets() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        window.setDecorFitsSystemWindows(false)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (keyboardOpen) setKeyboardOpen(false) else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        if (::bridge.isInitialized) bridge.nudge()
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        if (::bridge.isInitialized) bridge.close()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarColor(color: Int) {
        try {
            window.statusBarColor = color
            window.navigationBarColor = color
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && window.peekDecorView() != null) {
                window.insetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        } catch (_: Throwable) {
        }
    }
}

private class TouchSurface(
    context: Context,
    private val bridge: MouseBridge,
    private val onKeyboardToggle: () -> Unit,
    private val onLinkTapped: () -> Unit,
    private val onThemeChanged: (IntArray) -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var theme = 0
    private var connected = false

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longTriggered = false
    private var themeDotTouched = false
    private var keyboardTouched = false
    private var linkTouched = false
    private var linkLabel = LinkMode.USB.label
    private var maxFingers = 1
    private var previousCentroidX: Float? = null
    private var hWheelRemainder = 0f
    private var multiTouch = false
    private var twoFingerMoved = false
    private var draggingLeft = false
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var previousCentroidY: Float? = null
    private var moveRemainderX = 0f
    private var moveRemainderY = 0f
    private var wheelRemainder = 0f
    private var longPressTask: Runnable? = null

    init {
        isFocusable = true
        setBackgroundColor(palettes[theme][0])
    }

    fun setConnected(isConnected: Boolean) {
        if (connected != isConnected) {
            connected = isConnected
            invalidate()
        }
    }

    fun setLinkLabel(label: String) {
        linkLabel = label
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val colors = palettes[theme]
        canvas.drawColor(colors[0])

        val cx = width - 36f * density
        val cy = 40f * density
        val outerR = 19f * density
        val innerR = 5.2f * density

        drawKeyboardIcon(canvas, colors[1])

        paint.style = Paint.Style.FILL
        paint.color = colors[1]
        paint.alpha = 170
        paint.textSize = 14f * density
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("$linkLabel ▾", width / 2f, cy + 5f * density, paint)

        if (connected) {
            paint.style = Paint.Style.FILL
            paint.color = colors[1]
            paint.alpha = 42
            canvas.drawCircle(cx, cy, outerR, paint)
            paint.alpha = 255
            canvas.drawCircle(cx, cy, innerR, paint)
        } else {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.6f * density
            paint.color = colors[1]
            paint.alpha = 115
            canvas.drawCircle(cx, cy, innerR + 1.5f * density, paint)
            paint.style = Paint.Style.FILL
            paint.alpha = 18
            canvas.drawCircle(cx, cy, outerR, paint)
        }
    }

    private fun drawKeyboardIcon(canvas: Canvas, color: Int) {
        val left = 22f * density
        val top = 31f * density
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f * density
        paint.color = color
        paint.alpha = 170
        canvas.drawRoundRect(left, top, left + 28f * density, top + 18f * density, 3f * density, 3f * density, paint)
        paint.style = Paint.Style.FILL
        for (row in 0..1) {
            for (col in 0..3) {
                canvas.drawCircle(left + (5f + col * 6f) * density, top + (5f + row * 4f) * density, 1.1f * density, paint)
            }
        }
        canvas.drawRect(left + 8f * density, top + 13f * density, left + 20f * density, top + 14.6f * density, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                moved = false
                longTriggered = false
                multiTouch = false
                twoFingerMoved = false
                draggingLeft = false
                previousCentroidY = null
                moveRemainderX = 0f
                moveRemainderY = 0f
                wheelRemainder = 0f
                hWheelRemainder = 0f
                previousCentroidX = null
                maxFingers = 1

                themeDotTouched = event.x >= width - 76f * density && event.y <= 78f * density
                keyboardTouched = event.x <= 76f * density && event.y <= 78f * density
                linkTouched = abs(event.x - width / 2f) <= 48f * density && event.y <= 78f * density
                if (!themeDotTouched && !keyboardTouched && !linkTouched) {
                    val now = event.eventTime
                    val isQuickSecondTap =
                        (now - lastTapUpTime) <= DOUBLE_TAP_WINDOW_MS &&
                            hypot((event.x - lastTapX).toDouble(), (event.y - lastTapY).toDouble()) <= touchSlop * 4.5f

                    if (isQuickSecondTap) {
                        draggingLeft = true
                        bridge.setLeftButton(true)
                    } else {
                        val task = Runnable {
                            if (!moved && !multiTouch && !draggingLeft) {
                                longTriggered = true
                                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                bridge.click(BUTTON_RIGHT)
                            }
                        }
                        longPressTask = task
                        handler.postDelayed(task, longPressTimeout)
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelLongPressTask()
                if (draggingLeft) {
                    draggingLeft = false
                    bridge.setLeftButton(false)
                }
                multiTouch = true
                moved = true
                maxFingers = maxOf(maxFingers, event.pointerCount)
                previousCentroidX = centroidX(event)
                previousCentroidY = centroidY(event)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2 || multiTouch) {
                    cancelLongPressTask()
                    multiTouch = true
                    val currentX = centroidX(event)
                    val currentY = centroidY(event)
                    val previousX = previousCentroidX
                    val previousY = previousCentroidY
                    if (previousX != null && previousY != null && maxFingers == 2) {
                        val deltaX = currentX - previousX
                        val deltaY = previousY - currentY
                        if (maxOf(abs(deltaX), abs(deltaY)) > touchSlop * 0.2f) {
                            twoFingerMoved = true
                        }
                        // Scroll only along the dominant axis so vertical scrolling never drifts sideways.
                        if (abs(deltaY) >= abs(deltaX)) {
                            wheelRemainder += deltaY / (30f * density)
                        } else {
                            hWheelRemainder += deltaX / (30f * density)
                        }
                        val steps = wheelRemainder.toInt()
                        if (steps != 0) {
                            bridge.wheel(steps.coerceIn(-12, 12))
                            wheelRemainder -= steps
                        }
                        val sideSteps = hWheelRemainder.toInt()
                        if (sideSteps != 0) {
                            bridge.horizontalWheel(sideSteps.coerceIn(-12, 12))
                            hWheelRemainder -= sideSteps
                        }
                    }
                    previousCentroidX = currentX
                    previousCentroidY = currentY
                    return true
                }

                val dx = event.x - lastX
                val dy = event.y - lastY
                lastX = event.x
                lastY = event.y

                if (!moved && hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                    moved = true
                    cancelLongPressTask()
                }
                if (moved && !themeDotTouched && !keyboardTouched && !linkTouched && !longTriggered) {
                    moveRemainderX += dx * POINTER_GAIN
                    moveRemainderY += dy * POINTER_GAIN
                    val sendX = moveRemainderX.toInt()
                    val sendY = moveRemainderY.toInt()
                    if (sendX != 0 || sendY != 0) {
                        moveRemainderX -= sendX
                        moveRemainderY -= sendY
                        bridge.move(sendX, sendY)
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                previousCentroidX = null
                previousCentroidY = null
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelLongPressTask()
                if (draggingLeft) {
                    draggingLeft = false
                    bridge.setLeftButton(false)
                    lastTapUpTime = 0L
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    if (themeDotTouched && !moved) {
                        theme = (theme + 1) % palettes.size
                        setBackgroundColor(palettes[theme][0])
                        onThemeChanged(palettes[theme])
                        invalidate()
                    } else if (keyboardTouched && !moved) {
                        onKeyboardToggle()
                    } else if (linkTouched && !moved) {
                        onLinkTapped()
                    } else if (multiTouch && !twoFingerMoved && !themeDotTouched && !keyboardTouched && !linkTouched) {
                        bridge.click(if (maxFingers >= 3) BUTTON_MIDDLE else BUTTON_RIGHT)
                        lastTapUpTime = 0L
                    } else if (!moved && !multiTouch && !longTriggered && !themeDotTouched && !keyboardTouched && !linkTouched) {
                        bridge.click(BUTTON_LEFT)
                        lastTapUpTime = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                    }
                }
                themeDotTouched = false
                multiTouch = false
                twoFingerMoved = false
                previousCentroidY = null
                moveRemainderX = 0f
                moveRemainderY = 0f
                wheelRemainder = 0f
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun centroidX(event: MotionEvent): Float {
        var total = 0f
        for (i in 0 until event.pointerCount) total += event.getX(i)
        return total / event.pointerCount
    }

    private fun centroidY(event: MotionEvent): Float {
        var total = 0f
        for (i in 0 until event.pointerCount) total += event.getY(i)
        return total / event.pointerCount
    }

    private fun cancelLongPressTask() {
        longPressTask?.let(handler::removeCallbacks)
        longPressTask = null
    }
}
