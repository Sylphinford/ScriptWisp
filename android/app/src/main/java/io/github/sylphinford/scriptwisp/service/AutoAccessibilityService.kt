package io.github.sylphinford.scriptwisp.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 执行引擎唯一的系统能力来源：读节点树、手势注入、全局动作、截图。 */
class AutoAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        android.util.Log.i("ScriptWisp", "a11y connected, instance=${instance != null}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) instance = null
    }

    /** 单击 / 长按 / 按住：坐标注入，游戏内同样生效 */
    fun tapAt(x: Float, y: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 1f, y + 1f)
        }
        val duration = durationMs.coerceIn(30L, 60000L)
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        return dispatchAndWait(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val duration = durationMs.coerceIn(50L, 60000L)
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        return dispatchAndWait(GestureDescription.Builder().addStroke(stroke).build())
    }

    private fun dispatchAndWait(gesture: GestureDescription, timeoutMs: Long = 15000L): Boolean {
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok.set(true)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                latch.countDown()
            }
        }
        if (!dispatchGesture(gesture, callback, null)) return false
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return ok.get()
    }

    companion object {
        @Volatile
        var instance: AutoAccessibilityService? = null
            private set
    }
}
