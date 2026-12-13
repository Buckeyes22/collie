package com.lateapex.collie.ui

import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.network.UnavailableFixtureApi
import com.lateapex.collie.domain.Scope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DurableChatResponsiveLayoutTest {
    private lateinit var fixture: LegacyActivityFixture

    @Before fun installActivityDestination() {
        fixture = LegacyActivityFixture(ApplicationProvider.getApplicationContext<CollieApplication>())
    }

    @After fun closeActivityDestination() { fixture.close() }

    @Test
    fun narrowLargeTextKeepsDurableChatTitleAndComposerActionsInsideTheViewport() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        val address = PaneAddress(Scope(), "w1:p1")
        val connection = Connection(CollieOrigin("https://chat.fixture.invalid/"), "Chat fixture", "fixture-token")
        val owner = LegacyFixtureDependencies.captureOwner(app.container, connection, UnavailableFixtureApi)
        val target = NavigationTarget(NavigationTargetKind.PANE, address.scope, subjectId = address.paneId)
        val intent = owner.envelope(target).putOn(DurableChatActivity.intent(app, address, "Fixture conversation"))
        val controller = Robolectric.buildActivity(DurableChatActivity::class.java, intent).create()
        val activity = controller.get()
        try {
            activity.configureResponsiveChatLayout(widthDp = 320, fontScale = 2f)
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            val title = root.descendants.filterIsInstance<TextView>()
                .first { it.contentDescription?.toString()?.contains("Fixture conversation") == true }
            val composer = root.descendants.filterIsInstance<EditText>().single()
            val buttons = root.descendants.filterIsInstance<TextView>().filter {
                it.text.toString() in setOf(activity.getString(R.string.durable_chat_send), activity.getString(R.string.durable_chat_stop))
            }.toList()
            val row = buttons.first().parent as LinearLayout

            assertEquals(2, title.maxLines)
            assertTrue(title.contentDescription.toString().contains("Fixture conversation"))
            assertEquals(3, composer.maxLines)
            assertEquals(LinearLayout.VERTICAL, row.orientation)
            assertEquals(2, buttons.size)
            buttons.forEach { assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, it.layoutParams.width) }

            activity.configureResponsiveChatLayout(widthDp = 400, fontScale = 1f)
            assertEquals(LinearLayout.HORIZONTAL, row.orientation)
            assertEquals(5, composer.maxLines)
            buttons.forEach { assertEquals(0, it.layoutParams.width) }
        } finally {
            controller.destroy()
        }
    }
}
