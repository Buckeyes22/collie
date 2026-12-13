package com.lateapex.collie.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout

/** Keeps short workspace actions readable when the window or scaled text is constrained. */
internal object WorkspaceControlLayout {
    fun isCompact(context: Context): Boolean = isCompact(
        context.resources.configuration.screenWidthDp,
        context.resources.configuration.fontScale,
    )

    fun isCompact(screenWidthDp: Int, fontScale: Float): Boolean = screenWidthDp <= 360 || fontScale >= 1.3f

    fun columns(context: Context): Int = columns(
        context.resources.configuration.screenWidthDp,
        context.resources.configuration.fontScale,
    )

    fun columns(screenWidthDp: Int, fontScale: Float): Int = when {
        fontScale >= 1.8f -> 1
        isCompact(screenWidthDp, fontScale) -> 2
        else -> Int.MAX_VALUE
    }

    fun rows(context: Context, controls: List<View>): LinearLayout = rows(context, controls, columns(context))

    fun rows(context: Context, controls: List<View>, columns: Int): LinearLayout {
        val group = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        controls.chunked(if (columns == Int.MAX_VALUE) controls.size.coerceAtLeast(1) else columns).forEach { lineControls ->
            val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            lineControls.forEachIndexed { index, control ->
                val params = if (lineControls.size == 1) {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                } else {
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                if (index > 0) params.marginStart = (4 * context.resources.displayMetrics.density).toInt()
                line.addView(control, params)
            }
            group.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return group
    }
}
