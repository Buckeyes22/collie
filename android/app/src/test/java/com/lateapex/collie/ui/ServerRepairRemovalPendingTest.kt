package com.lateapex.collie.ui

import android.os.Looper
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.SavedPairingCompositionApplication
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** Re-pair result remains usable while exact old local cleanup is explicitly retryable. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ServerRepairRemovalPendingTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    private var controller: ActivityController<ServerPairingActivity>? = null

    @After fun closeFixture() {
        app.container.serverRemovalCoordinator.beforeCleanupForTesting = {}
        controller?.let { runCatching { it.pause().stop().destroy() } }
        app.https.close()
    }

    @Test fun actualRepairShowsNewSavedResultAndOldCleanupQualifierThenRetriesLocally() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val navigation = graph.dashboardNavigation.capture()
        val endpoint = app.https.endpoints.single { it.identity.id == "server-a" }
        endpoint.success("""{"token":"repaired-fixture-token","label":"repaired phone"}""")
        endpoint.success(endpoint.snapshotResponse())
        graph.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
            if (step == "pane-pins") error("Controlled previous-owner cleanup interruption")
        }

        val intent = ServerPairingActivity.repairIntent(
            app,
            original.serverId,
            navigation.revision,
            original.credentialRevision,
            original.credentialIncarnationId,
        )
        val pairing = Robolectric.buildActivity(ServerPairingActivity::class.java, intent).setup().also { controller = it }
        val activity = pairing.get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        content.findViewWithTag<EditText>("device-label").setText("repaired phone")
        content.findViewWithTag<EditText>("pairing-code").setText("fixture-code")
        assertTrue(content.findViewWithTag<android.view.View>("submit").performClick())

        awaitMain { shadowOf(activity).resultIntent != null }
        val current = requireNotNull(graph.serverRegistry.find(original.serverId))
        val result = requireNotNull(ServerPairingActivity.parseResult(shadowOf(activity).resultIntent))
        assertEquals(original.serverId, current.serverId)
        assertEquals(original.normalizedBaseUrl, current.normalizedBaseUrl)
        assertEquals(original.serverId, result.serverId)
        assertEquals(current.credentialIncarnationId, result.credentialIncarnation)
        assertNotEquals(original.credentialIncarnationId, result.credentialIncarnation)
        val status = content.findViewWithTag<TextView>("status").text.toString()
        assertTrue("The native form keeps its verified saved result visible", status.contains("saved", ignoreCase = true))
        assertTrue("The native form explains previous local cleanup", status.contains(
            activity.getString(R.string.ms030_repair_cleanup_qualifier),
        ))

        val pending = graph.serverRemovalCoordinator.pending().single()
        assertEquals("repair", pending.kind)
        assertEquals(original.serverId, pending.serverId)
        val receipt = graph.serverRegistry.removalReceipts().single { it.operationId == pending.operationId }
        assertEquals(original.serverId, receipt.id)
        assertEquals("repair", receipt.kind)
        assertFalse("The injected pane-pin cleanup boundary remains durably unacknowledged",
            "pane-pins" in receipt.completedSteps)
        graph.serverRemovalCoordinator.beforeCleanupForTesting = {}
        val retried = graph.serverRemovalCoordinator.retry(pending.operationId)
        assertTrue(retried.toString(), retried is com.lateapex.collie.data.SavedServerRemovalResult.Completed)
        assertTrue((retried as com.lateapex.collie.data.SavedServerRemovalResult.Completed).status.complete)
        assertSame(current.connection, graph.serverRegistry.find(original.serverId)?.connection)
        assertEquals(current.credentialIncarnationId, graph.serverRegistry.find(original.serverId)?.credentialIncarnationId)

        assertEquals("PAIR plus one original saved-owner verification only", 2, endpoint.server.requestCount)
        val pair = requireNotNull(endpoint.takeRequest())
        val verification = requireNotNull(endpoint.takeRequest())
        assertEquals(endpoint.identity.mount + "api/pair", pair.url.encodedPath)
        assertEquals("POST", pair.method)
        assertEquals(endpoint.identity.mount + "api/snapshot", verification.url.encodedPath)
        assertEquals("GET", verification.method)
        assertNull(endpoint.takeRequest(10, TimeUnit.MILLISECONDS))
        assertEquals(0, app.https.endpoints.filterNot { it === endpoint }.sumOf { it.server.requestCount })
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Actual re-pair Activity/controller, registry, verification and form settle", condition())
    }
}
