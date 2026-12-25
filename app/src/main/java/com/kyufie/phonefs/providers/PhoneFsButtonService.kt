package com.kyufie.phonefs.providers

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/** Feeds hardware key events into [ButtonHub]. It reads no window content. */
class PhoneFsButtonService : AccessibilityService() {

    private val hub = ButtonHub.shared

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val button = Button.fromKeyCode(event.keyCode) ?: return false
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> hub.press(button)
            KeyEvent.ACTION_UP -> hub.release(button, event.eventTime - event.downTime)
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        hub.reset()
        return super.onUnbind(intent)
    }
}
