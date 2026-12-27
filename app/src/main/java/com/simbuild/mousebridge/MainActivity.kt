package com.simbuild.mousebridge

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.widget.ScrollView
import android.content.ClipboardManager
import android.app.AlertDialog
import android.app.Dialog
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot

private const val BUTTON_LEFT = 1
private const val BUTTON_RIGHT = 2
private const val BUTTON_MIDDLE = 4
private const val REQUEST_BLUETOOTH = 1
private const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
private const val DOUBLE_TAP_WINDOW_MS = 260L
private val SPEED_NAMES = arrayOf("Slow", "Normal", "Fast", "Very fast")
private val SPEED_GAINS = floatArrayOf(0.8f, 1.35f, 2.0f, 3.0f)

private data class Palette(val background: Int, val surface: Int, val text: Int, val muted: Int)

private val DARK = Palette(0xFF121212.toInt(), 0xFF232325.toInt(), 0xFFECECEC.toInt(), 0xFF8A8A8E.toInt())
private val LIGHT = Palette(0xFFF4F4F4.toInt(), 0xFFFFFFFF.toInt(), 0xFF1B1B1D.toInt(), 0xFF6B6B70.toInt())
private const val CONNECTED_GREEN = 0xFF3FB950.toInt()

/** Full-screen touchpad with one "More" bar for everything else. */
class MainActivity : Activity() {
    private lateinit var bridge: MouseBridge
    private lateinit var typist: Typist
    private lateinit var root: LinearLayout
    private lateinit var surface: TouchSurface
    private lateinit var keyPanel: KeyPanel
    private lateinit var mediaPanel: KeyPanel
    private lateinit var imeCatcher: ImeCatcher
    private lateinit var status: TextView
    private lateinit var more: TextView

    private var keyboardOpen = false
    private var connected = false
    private var pcName = ""
    private var receiverRegistered = false

    private val prefs by lazy { getSharedPreferences("bridge", MODE_PRIVATE) }
    private val dark get() = prefs.getBoolean("dark", true)
    private val palette get() = if (dark) DARK else LIGHT
    private val dialogTheme
        get() = if (dark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_STATE) bridge.nudge()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Use the camera-notch strip too, so the touchpad really is full screen.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        bridge = MouseBridge(
            context = applicationContext,
            onConnectionChanged = { value ->
                runOnUiThread {
                    connected = value
                    if (!value) pcName = ""
                    showStatus()
                }
            },
            onPcName = { name ->
                runOnUiThread {
                    pcName = name
                    showStatus()
                }
            },
            onProblem = { message -> runOnUiThread { toast(message) } }
        )
        typist = Typist(bridge)
        buildLayout()
        applyTheme()

