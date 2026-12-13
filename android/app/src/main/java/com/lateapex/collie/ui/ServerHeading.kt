package com.lateapex.collie.ui

import android.text.TextUtils
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/** Long mounted origins must leave room for content and actions at large font sizes. */
internal fun TextView.serverHeading(title: String, owner: String?) {
    val config = resources.configuration
    val compact = config.fontScale >= 1.3f || config.screenWidthDp < 360
    text = listOfNotNull(title, owner).joinToString(" · ")
    maxLines = if (compact) 2 else 3
    ellipsize = TextUtils.TruncateAt.END
    tooltipText = text
    isAccessibilityHeading = true
}

/** Keep the title above the controls when the trailing action would consume its column. */
internal fun LinearLayout.stackCrowdedHeader() {
    val config = resources.configuration
    if (config.fontScale < 1.3f && config.screenWidthDp >= 360) return
    val heading = getChildAt(1)
    removeView(heading)
    val controls = LinearLayout(context).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL
    }
    while (childCount > 0) {
        val action = getChildAt(0)
        removeView(action)
        if (controls.childCount > 0) {
            controls.addView(android.view.View(context), LinearLayout.LayoutParams(0, 1, 1f))
        }
        controls.addView(action, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (action is android.widget.ImageButton) {
                width = resources.getDimensionPixelSize(com.lateapex.collie.R.dimen.collie_touch_target)
                height = width
            }
        })
    }
    orientation = LinearLayout.VERTICAL
    addView(heading, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
}
