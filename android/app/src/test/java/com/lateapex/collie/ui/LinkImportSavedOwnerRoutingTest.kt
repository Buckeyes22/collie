package com.lateapex.collie.ui

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.AgentFixtureCipher
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID

/** External mounted links resolve to their exact saved identity before the review is shown. */
@RunWith(RobolectricTestRunner::class)
class LinkImportSavedOwnerRoutingTest {
    private val app get() = ApplicationProvider.getApplicationContext<CollieApplication>()

    @Test fun sameHostDifferentMountsResolveTheirMatchingSavedOwnersRegardlessOfDashboardSelection() {
        val host = "links-${UUID.randomUUID()}.example"
        val a = insert("https://$host/alpha/collie/", "Alpha")
        val b = insert("https://$host/beta/collie/", "Beta")
        // The selected B endpoint is not authority for the imported URL's exact saved A mount.
        val selected = app.container.dashboardNavigation.select(
            app.container.dashboardNavigation.capture().revision,
            com.lateapex.collie.domain.DashboardSelection.OneServer(b),
        )
        assertTrue(selected is com.lateapex.collie.data.NavigationMutationResult.Committed)
        val navigationBefore = app.container.dashboardNavigation.capture()

        val candidateA = LinkImportCoordinator.parseExternal("https://$host/alpha/collie/pane/shared-pane?h=peer&s=work")
        val candidateB = LinkImportCoordinator.parseExternal("https://$host/beta/collie/pane/shared-pane?h=peer&s=work")
        assertNotNull(candidateA)
        assertNotNull(candidateB)
        assertEquals("https://$host/alpha/collie/", candidateA!!.origin.value)
        assertEquals("https://$host/beta/collie/", candidateB!!.origin.value)

        val dispatch = Robolectric.buildActivity(OpenLinkActivity::class.java, Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://$host/alpha/collie/pane/shared-pane?h=peer&s=work"),
        )).create()
        val previewIntent = shadowOf(dispatch.get()).nextStartedActivity
        assertEquals(LinkImportActivity::class.java.name, previewIntent.component?.className)
        assertEquals("External URL content crosses only as an opaque preview ID",
            setOf(LinkImportHandoff.EXTRA_ID), previewIntent.extras?.keySet())
        assertEquals(null, previewIntent.data)
        val preview = Robolectric.buildActivity(LinkImportActivity::class.java, previewIntent).create().start().resume()
        val previewActivity = preview.get()
        val previewStatus = previewActivity.findViewById<android.widget.TextView>(R.id.link_import_status).text.toString()
        assertTrue("Saved owner name is visible in the reviewed destination", previewStatus.contains("Alpha"))
        assertTrue("Exact normalized mounted endpoint is visible in the review", previewStatus.contains("https://$host/alpha/collie/"))
        assertTrue("The saved destination requires the explicit review Continue action",
            previewActivity.findViewById<android.view.View>(R.id.link_import_continue).isEnabled)

        val activity = Robolectric.buildActivity(LinkImportActivity::class.java).create().get()
        val ownerA = requireNotNull(LinkImportOwner.captureFor(app, candidateA, activity))
        val ownerB = requireNotNull(LinkImportOwner.captureFor(app, candidateB, activity))
        try {
            assertEquals(a, ownerA.serverId)
            assertEquals(b, ownerB.serverId)
            assertEquals("Alpha", ownerA.displayName)
            assertEquals("Beta", ownerB.displayName)
            assertTrue("Each original saved owner remains exact before preview", ownerA.current(app))
            assertTrue("Each original saved owner remains exact before preview", ownerB.current(app))
        } finally {
            ownerA.release()
            ownerB.release()
            preview.pause().stop().destroy()
            dispatch.destroy()
            activity.finish()
            assertEquals(navigationBefore, app.container.dashboardNavigation.capture())
        }
    }

    private fun insert(endpoint: String, name: String): ServerId {
        val connection = Connection(app.container.originValidator.requireValid(endpoint), "fixture", "$name-controlled-token")
        val id = ServerId.random()
        val result = app.container.serverRegistry.insert(SavedServer(id, name, connection))
        assertTrue("Saved fixture commits", result is RegistryMutationResult.Committed)
        return id
    }
}