        try {
            val filter = IntentFilter(ACTION_USB_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {
            // The reconnect loop keeps polling if a ROM blocks this registration.
        }
        bridge.configure(savedLink())
        bridge.start()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun buildLayout() {
        surface = TouchSurface(this, bridge)
        imeCatcher = ImeCatcher(this, typist)
        keyPanel = KeyPanel(this, typist).apply { visibility = View.GONE }
        mediaPanel = KeyPanel(this, typist, media = true).apply { visibility = View.GONE }
        applyPointerSettings()
        status = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, 0, 0)
        }
        more = TextView(this).apply {
            text = "More ⋯"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(20), 0, dp(20), 0)
            setOnClickListener { showMore() }
        }
        val bar = LinearLayout(this).apply {
            addView(status, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            addView(more, LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(surface, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(keyPanel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(mediaPanel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)))
            addView(imeCatcher, LinearLayout.LayoutParams(1, 1))
        }
        applyWindowInsets()
        setContentView(root)
    }

    private fun applyTheme() {
        val colors = palette
        root.setBackgroundColor(colors.background)
        surface.setColors(colors.background, colors.muted)
        keyPanel.setColors(colors.text, colors.surface)
        mediaPanel.setColors(colors.text, colors.surface)
        status.setTextColor(colors.muted)
        more.setTextColor(colors.text)
        showStatus()
        hideSystemBars()
    }

    private fun showStatus() {
        val mode = savedLink().mode.label
        status.text = if (connected) "●  ${pcName.ifBlank { "PC" }} · $mode" else "○  Not connected · $mode"
        status.setTextColor(if (connected) CONNECTED_GREEN else palette.muted)
        surface.setConnected(connected)
    }

    /** The touchpad gets the whole screen; swipe from an edge to see the system bars. */
    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    /** Keeps the PC keys above the phone keyboard. */
    @Suppress("DEPRECATION")
    private fun applyWindowInsets() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        window.setDecorFitsSystemWindows(false)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val used = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime()
            )
            view.setPadding(used.left, used.top, used.right, used.bottom)
            insets
        }
    }

    // ---------- "More" sheet ----------

    private fun showMore() {
        val colors = palette
        val sheet = Dialog(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            background = GradientDrawable().apply {
                setColor(colors.surface)
                cornerRadius = dp(20).toFloat()
            }
        }
        fun item(label: String, action: () -> Unit) {
            val row = TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(colors.text)
                setPadding(dp(24), dp(16), dp(24), dp(16))
                setOnClickListener {
                    sheet.dismiss()
                    action()
                }
            }
            list.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        item(if (keyboardOpen) "Hide keyboard" else "Keyboard") { setKeyboardOpen(!keyboardOpen) }
        item(if (mediaPanel.visibility == View.VISIBLE) "Hide media keys" else "Media & slides") { toggleMedia() }
        item("Send clipboard to PC") { root.postDelayed({ sendClipboard() }, 300) }
        item("Pointer speed") { chooseSpeed() }
        item(if (prefs.getBoolean("reverse", false)) "Scroll: reversed" else "Scroll: normal") {
            prefs.edit().putBoolean("reverse", !prefs.getBoolean("reverse", false)).apply()
            applyPointerSettings()
        }
        item("Choose PC / connection") { chooseLink() }
        item("Connection info") { showInfo() }
        item(if (dark) "Light theme" else "Dark theme") {
            prefs.edit().putBoolean("dark", !dark).apply()
            applyTheme()
        }
        sheet.setContentView(ScrollView(this).apply { addView(list) })
        sheet.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setGravity(Gravity.BOTTOM)
            setLayout(MATCH_PARENT, WRAP_CONTENT)
        }
        sheet.show()
    }

    private fun applyPointerSettings() {
        surface.pointerGain = SPEED_GAINS[prefs.getInt("speed", 1).coerceIn(0, SPEED_GAINS.lastIndex)]
        surface.scrollSign = if (prefs.getBoolean("reverse", false)) -1 else 1
    }

    private fun chooseSpeed() {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Pointer speed")
            .setSingleChoiceItems(SPEED_NAMES, prefs.getInt("speed", 1)) { dialog, which ->
                prefs.edit().putInt("speed", which).apply()
                applyPointerSettings()
                dialog.dismiss()
            }
            .show()
    }

    private fun toggleMedia() {
        val show = mediaPanel.visibility != View.VISIBLE
        if (show) setKeyboardOpen(false)
        mediaPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun sendClipboard() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        toast(
            when {
                text.isEmpty() -> "Nothing to send. Copy some text first."
                !bridge.sendClipboard(text) -> "Not connected."
                text.length > MAX_CLIPBOARD -> "Sent the first $MAX_CLIPBOARD characters. Paste on the PC."
                else -> "Sent. Paste on the PC with Ctrl+V."
            }
        )
    }

    private fun showInfo() {
        val link = savedLink()
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Connection info")
            .setMessage(
                "Status: ${if (connected) "Connected" else "Not connected"}\n" +
                    "PC: ${pcName.ifBlank { "—" }}\n" +
                    "Using: ${link.mode.label}" +
                    (if (link.mode == LinkMode.WIFI) " (encrypted)" else "") +
                    (if (link.mode == LinkMode.WIFI && link.host.isNotBlank()) "\nAddress: ${link.host}" else "")
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    // ---------- choosing a PC ----------

    private fun savedLink(): LinkConfig {
        fun text(key: String) = prefs.getString(key, "").orEmpty()
        val mode = LinkMode.values().firstOrNull { it.name == text("mode") } ?: LinkMode.USB
        return LinkConfig(mode, text("host"), text("key"), text("bt"), text("pc"))
    }

    private fun applyLink(config: LinkConfig) {
        prefs.edit()
            .putString("mode", config.mode.name)
            .putString("host", config.host)
            .putString("key", config.key)
            .putString("bt", config.btAddress)
            .putString("pc", config.pcName)
            .apply()
        pcName = ""
        connected = false
        showStatus()
        bridge.configure(config)
    }

    private fun chooseLink() {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Connect using")
            .setItems(arrayOf("USB cable", "Wi-Fi", "Bluetooth")) { _, which ->
                when (which) {
                    0 -> applyLink(savedLink().copy(mode = LinkMode.USB))
                    1 -> searchWifi()
                    else -> askBluetooth()
                }
            }
            .show()
    }

    private fun searchWifi() {
        toast("Searching for PCs…")
        Thread {
            val found = bridge.findPcs()
            runOnUiThread { if (!isFinishing && !isDestroyed) showPcs(found) }
        }.start()
    }

    private fun showPcs(found: List<Pc>) {
        val names = found.map { "${it.name}  (${it.address})" } + "Enter IP address…"
        AlertDialog.Builder(this, dialogTheme)
            .setTitle(if (found.isEmpty()) "No PC found" else "Choose your PC")
            .setItems(names.toTypedArray()) { _, which ->
                val pc = found.getOrNull(which)
                // Found PCs are remembered by name, because their IP address can change.
                if (pc != null) askKey(pc.name, "") else askAddress()
            }
            .show()
    }

    private fun askAddress() {
        ask("PC IP address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, savedLink().host, 64) {
            if (it.isNotBlank()) askKey("", it)
        }
    }

    private fun askKey(name: String, host: String) {
        val type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        ask("Wi-Fi key from the PC tray icon", type, savedLink().key, 24) { typed ->
            val key = normalizeKey(typed)
            if (key.length != 16) toast("The key has 16 characters.")
            else applyLink(savedLink().copy(mode = LinkMode.WIFI, host = host, key = key, pcName = name))
        }
    }

    private fun ask(title: String, type: Int, value: String, maxLength: Int, done: (String) -> Unit) {
        val builder = AlertDialog.Builder(this, dialogTheme)
        val input = EditText(builder.context).apply {
            inputType = type
            filters = arrayOf<InputFilter>(InputFilter.LengthFilter(maxLength))
            setText(value)
        }
        builder.setTitle(title)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> done(input.text.toString().trim()) }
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
            toast("Turn on Bluetooth and pair your PC first.")
            return
        }
        AlertDialog.Builder(this, dialogTheme)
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

    // ---------- keyboard and lifecycle ----------

    private fun setKeyboardOpen(open: Boolean) {
        keyboardOpen = open
        if (open) mediaPanel.visibility = View.GONE
        keyPanel.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            imeCatcher.showKeyboard()
        } else {
            typist.clear()
            imeCatcher.hideKeyboard()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (keyboardOpen) setKeyboardOpen(false) else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        bridge.nudge()
    }

    override fun onDestroy() {
        if (receiverRegistered) unregisterReceiver(usbReceiver)
        bridge.close()
        super.onDestroy()
    }
}

