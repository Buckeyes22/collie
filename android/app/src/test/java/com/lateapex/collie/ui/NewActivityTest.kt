package com.lateapex.collie.ui

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NewActivityTest {
    @Test
    fun disconnectedScreenShowsScopedMachineChoiceAndKeepsLaunchDisabled() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val requestedScope = Scope(host = "build-machine", session = "review")
        val intent = NewActivity.intent(context, requestedScope)
        val controller = Robolectric.buildActivity(NewActivity::class.java, intent).create().start().resume()
        try {
            val activity = controller.get()
            val destination = ActivityServerDestination.retain(activity, (activity.application as CollieApplication).container)
            assertFalse("An ownerless New route cannot create a server lane", destination.hasLane)
            assertFalse(destination.available)
            assertNull(destination.target)
            assertTrue(visibleText(activity.window.decorView).contains(activity.getString(R.string.server_destination_unavailable)))
            assertNull("No launch action is rendered without an admitted saved owner",
                findTextView(activity.window.decorView, activity.getString(R.string.new_start)))
            assertEquals("The requested host remains explicit in the raw route", "build-machine", intent.getStringExtra("host"))
            assertEquals("The requested session remains explicit in the raw route", "review", intent.getStringExtra("session"))
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun newScreenIntentCarriesMachineAndSessionWithoutWideningScope() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val requestedScope = Scope(host = "build-machine", session = "review")
        val intent = NewActivity.intent(context, requestedScope)
        assertEquals("build-machine", intent.getStringExtra("host"))
        assertEquals("review", intent.getStringExtra("session"))
        assertEquals(setOf("host", "session"), intent.extras?.keySet())
    }

    private fun visibleText(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { visibleText(view.getChildAt(it)) }
        else -> ""
    }

    private fun findTextView(view: View, text: String): TextView? = when (view) {
        is TextView -> view.takeIf { it.text.toString() == text }
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findTextView(view.getChildAt(it), text) }
        else -> null
    }
}
