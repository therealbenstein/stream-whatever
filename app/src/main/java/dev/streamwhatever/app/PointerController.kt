package dev.streamwhatever.app

import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pointer mode: the D-pad drives an on-screen cursor.
 *
 *  - Holding a direction accelerates the cursor; a quick tap nudges it a few pixels.
 *  - Pushing against a screen edge scrolls whatever is under the cursor (mouse wheel).
 *  - Select is a touch at the cursor. Holding Select while moving drags (seek bars, sliders).
 */
class PointerController(
    private val view: CursorView,
    private val synth: InputSynth,
    /** In-page hover fallback for WebViews that drop native hover events. Called at most ~12x/s. */
    private val onHover: (x: Float, y: Float) -> Unit,
) : Choreographer.FrameCallback {

    private val held = BooleanArray(4) // left, up, right, down
    private var heldSinceNanos = 0L
    private var lastFrameNanos = 0L
    private var looping = false
    private var active = false
    private var x = -1f
    private var y = -1f
    private var lastPageHoverAt = 0L

    private val hide = Runnable { if (!anyHeld() && !synth.isTouching) view.setShown(false) }

    fun start() {
        active = true
        if (view.width == 0) {
            view.post { if (active) start() }
            return
        }
        if (x < 0f) {
            x = view.width / 2f
            y = view.height / 2f
        }
        view.moveTo(x, y)
        wake()
        scheduleHide()
    }

    fun stop() {
        active = false
        releaseKeys()
        view.removeCallbacks(hide)
        view.setShown(false)
    }

    /** Forget held keys. Called when key-up events may be lost (dialog opens, app pauses). */
    fun releaseKeys() {
        held.fill(false)
        synth.touchCancel()
        view.setPressed2(false)
    }

    fun onKey(event: KeyEvent): Boolean {
        if (!active) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val index = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> 0
            KeyEvent.KEYCODE_DPAD_UP -> 1
            KeyEvent.KEYCODE_DPAD_RIGHT -> 2
            KeyEvent.KEYCODE_DPAD_DOWN -> 3
            else -> -1
        }
        if (index >= 0) {
            if (down) {
                if (!held[index]) {
                    if (!anyHeld()) heldSinceNanos = System.nanoTime()
                    held[index] = true
                    wake()
                    step(NUDGE_PX * dirX(), NUDGE_PX * dirY(), 0f)
                    startLoop()
                }
            } else {
                held[index] = false
                if (!anyHeld()) scheduleHide()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (down && event.repeatCount == 0) {
                wake()
                view.setPressed2(true)
                synth.touchDown(x, y)
            } else if (!down) {
                view.setPressed2(false)
                synth.touchUp(x, y)
                scheduleHide()
            }
            return true
        }
        return false
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!active || !anyHeld()) {
            looping = false
            return
        }
        val dt = min((frameTimeNanos - lastFrameNanos) / 1e9f, 0.05f).coerceAtLeast(0f)
        lastFrameNanos = frameTimeNanos
        val heldFor = (System.nanoTime() - heldSinceNanos) / 1e9f
        val ramp = min(1f, heldFor / RAMP_SECONDS)
        val speed = view.width * (MIN_SPEED + (MAX_SPEED - MIN_SPEED) * ramp * ramp)

        var dx = dirX()
        var dy = dirY()
        if (dx != 0f && dy != 0f) {
            val inv = 1f / sqrt(2f)
            dx *= inv
            dy *= inv
        }
        step(dx * speed * dt, dy * speed * dt, (WHEEL_MIN + (WHEEL_MAX - WHEEL_MIN) * ramp) * dt)
        Choreographer.getInstance().postFrameCallback(this)
    }

    /** Move by (dx, dy). Whatever part of the move runs off-screen becomes wheel scrolling. */
    private fun step(dx: Float, dy: Float, wheelTicks: Float) {
        val maxX = (view.width - 1).toFloat()
        val maxY = (view.height - 1).toFloat()
        val wantX = x + dx
        val wantY = y + dy
        val newX = wantX.coerceIn(0f, maxX)
        val newY = wantY.coerceIn(0f, maxY)

        if (wheelTicks > 0f) {
            val overX = wantX - newX
            val overY = wantY - newY
            if (overX != 0f || overY != 0f) {
                synth.wheel(
                    newX, newY,
                    if (overX > 0f) wheelTicks else if (overX < 0f) -wheelTicks else 0f,
                    if (overY > 0f) -wheelTicks else if (overY < 0f) wheelTicks else 0f,
                )
            }
        }

        if (newX == x && newY == y) return
        x = newX
        y = newY
        view.moveTo(x, y)
        if (synth.isTouching) {
            synth.touchMove(x, y)
        } else {
            synth.hover(x, y)
            val now = SystemClock.uptimeMillis()
            if (now - lastPageHoverAt >= PAGE_HOVER_MS) {
                lastPageHoverAt = now
                onHover(x, y)
            }
        }
    }

    private fun dirX() = (if (held[2]) 1f else 0f) - (if (held[0]) 1f else 0f)
    private fun dirY() = (if (held[3]) 1f else 0f) - (if (held[1]) 1f else 0f)
    private fun anyHeld() = held[0] || held[1] || held[2] || held[3]

    private fun startLoop() {
        if (looping) return
        looping = true
        lastFrameNanos = System.nanoTime()
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun wake() {
        view.removeCallbacks(hide)
        view.setShown(true)
    }

    private fun scheduleHide() {
        view.removeCallbacks(hide)
        view.postDelayed(hide, HIDE_AFTER_MS)
    }

    private companion object {
        const val NUDGE_PX = 4f
        const val RAMP_SECONDS = 0.9f
        const val MIN_SPEED = 0.10f     // screen widths per second when a key is first pressed
        const val MAX_SPEED = 0.70f     // ...and after RAMP_SECONDS of holding
        const val WHEEL_MIN = 4f        // wheel ticks per second at a screen edge
        const val WHEEL_MAX = 14f
        const val HIDE_AFTER_MS = 6000L
        const val PAGE_HOVER_MS = 80L
    }
}