private class TouchSurface(
    context: Context,
    private val bridge: MouseBridge
) : View(context) {
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val handler = Handler(Looper.getMainLooper())
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    var pointerGain = SPEED_GAINS[1]
    var scrollSign = 1
    private var hintColor = 0
    private var connected = false

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var longTriggered = false
    private var maxFingers = 1
    private var multiTouch = false
    private var twoFingerMoved = false
    private var draggingLeft = false
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var previousCentroidX: Float? = null
    private var previousCentroidY: Float? = null
    private var moveRemainderX = 0f
    private var moveRemainderY = 0f
    private var wheelRemainder = 0f
    private var hWheelRemainder = 0f
    private var longPressTask: Runnable? = null

    fun setColors(background: Int, hint: Int) {
        hintColor = hint
        setBackgroundColor(background)
        invalidate()
    }

    fun setConnected(value: Boolean) {
        if (connected != value) {
            connected = value
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (connected) return // a connected touchpad is completely clean
        paint.color = hintColor
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 15f * density
        canvas.drawText("Not connected", width / 2f, height / 2f - 8f * density, paint)
        paint.textSize = 13f * density
        canvas.drawText("Tap More to choose your PC", width / 2f, height / 2f + 16f * density, paint)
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
                            bridge.wheel(steps.coerceIn(-12, 12) * scrollSign)
                            wheelRemainder -= steps
                        }
                        val sideSteps = hWheelRemainder.toInt()
                        if (sideSteps != 0) {
                            bridge.horizontalWheel(sideSteps.coerceIn(-12, 12) * scrollSign)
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
                if (moved && !longTriggered) {
                    moveRemainderX += dx * pointerGain
                    moveRemainderY += dy * pointerGain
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
                    if (multiTouch && !twoFingerMoved) {
                        bridge.click(if (maxFingers >= 3) BUTTON_MIDDLE else BUTTON_RIGHT)
                        lastTapUpTime = 0L
                    } else if (!moved && !multiTouch && !longTriggered) {
                        bridge.click(BUTTON_LEFT)
                        lastTapUpTime = event.eventTime
                        lastTapX = event.x
                        lastTapY = event.y
                    }
                }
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
