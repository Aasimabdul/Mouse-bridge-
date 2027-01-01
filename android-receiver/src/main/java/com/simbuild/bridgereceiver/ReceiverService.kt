package com.simbuild.bridgereceiver

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.Build
import android.view.accessibility.AccessibilityEvent

/**
 * Runs for as long as the user keeps it switched on in Accessibility settings,
 * including after a restart, so the network server lives here.
 */
class ReceiverService : AccessibilityService() {
    private var server: Server? = null
    private var input: InputInjector? = null

    override fun onServiceConnected() {
        val injector = InputInjector(this)
        input = injector
        server = Server(this, injector, PairPrompt(this)).also { it.start() }
        running = true
    }

    /** Android 13+ lets the service type like a real keyboard. */
    override fun onCreateInputMethod(): InputMethod {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) error("not available")
        return InputMethod(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stop()
        return false
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    private fun stop() {
        running = false
        server?.close()
        server = null
        input?.close()
        input = null
    }

    companion object {
        @Volatile var running = false
            private set
    }
}
