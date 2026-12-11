package expo.modules.actionrecorder

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration

internal class ManualGestureView(
    context: Context,
    private val canCapture: () -> Boolean,
    private val onFinished: (RecordedTouch?, Long) -> Unit,
) : View(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var start: TouchPoint? = null
    private var movedTooFar = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val point = TouchPoint(event.rawX, event.rawY)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                movedTooFar = false
                if (canCapture()) start = point
                else onFinished(null, event.downTime)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val origin = start ?: return true
                val dx = point.x - origin.x
                val dy = point.y - origin.y
                if (dx * dx + dy * dy > slop * slop) movedTooFar = true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val duration = (event.eventTime - event.downTime).coerceIn(1L, 250L)
                    val gesture = if (movedTooFar) null else RecordedTouch(listOf(origin), duration)
                    onFinished(gesture, event.downTime)
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> onFinished(null, event.downTime)
        }
        return true
    }

}
