package com.lateapex.collie.ui

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View

/** Send a complete two-finger contact sequence to the view's real ScaleGestureDetector. */
internal fun View.pinchForTest(expand: Boolean = true) {
    require(width > 0 && height > 0)
    val downTime = SystemClock.uptimeMillis()
    val fingers = Array(2) { index ->
        MotionEvent.PointerProperties().apply {
            id = index
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
    }
    val positions = Array(2) { MotionEvent.PointerCoords().apply {
        y = height / 2f
        pressure = 1f
        size = 1f
    } }
    var time = downTime
    fun send(action: Int, count: Int, radius: Float) {
        positions[0].x = width * (.5f - radius)
        positions[1].x = width * (.5f + radius)
        val event = MotionEvent.obtain(downTime, time, action, count, fingers, positions,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(dispatchTouchEvent(event)) { "Unconsumed pinch event " + event.actionMasked } }
        finally { event.recycle() }
        time += 32L
    }
    val radii = listOf(.10f, .18f, .25f, .34f, .44f).let { if (expand) it else it.reversed() }
    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
    send(MotionEvent.ACTION_DOWN, 1, radii.first())
    send(MotionEvent.ACTION_POINTER_DOWN or second, 2, radii.first())
    radii.drop(1).forEach { send(MotionEvent.ACTION_MOVE, 2, it) }
    // Exercise lifting either finger. A stationary MOVE on the remaining pointer must
    // not translate the image by the distance travelled during the two-finger gesture.
    send(MotionEvent.ACTION_POINTER_UP or (if (expand) second else 0), 2, radii.last())
    if (!expand) fingers[0].id = 1
    val remaining = if (expand) radii.last() else -radii.last()
    send(MotionEvent.ACTION_MOVE, 1, remaining)
    send(MotionEvent.ACTION_UP, 1, remaining)
}
