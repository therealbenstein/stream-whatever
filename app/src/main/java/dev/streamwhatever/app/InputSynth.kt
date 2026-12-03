package dev.streamwhatever.app

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View

/**
 * Synthesises touch, mouse-hover and mouse-wheel events and feeds them to the view that is
 * currently showing web content (the WebView, or its fullscreen video view).
 *
 * Going through native input instead of JS click() means clicks count as real user gestures and
 * also work inside cross-origin iframes, where injected script cannot reach.
 */
class InputSynth(private val target: () -> View) {

    private var downTime = 0L
    private var touchView: View? = null

    val width: Int get() = target().width
    val height: Int get() = target().height
    val isTouching: Boolean get() = touchView != null

    fun touchDown(x: Float, y: Float) {
        if (touchView != null) return
        val view = target()
        touchView = view
        downTime = SystemClock.uptimeMillis()
        sendTouch(view, MotionEvent.ACTION_DOWN, x, y)
    }

    fun touchMove(x: Float, y: Float) {
        touchView?.let { sendTouch(it, MotionEvent.ACTION_MOVE, x, y) }
    }

    fun touchUp(x: Float, y: Float) {
        val view = touchView ?: return
        sendTouch(view, MotionEvent.ACTION_UP, x, y)
        touchView = null
    }

    fun touchCancel() {
        val view = touchView ?: return
        sendTouch(view, MotionEvent.ACTION_CANCEL, 0f, 0f)
        touchView = null
    }

    fun tap(x: Float, y: Float) {
        if (touchView != null) return
        touchDown(x, y)
        target().postDelayed({ touchUp(x, y) }, TAP_MS)
    }

    /** Mouse move without buttons, so pages get :hover and mousemove (player controls, menus). */
    fun hover(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val event = obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, x, y, mouse = true)
        target().dispatchGenericMotionEvent(event)
        event.recycle()
    }

    /** Mouse wheel at (x, y). Positive [vertical] scrolls up, positive [horizontal] scrolls right. */
    fun wheel(x: Float, y: Float, horizontal: Float, vertical: Float) {
        val now = SystemClock.uptimeMillis()
        val event = obtain(now, now, MotionEvent.ACTION_SCROLL, x, y, mouse = true, horizontal, vertical)
        target().dispatchGenericMotionEvent(event)
        event.recycle()
    }

    private fun sendTouch(view: View, action: Int, x: Float, y: Float) {
        val event = obtain(downTime, SystemClock.uptimeMillis(), action, x, y, mouse = false)
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    private fun obtain(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
        mouse: Boolean,
        hScroll: Float = 0f,
        vScroll: Float = 0f,
    ): MotionEvent {
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = if (mouse) MotionEvent.TOOL_TYPE_MOUSE else MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (mouse) 0f else 1f
            size = 1f
            if (hScroll != 0f) setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
            if (vScroll != 0f) setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
        }
        val source = if (mouse) InputDevice.SOURCE_MOUSE else InputDevice.SOURCE_TOUCHSCREEN
        return MotionEvent.obtain(
            downTime, eventTime, action, 1, arrayOf(props), arrayOf(coords),
            0, 0, 1f, 1f, if (mouse) mouseDeviceId else touchDeviceId, 0, source, 0,
        )
    }

    // Attribute events to a real input device of the right kind when the box has one (Fire TVs
    // expose a virtual mouse and touch device). Newer WebViews look the device up and can drop
    // pointer events whose device id resolves to nothing.
    private val mouseDeviceId by lazy { findDevice(InputDevice.SOURCE_MOUSE) }
    private val touchDeviceId by lazy { findDevice(InputDevice.SOURCE_TOUCHSCREEN) }

    private fun findDevice(source: Int): Int {
        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            if (!device.isVirtual && device.supportsSource(source)) return id
        }
        return 0
    }

    private companion object {
        const val TAP_MS = 60L
    }
}
