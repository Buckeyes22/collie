package com.lateapex.collie.ui

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.Connection
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** Historical class name; re-entry now uses the actual saved registry and isolated pairing. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
class LegacyPairingReentryTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    @After fun closeEndpoints() { app.https.close() }

    @Test fun isolatedRepairRetiresOriginalDashboardLaneAndExplicitReentryCapturesSameIdFreshIncarnation() = runBlocking {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val originalIntent = ServerNavigationEnvelope(original.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_HOME), original.credentialIncarnationId)
            .putOn(Intent(app, DashboardActivity::class.java))
        val parent = Robolectric.buildActivity(DashboardActivity::class.java, originalIntent).create()
        try {
            val oldLane = ActivityServerDestination.retain(parent.get(), graph)
            val oldActor = requireNotNull(oldLane.repository.readContext())
            val calls = AtomicInteger()
            app.https.endpoints[0].server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    calls.incrementAndGet()
                    assertEquals(app.https.endpoints[0].identity.mount + "api/pair", request.url.encodedPath)
                    for (header in listOf("Authorization", "Cookie", "DPoP", "Collie-Proxy-Authorization")) {
                        assertNull(header, request.headers[header])
                    }
                    return MockResponse.Builder().body("""{"token":"new-pair-token","label":"phone"}""").build()
                }
            }
            val service = graph.serverPairingService
            val repair = requireNotNull(service.captureRepair(original.serverId,
                original.credentialRevision, original.credentialIncarnationId))
            val input = ServerPairingInput(ServerPairingMode.Repair(original.serverId),
                original.normalizedBaseUrl.value, "phone", "ABCD-EF23")
            val ready = service.prepare(input, { true }, graph.dashboardNavigation.capture().revision, repair)
                as PairingPrepareResult.Ready
            assertEquals(PairingNetworkResult.Paired, service.pair(ready.prepared, input) { true })
            val saved = service.commit(ready.prepared) { true } as PairingSaveResult.Saved
            assertEquals(original.serverId, saved.serverId)
            assertNotEquals(original.credentialIncarnationId, saved.credentialIncarnation)
            assertFalse(oldLane.repository.isCurrent(oldActor))
            assertNull(oldLane.repository.readContext())
            val committed = requireNotNull(graph.serverRegistry.find(saved.serverId))
            assertEquals("new-pair-token", committed.activeConnection!!.token)
            val successorIntent = ServerNavigationEnvelope(saved.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_HOME), saved.credentialIncarnation)
                .putOn(Intent(app, DashboardActivity::class.java))
            val next = Robolectric.buildActivity(DashboardActivity::class.java, successorIntent).create()
            try {
                val successor = ActivityServerDestination.retain(next.get(), graph)
                assertTrue(successor.available)
                assertEquals(saved.serverId, successor.serverId)
                assertEquals(saved.credentialIncarnation, successor.credentialIncarnation)
                assertSame(committed.activeConnection, successor.repository.readContext()!!.connection)
                assertEquals(1, calls.get())
                assertEquals(0, app.https.endpoints[1].server.requestCount)
                assertEquals(PairingNetworkResult.Stale, service.pair(ready.prepared, input) { true })
                assertEquals(1, calls.get())
            } finally { next.destroy() }
        } finally { parent.destroy() }
    }

    @Test fun settingsRepairCapturesOriginalWitnessAndHeldRepairIntentRefusesLaterReplacement() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val intent = ServerNavigationEnvelope(original.serverId,
            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS), original.credentialIncarnationId)
            .putOn(Intent(app, SettingsActivity::class.java))
        val controller = Robolectric.buildActivity(SettingsActivity::class.java, intent).create().start().resume()
        try {
            controller.get().openSavedPairingReview()
            val repairIntent = requireNotNull(shadowOf(controller.get()).nextStartedActivity)
            assertEquals(ServerPairingActivity::class.java.name, repairIntent.component!!.className)
            assertEquals(original.serverId.value, repairIntent.getStringExtra(ServerPairingActivity.EXTRA_SERVER_ID))
            assertEquals(original.credentialRevision,
                repairIntent.getLongExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_REVISION, -1))
            assertEquals(original.credentialIncarnationId,
                repairIntent.getStringExtra(ServerPairingActivity.EXTRA_EXPECTED_CREDENTIAL_INCARNATION))
            assertFalse(repairIntent.extras.toString().contains(original.activeConnection!!.token!!))
            val replacement = Connection(original.normalizedBaseUrl, "successor", "other-token")
            val replaced = graph.serverRemovalCoordinator.replaceCredential(ServerConnectionWitness(
                original.serverId, original.credentialRevision, original.credentialIncarnationId, original.activeConnection,
            ), replacement)
            assertTrue(replaced.mutation is RegistryMutationResult.Committed)
            val before = app.https.endpoints.sumOf { it.server.requestCount }
            val held = Robolectric.buildActivity(ServerPairingActivity::class.java, repairIntent).create()
            try {
                assertNull(held.get().window.decorView.findViewWithTag<android.widget.EditText>("pairing-code"))
                assertSame(replacement, graph.serverRegistry.find(original.serverId)!!.activeConnection)
                assertEquals(before, app.https.endpoints.sumOf { it.server.requestCount })
            } finally { held.destroy() }
        } finally { controller.pause().stop().destroy() }
    }
}
