package com.lateapex.collie

import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.multiserver.MultiEndpointHttpsFixture
import com.lateapex.collie.network.OriginValidator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the actual application startup, container factories, bootstrap and saved transport. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
class SavedPairingCompositionTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    @After fun closeEndpoints() { app.https.close() }

    @Test
    @Config(application = EmptySavedPairingCompositionApplication::class)
    fun firstAddCommitsBeforeAnySavedRuntimeAndSelectsItsExactId() = runBlocking {
        val graph = app.container
        assertTrue(graph.savedServerManagementEnabled)
        assertTrue(graph.serverRegistry.capture().records.isEmpty())
        assertTrue(graph.serverRuntimeManager.all().isEmpty())
        val revision = graph.dashboardNavigation.capture().revision
        val service = graph.serverPairingService
        val input = input()
        val prepared = (service.prepare(input, { true }, revision) as PairingPrepareResult.Ready).prepared
        app.https.endpoints[1].success("""{"token":"fixture-token-b","label":"new phone"}""")
        assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
        assertTrue(graph.serverRegistry.capture().records.isEmpty())
        assertTrue(graph.serverRuntimeManager.all().isEmpty())
        val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
        assertEquals(PairingSelectionCompletion.ACKNOWLEDGED, saved.selectionCompletion)
        assertEquals(DashboardSelection.OneServer(saved.serverId), saved.navigationReceipt?.selection)
        assertEquals(DashboardSelection.OneServer(saved.serverId), graph.dashboardNavigation.capture().selection)
        assertEquals(saved.credentialIncarnation, graph.serverRegistry.find(saved.serverId)?.credentialIncarnationId)
        assertEquals(1, app.https.endpoints[1].server.requestCount)
    }

    @Test fun secondAddUsesIsolatedBootstrapThenVerifiesOnlyNewSavedOwner() = runBlocking {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val originalNavigation = graph.dashboardNavigation.capture()
        val endpoint = app.https.endpoints[1]
        endpoint.success("""{"token":"fixture-token-b","label":"new phone"}""")
        endpoint.success(endpoint.snapshotResponse())
        val input = input()
        val service = graph.serverPairingService
        val prepared = (service.prepare(input, { true }, originalNavigation.revision) as PairingPrepareResult.Ready).prepared
        assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
        val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
        assertEquals(PairingSelectionCompletion.ACKNOWLEDGED, saved.selectionCompletion)
        val receipt = requireNotNull(saved.navigationReceipt)
        assertEquals(originalNavigation.revision, receipt.expectedNavigationRevision)
        assertEquals(graph.dashboardNavigation.capture().revision, receipt.committedNavigationRevision)
        assertEquals(DashboardSelection.AllServers, receipt.selection)
        assertEquals(PairingVerificationResult.VERIFIED, service.verify(saved))
        val pair = requireNotNull(endpoint.takeRequest())
        assertEquals(endpoint.identity.mount + "api/pair", pair.url.encodedPath)
        for (header in listOf("Authorization", "Collie-Proxy-Authorization", "DPoP", "Cookie")) assertNull(header, pair.headers[header])
        assertNotNull(pair.headers["X-Collie-Native-Request-Id"])
        val snapshot = requireNotNull(endpoint.takeRequest())
        assertEquals(endpoint.identity.mount + "api/snapshot", snapshot.url.encodedPath)
        assertEquals("Bearer fixture-token-b", snapshot.headers["Authorization"])
        assertEquals(2, endpoint.server.requestCount)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        val preserved = requireNotNull(graph.serverRegistry.find(original.serverId))
        assertSame(original.connection, preserved.connection)
        assertEquals(original.credentialIncarnationId, preserved.credentialIncarnationId)
        assertEquals(original.credentialRevision, preserved.credentialRevision)
        assertTrue(graph.pairingAttemptMarkerStore.snapshot().isEmpty())
    }

    @Test fun newerExplicitChoiceWinsOriginalAddSelectionCasWithoutLosingSavedRecord() = runBlocking {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val service = graph.serverPairingService
        val input = input()
        val revision = graph.dashboardNavigation.capture().revision
        val prepared = (service.prepare(input, { true }, revision) as PairingPrepareResult.Ready).prepared
        app.https.endpoints[1].success("""{"token":"fixture-token-b","label":"new phone"}""")
        assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
        graph.dashboardNavigation.select(revision, DashboardSelection.AllServers)
        graph.dashboardNavigation.select(graph.dashboardNavigation.capture().revision, DashboardSelection.OneServer(original.serverId))
        val newer = graph.dashboardNavigation.capture()
        val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
        assertEquals(PairingSelectionCompletion.SUPERSEDED, saved.selectionCompletion)
        assertNull(saved.navigationReceipt)
        assertEquals(newer, graph.dashboardNavigation.capture())
        assertNotNull(graph.serverRegistry.find(saved.serverId)?.connection)
        assertEquals(1, app.https.endpoints[1].server.requestCount)
    }

    @Test fun verificationFailureKeepsSavedCredentialAndCannotRepeatPairing() = runBlocking {
        val graph = app.container
        val service = graph.serverPairingService
        val input = input()
        val endpoint = app.https.endpoints[1]
        endpoint.success("""{"token":"fixture-token-b","label":"new phone"}""")
        endpoint.errorResponse(503, "collie", "unavailable")
        val prepared = (service.prepare(input, { true }, graph.dashboardNavigation.capture().revision) as PairingPrepareResult.Ready).prepared
        assertEquals(PairingNetworkResult.Paired, service.pair(prepared, input) { true })
        val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
        assertEquals(PairingVerificationResult.UNAVAILABLE, service.verify(saved))
        assertEquals("fixture-token-b", graph.serverRegistry.find(saved.serverId)?.connection?.token)
        assertEquals(PairingNetworkResult.Stale, service.pair(prepared, input) { true })
        assertEquals(2, endpoint.server.requestCount)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
    }

    private fun input() = ServerPairingInput(ServerPairingMode.Add(ServerId.random(), "Second saved server"),
        app.https.endpoints[1].baseUrl, "new phone", "fixture-code")
}

/** Only pre-startup storage crypto and a controlled HTTPS client are injected. */
open class SavedPairingCompositionApplication : DefaultStartupApplication() {
    internal val https by lazy { MultiEndpointHttpsFixture() }
    override fun createContainer(): AppContainer = AppContainer(this, cipher, https.client).also { graph ->
        graph.legacyMigrationSource.save(Connection(OriginValidator().requireValid(https.endpoints[0].baseUrl),
            "original phone", "fixture-token-a"))
    }
}

class EmptySavedPairingCompositionApplication : SavedPairingCompositionApplication() {
    override fun createContainer(): AppContainer = AppContainer(this, cipher, https.client)
}
