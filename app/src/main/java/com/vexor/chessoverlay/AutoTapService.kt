package com.vexor.chessoverlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class AutoTapService : AccessibilityService() {

    companion object {
        @Volatile var instance: AutoTapService? = null
        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // not used; we only perform gestures on demand
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /** Nothing may be tapped while another app is in front: this is the only gate every gesture passes. */
    private fun foregroundPkg(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (t: Throwable) { null }

    fun tap(x: Float, y: Float, durationMs: Long = 80L, callback: ((Boolean) -> Unit)? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            callback?.invoke(false)
            return
        }
        val fg = foregroundPkg()
        if (fg != null && fg != "com.chess") {
            android.util.Log.w("VEXOR", "tap refused: " + fg + " is in front")
            callback?.invoke(false)
            return
        }
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { callback?.invoke(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { callback?.invoke(false) }
        }, null)
    }

    fun tapMove(fromX: Float, fromY: Float, toX: Float, toY: Float, delayMs: Long = 180L, callback: ((Boolean) -> Unit)? = null) {
        tap(fromX, fromY, 70L) { ok1 ->
            if (!ok1) { callback?.invoke(false); return@tap }
            android.os.Handler(mainLooper).postDelayed({
                tap(toX, toY, 70L) { ok2 -> callback?.invoke(ok2) }
            }, delayMs)
        }
    }
}
