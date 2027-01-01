package com.simbuild.bridgereceiver

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** "Allow this phone?" drawn over whatever is on screen. */
internal class PairPrompt(private val service: AccessibilityService) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var waiting: CountDownLatch? = null

    /** Blocks the calling (network) thread until the person answers; silence means no. */
    fun ask(phone: String): Boolean {
        val latch = CountDownLatch(1)
        waiting = latch
        var allowed = false
        var view: View? = null
        val windows = service.getSystemService(WindowManager::class.java)
        main.post {
            val box = build(phone) { yes ->
                allowed = yes
                latch.countDown()
            }
            view = box
            windows.addView(box, WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, 0, PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.CENTER })
        }
        latch.await(55, TimeUnit.SECONDS)
        main.post { view?.let { runCatching { windows.removeView(it) } } }
        return allowed
    }

    fun cancel() {
        waiting?.countDown()
    }

    private fun build(phone: String, answer: (Boolean) -> Unit): View {
        val density = service.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        return LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(12))
            background = GradientDrawable().apply {
                setColor(0xFF232325.toInt())
                cornerRadius = 20 * density
            }
            addView(TextView(service).apply {
                text = "Allow \"$phone\" to control this device?"
                textSize = 18f
                setTextColor(0xFFECECEC.toInt())
                maxWidth = dp(300)
            })
            addView(LinearLayout(service).apply {
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
                addView(Button(service).apply {
                    text = "No"
                    setOnClickListener { answer(false) }
                })
                val yes = Button(service).apply {
                    text = "Allow"
                    setOnClickListener { answer(true) }
                }
                addView(yes)
                yes.post {
                    val at = IntArray(2).also(yes::getLocationOnScreen)
                    Log.i("BridgeReceiver", "allow-button ${at[0] + yes.width / 2} ${at[1] + yes.height / 2}")
                }
            })
        }
    }
}
