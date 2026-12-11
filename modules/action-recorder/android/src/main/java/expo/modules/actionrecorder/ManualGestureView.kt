package expo.modules.actionrecorder

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

internal class ManualGestureView(
    context: Context,
    private val scroll: Boolean,
    private val canCapture: () -> Boolean,
    private val onFinished: (RecordedTouch?, Long) -> Unit,
) : View(context) {
    private val points = mutableListOf<TouchPoint>()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var moved = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val point = TouchPoint(event.rawX, event.rawY)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canCapture()) onFinished(null, event.downTime)
                else points.add(point)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (points.isEmpty()) return true
                val offsetX = point.x - event.x
                val offsetY = point.y - event.y
                for (index in 0 until event.historySize) {
                    append(TouchPoint(event.getHistoricalX(index) + offsetX, event.getHistoricalY(index) + offsetY))
                }
                append(point)
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val duration = (event.eventTime - event.downTime).coerceAtLeast(1L)
                    val gesture = when {
                        scroll && moved -> RecordedTouch(points.toList(), duration)
                        !scroll && !moved -> RecordedTouch(listOf(points.first()), duration.coerceAtMost(250L))
                        else -> null
                    }
                    onFinished(gesture, event.downTime)
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> onFinished(null, event.downTime)
        }
        return true
    }

    private fun append(point: TouchPoint) {
        val start = points.first()
        val dx = point.x - start.x
        val dy = point.y - start.y
        if (dx * dx + dy * dy > slop * slop) moved = true
        if (!scroll || points.last() == point) return
        // Bound storage while preserving the beginning and newest end of longer swipes.
        if (points.size >= 256) {
            for (index in points.lastIndex - 1 downTo 1 step 2) points.removeAt(index)
        }
        points.add(point)
    }
}
