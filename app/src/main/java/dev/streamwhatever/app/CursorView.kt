package dev.streamwhatever.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Full-screen transparent overlay that draws the pointer-mode cursor. Never takes input. */
class CursorView(context: Context) : View(context) {

    private val scale = resources.displayMetrics.density * 1.5f

    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, 20f)
        lineTo(5.2f, 15.4f)
        lineTo(8.8f, 23.2f)
        lineTo(12.2f, 21.6f)
        lineTo(8.7f, 14f)
        lineTo(15.4f, 14f)
        close()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        strokeJoin = Paint.Join.ROUND
    }

    private var cursorX = 0f
    private var cursorY = 0f
    private var shown = false
    private var pressed = false

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun moveTo(x: Float, y: Float) {
        cursorX = x
        cursorY = y
        if (shown) invalidate()
    }

    fun setShown(value: Boolean) {
        if (shown == value) return
        shown = value
        invalidate()
    }

    fun setPressed2(value: Boolean) {
        if (pressed == value) return
        pressed = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown) return
        canvas.save()
        canvas.translate(cursorX, cursorY)
        val s = if (pressed) scale * 0.85f else scale
        canvas.scale(s, s)
        canvas.drawPath(arrow, fill)
        canvas.drawPath(arrow, outline)
        canvas.restore()
    }
}
