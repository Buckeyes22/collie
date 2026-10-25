package com.lateapex.collie.ui

import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.R
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** Real Ready DashboardActivity/picker flow preserves an offline selection and each saved inner scope. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OfflineSelectedServerRestorationTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()

    @After fun closeEndpoints() { app.https.close() }

    @Test fun offlineBSelectionAndCredentialsSurviveFailureAndFreshABRestoration() {
        val graph = app.container
        assertTrue("This exercises the actual post-bootstrap Ready graph", graph.savedServerManagementEnabled)
        val endpointA = app.https.endpoints[0]
        val endpointB = app.https.endpoints[1]
        assertEquals("The fixture deliberately gives both mounts the same HTTPS host",
            Uri.parse(endpointA.baseUrl).host, Uri.parse(endpointB.baseUrl).host)
        assertNotEquals(Uri.parse(endpointA.baseUrl).path, Uri.parse(endpointB.baseUrl).path)
        assertEquals("The two owners expose equal inner pane IDs", endpointA.identity.paneId, endpointB.identity.paneId)
        assertEquals("The two owners expose equal inner session IDs", endpointA.identity.sessionId, endpointB.identity.sessionId)

        val registry = graph.serverRegistry
        val a = registry.capture().records.single()
        val bId = ServerId.random()
        val bOrigin = OriginValidator().requireValid(endpointB.baseUrl)
        val bInsert = registry.insert(SavedServer(
            bId,
            "Offline B",
            Connection(bOrigin, "B device", "fixture-token-b"),
            sortOrder = registry.capture().records.size,
        )) as RegistryMutationResult.Committed
        val b = requireNotNull(bInsert.capture.find(bId))
        val scopeA = Scope(host = endpointA.identity.id, session = endpointA.identity.sessionId)
        val scopeB = Scope(host = endpointB.identity.id, session = endpointB.identity.sessionId)
        var nav = graph.dashboardNavigation.capture()
        if (nav.selection != DashboardSelection.OneServer(a.serverId)) {
            nav = (graph.dashboardNavigation.select(nav.revision, DashboardSelection.OneServer(a.serverId))
                as NavigationMutationResult.Committed).capture
        }
        nav = (graph.dashboardNavigation.rememberScope(nav.revision, a.serverId, scopeA)
            as NavigationMutationResult.Committed).capture
        nav = (graph.dashboardNavigation.rememberScope(nav.revision, bId, scopeB)
            as NavigationMutationResult.Committed).capture
        assertEquals(scopeA, nav.scopes[a.serverId])
        assertEquals(scopeB, nav.scopes[bId])

        val activities = mutableListOf<ActivityController<DashboardActivity>>()
        try {
            enqueueOfflineScopeRead(endpointA)
            val startA = dashboardIntent(a, scopeA)
            val aController = Robolectric.buildActivity(DashboardActivity::class.java, startA).setup()
            activities += aController
            awaitOfflineAndConfig(aController.get(), endpointA)
            assertDashboardOwner(aController.get(), a, scopeA)
            // Drain the first A presentation before a later A recreation can add requests to the
            // same HTTPS server's request queue.
            assertSnapshotWasRequestedWith(endpointA.server, scopeA, endpointA.identity.token)

            // Use the actual DashboardActivity server picker to commit B as the outer selection.
            DashboardActivity::class.java.getDeclaredMethod("openServerPicker").apply { isAccessible = true }
                .invoke(aController.get())
            shadowOf(Looper.getMainLooper()).idle()
            val picker = DashboardActivity::class.java.getDeclaredField("serverPicker").apply { isAccessible = true }
                .get(aController.get()) ?: throw AssertionError("The production picker should be attached")
            val rows = picker.javaClass.getDeclaredField("activeRows").apply { isAccessible = true }
                .get(picker) as ViewGroup
            val bRow = findView(rows) { view ->
                view.isClickable && view.contentDescription?.toString()?.contains("Offline B") == true
            } ?: throw AssertionError("The real saved-server picker must render B")
            assertTrue(bRow.performClick())
            var startedB: Intent? = null
            await {
                if (startedB == null) startedB = shadowOf(aController.get()).nextStartedActivity
                aController.get().isFinishing &&
                    graph.dashboardNavigation.capture().selection == DashboardSelection.OneServer(bId) &&
                    startedB != null
            }
            val bIntent = requireNotNull(startedB)
            val bEnvelope = (ServerNavigationEnvelope.fromIntent(bIntent) as NavigationDecodeResult.Valid).envelope
            assertEquals(bId, bEnvelope.serverId)
            assertEquals(scopeB, bEnvelope.target.scope)

            // A finished Activity can remain STARTED in Robolectric. Retire it before queuing B's
            // replies so its remaining lifecycle work cannot consume another presentation's data.
            aController.pause().stop().destroy()
            activities.remove(aController)

            // The actual selected B dashboard performs a scoped read that deterministically fails.
            enqueueOfflineScopeRead(endpointB)
            val bController = Robolectric.buildActivity(DashboardActivity::class.java, bIntent).setup()
            activities += bController
            awaitOfflineAndConfig(bController.get(), endpointB)
            assertDashboardOwner(bController.get(), b, scopeB)
            assertEquals("An offline selected server remains selected", DashboardSelection.OneServer(bId),
                graph.dashboardNavigation.capture().selection)
            assertEquals(scopeB, graph.dashboardNavigation.capture().scopes[bId])
            assertRecordUnchanged(registry.find(a.serverId), a)
            assertRecordUnchanged(registry.find(bId), b)
            assertSnapshotWasRequestedWith(endpointB.server, scopeB, endpointB.identity.token)

            bController.pause().stop().destroy()
            activities.remove(bController)

            // Reopen exact A and B routes from the durable per-server scope map while B stays selected.
            val persisted = graph.dashboardNavigation.capture()
            assertEquals(DashboardSelection.OneServer(bId), persisted.selection)
            assertEquals(scopeA, persisted.scopes[a.serverId])
            assertEquals(scopeB, persisted.scopes[bId])
            enqueueOfflineScopeRead(endpointA)
            val reopenedA = Robolectric.buildActivity(DashboardActivity::class.java,
                dashboardIntent(requireNotNull(registry.find(a.serverId)), requireNotNull(persisted.scopes[a.serverId]))).setup()
            activities += reopenedA
            awaitOfflineAndConfig(reopenedA.get(), endpointA)
            assertDashboardOwner(reopenedA.get(), a, scopeA)
            assertSnapshotWasRequestedWith(endpointA.server, scopeA, endpointA.identity.token)
            assertEquals("Opening A does not retarget the independently persisted B selection",
                DashboardSelection.OneServer(bId), graph.dashboardNavigation.capture().selection)
            reopenedA.pause().stop().destroy()
            activities.remove(reopenedA)

            enqueueOfflineScopeRead(endpointB)
            val reopenedB = Robolectric.buildActivity(DashboardActivity::class.java,
                dashboardIntent(requireNotNull(registry.find(bId)), requireNotNull(persisted.scopes[bId]))).setup()
            activities += reopenedB
            awaitOfflineAndConfig(reopenedB.get(), endpointB)
            assertDashboardOwner(reopenedB.get(), b, scopeB)
            assertSnapshotWasRequestedWith(endpointB.server, scopeB, endpointB.identity.token)
            assertEquals(DashboardSelection.OneServer(bId), graph.dashboardNavigation.capture().selection)
            assertRecordUnchanged(registry.find(a.serverId), a)
            assertRecordUnchanged(registry.find(bId), b)
        } finally {
            activities.asReversed().forEach { runCatching { it.pause().stop().destroy() } }
        }
    }

    private fun dashboardIntent(record: ServerRegistryRecord, scope: Scope) = ServerNavigationEnvelope(
        record.serverId,
        NavigationTarget(NavigationTargetKind.SERVER_HOME, scope),
        expectedCredentialIncarnation = record.credentialIncarnationId,
    ).putOn(Intent(app, DashboardActivity::class.java))

    /** Unscoped validation succeeds, then scoped snapshot fails; config and launchers settle too. */
    private fun enqueueOfflineScopeRead(endpoint: com.lateapex.collie.multiserver.MultiEndpointHttpsFixture.Endpoint) {
        endpoint.success("""{"ok":true}""") // api/refresh
        endpoint.success(scopeValidationSnapshot(endpoint)) // unscoped validation snapshot
        endpoint.errorResponse(503, "collie", "fixture.offline") // scoped snapshot
        endpoint.success(endpoint.configResponse()) // api/config
        endpoint.success("""{"launchers":[],"home":"/fixture"}""") // api/launchers
    }

    private fun scopeValidationSnapshot(endpoint: com.lateapex.collie.multiserver.MultiEndpointHttpsFixture.Endpoint) =
        """{"bridge":"${endpoint.identity.marker}","agents":[],"shellPanes":[],"workspaces":[],"tabs":[],"sessions":[{"name":"${endpoint.identity.sessionId}","isPrimary":false,"reachable":true,"agents":0,"working":0,"blocked":0,"host":"${endpoint.identity.id}"}],"servers":[{"id":"${endpoint.identity.id}","name":"${endpoint.identity.id}","isLead":true,"reachable":true,"protocol":"tmux","lastSeenAt":1}],"ts":1}"""

    private fun awaitOfflineAndConfig(activity: DashboardActivity, endpoint: com.lateapex.collie.multiserver.MultiEndpointHttpsFixture.Endpoint) {
        val viewModel = viewModel(activity)
        await {
            viewModel.state.value.snapshotFailed && viewModel.state.value.launchers != null &&
                endpoint.server.requestCount >= 5
        }
        assertNotNull("The selected dashboard records the actual failed snapshot", viewModel.state.value.error)
    }

    private fun assertDashboardOwner(activity: DashboardActivity, record: ServerRegistryRecord, expectedScope: Scope) {
        assertEquals(expectedScope, viewModel(activity).currentScope)
        val destination = ActivityServerDestination.retain(activity, app.container)
        assertEquals(record.serverId, destination.serverId)
        val actor = requireNotNull(destination.repository.readContext(expectedScope))
        assertEquals(record.activeConnection?.origin, actor.connection.origin)
        assertEquals(record.credentialIncarnationId, actor.connectionIncarnation)
    }

    private fun assertSnapshotWasRequestedWith(
        server: MockWebServer,
        expectedScope: Scope,
        expectedToken: String,
    ) {
        val requests = mutableListOf<RecordedRequest>()
        while (true) requests += server.takeRequest(150, TimeUnit.MILLISECONDS) ?: break
        val snapshot = requests.filter { it.url.encodedPath.endsWith("/api/snapshot") }
        assertTrue("Validation and actual scoped snapshot both reach the saved endpoint", snapshot.size >= 2)
        assertTrue("The requests use only this saved credential",
            requests.isNotEmpty() && requests.all { it.headers["Authorization"] == "Bearer $expectedToken" })
        val scoped = snapshot.last().url
        assertEquals(expectedScope.host, scoped.queryParameter("host"))
        assertEquals(expectedScope.session, scoped.queryParameter("session"))
    }

    private fun assertRecordUnchanged(after: ServerRegistryRecord?, before: ServerRegistryRecord) {
        assertNotNull(after)
        assertEquals(before.serverId, after!!.serverId)
        assertSame(before.activeConnection, after.activeConnection)
        assertEquals(before.credentialRevision, after.credentialRevision)
        assertEquals(before.credentialIncarnationId, after.credentialIncarnationId)
    }

    private fun viewModel(activity: DashboardActivity): MainViewModel =
        DashboardActivity::class.java.getDeclaredField("viewModel").apply { isAccessible = true }
            .get(activity) as MainViewModel

    private fun findView(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root !is ViewGroup) return null
        for (index in 0 until root.childCount) findView(root.getChildAt(index), predicate)?.let { return it }
        return null
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("The actual DashboardActivity selection/offline flow settles", check())
    }
}
