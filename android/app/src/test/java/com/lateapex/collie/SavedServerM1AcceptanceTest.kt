package com.lateapex.collie

import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.FieldUpdate
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.RegistryOrderResult
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerMetadataPatch
import com.lateapex.collie.data.PairingPrepareResult
import com.lateapex.collie.data.PairingNetworkResult
import com.lateapex.collie.data.PairingSaveResult
import com.lateapex.collie.data.ServerPairingInput
import com.lateapex.collie.data.ServerPairingMode
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.SavedServerRemovalStatus
import com.lateapex.collie.data.SavedServerRemovalReceipt
import com.lateapex.collie.data.ScopedCustodyOwner
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.removalOriginalOwner
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.IdentityHashMap

/**
 * Closes the same-origin multi-owner gap with the real Ready registry, runtime and navigation
 * stores. The shared HTTPS server has no routing/client code from Collie in the fixture: it only
 * returns a marker selected by the actual request mount.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedServerM1AcceptanceApplication::class)
class SavedServerM1AcceptanceTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedServerM1AcceptanceApplication>()
    private val retainedOriginalLanes = CopyOnWriteArrayList<ServerRuntimeLane>()
    private val retainedLanesByGraph = IdentityHashMap<AppContainer, MutableSet<ServerRuntimeLane>>()

    private fun retainGraphLanes(graph: AppContainer, lanes: Collection<ServerRuntimeLane>) {
        synchronized(retainedLanesByGraph) {
            retainedLanesByGraph.getOrPut(graph) { linkedSetOf() }.addAll(lanes)
        }
    }

    @After fun closeFixture() {
        var primary: Throwable? = null
        try { closeGraph(app.container) } catch (failure: Throwable) { primary = failure }
        try { app.reconstructedGraph?.let(::closeGraph) } catch (failure: Throwable) {
            if (primary == null) primary = failure else primary.addSuppressed(failure)
        }
        try { app.https.close() } catch (failure: Throwable) {
            if (primary == null) primary = failure else primary.addSuppressed(failure)
        }
        primary?.let { throw it }
    }

    private fun closeGraph(graph: AppContainer) {
        val lanes = (graph.serverRuntimeManager.all().flatMap { it.lanes() } + synchronized(retainedLanesByGraph) {
            retainedLanesByGraph[graph].orEmpty().toList()
        }).distinctBy { it.repository }
        var primary: Throwable? = null
        try {
            joinFrontiers(graph, lanes, "graph close")
            graph.serverRuntimeManager.close()
            joinFrontiers(graph, lanes, "post-close disposal")
            lanes.forEach { lane -> assertTrue("Every retained original repository receives disposal acknowledgment", lane.repository.disposalComplete) }
        } catch (failure: Throwable) { primary = failure }
        try { graph.operatorTypefaceRestorer.close() } catch (failure: Throwable) {
            if (primary == null) primary = failure else primary.addSuppressed(failure)
        }
        primary?.let { throw it }
    }

    private fun joinFrontiers(graph: AppContainer, lanes: List<ServerRuntimeLane>, phase: String) {
        val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "ms032-$phase").apply { isDaemon = true } }
        try {
            val frontier = worker.submit {
                graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                lanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            awaitMain(frontier, System.nanoTime() + TimeUnit.SECONDS.toNanos(10), "The $phase manager and captured projection frontiers ACK")
        } finally { worker.shutdownNow() }
    }

    private fun retryAfterOriginalFrontier(
        graph: AppContainer,
        lanes: List<ServerRuntimeLane>,
        operationId: String,
        phase: String,
    ): SavedServerRemovalResult {
        val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "ms032-$phase").apply { isDaemon = true } }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        try {
            val frontier = worker.submit {
                graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                lanes.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            awaitMain(frontier, deadline, "The captured original-owner manager and projection frontier ACK")
            val retry = worker.submit<SavedServerRemovalResult> { graph.serverRemovalCoordinator.retry(operationId) }
            return awaitMain(retry, deadline, "One exact same-operation cleanup retry completes")
        } finally { worker.shutdownNow() }
    }

    private fun <T> awaitMain(future: Future<T>, deadline: Long, message: String): T {
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue(message, future.isDone && System.nanoTime() < deadline)
        return future.get(0, TimeUnit.SECONDS)
    }

    @Test fun threeSavedSameOriginMountsPersistMetadataAndRouteThroughTheirOwnOwner() {
        val firstGraph = app.container
        assertTrue("The production startup graph must be Ready", firstGraph.savedServerManagementEnabled)
        val identities = app.https.identities
        assertEquals(3, identities.size)

        val urls = identities.map { app.https.baseUrl(it) }
        val parsed = urls.map { Uri.parse(it) }
        assertTrue(parsed.all { it.scheme == "https" })
        assertEquals("All three saved destinations share one scheme, host, and port",
            parsed.map { listOf(it.scheme, it.host, it.port) }.distinct().size, 1)
        assertEquals("Each real saved destination has a distinct normalized mount",
            parsed.map { it.path }.distinct().size, 3)
        assertEquals("Inner pane identity remains equal across independent owners",
            identities.map { it.paneId }.distinct().size, 1)
        assertEquals("Inner session identity remains equal across independent owners",
            identities.map { it.sessionId }.distinct().size, 1)

        val registry = firstGraph.serverRegistry
        val migratedA = registry.capture().records.single()
        assertEquals(urls[0], migratedA.savedServer.connection.origin.value)
        val ids = mutableListOf(migratedA.serverId)
        identities.drop(1).forEachIndexed { index, identity ->
            val id = ServerId.random()
            val input = ServerPairingInput(
                ServerPairingMode.Add(id, "Initial ${identity.marker}"),
                urls[index + 1],
                "fixture-${identity.id}",
                "fixture-code-${identity.id}",
            )
            val revision = firstGraph.dashboardNavigation.capture().revision
            val service = firstGraph.serverPairingService
            val prepared = (service.prepare(input, { true }, revision) as PairingPrepareResult.Ready).prepared
            assertEquals(PairingNetworkResult.Paired, runBlocking { service.pair(prepared, input) { true } })
            val saved = service.commit(prepared) { true } as PairingSaveResult.Saved
            assertEquals(id, saved.serverId)
            assertEquals(identity.token, registry.find(id)?.activeConnection?.token)
            ids += id
        }
        val pairRequests = app.https.takeRequests(2)
        assertEquals("Both additional records use the real isolated pair endpoint", 2, pairRequests.size)
        identities.drop(1).forEach { identity ->
            val path = Uri.parse(urls[identities.indexOf(identity)]).path + "api/pair"
            val request = pairRequests.single { it.url.encodedPath == path }
            assertNull("Pairing bootstrap never borrows an existing saved bearer", request.headers["Authorization"])
        }
        assertEquals(3, registry.capture().records.size)
        app.https.clearRequests()

        val a = requireNotNull(registry.find(ids[0]))
        val b = requireNotNull(registry.find(ids[1]))
        val c = requireNotNull(registry.find(ids[2]))
        assertTrue(registry.updateMetadata(b.serverId, b.metadataRevision, ServerMetadataPatch(
            friendlyName = FieldUpdate.Set("Production B"),
            colorKey = FieldUpdate.Set("blue"),
        )) is RegistryMutationResult.Committed)
        assertTrue(registry.updateMetadata(c.serverId, c.metadataRevision, ServerMetadataPatch(
            friendlyName = FieldUpdate.Set("Paused C"),
            colorKey = FieldUpdate.Set("amber"),
            monitoringEnabled = FieldUpdate.Set(false),
        )) is RegistryMutationResult.Committed)
        assertTrue(registry.reorder(registry.capture().registryRevision, listOf(c.serverId, a.serverId, b.serverId))
            is RegistryOrderResult.Committed)

        val scopes = identities.map { Scope(host = it.id, session = it.sessionId) }
        scopes.forEachIndexed { index, scope ->
            val navigation = firstGraph.dashboardNavigation.capture()
            val selected = firstGraph.dashboardNavigation.select(navigation.revision, DashboardSelection.OneServer(ids[index]))
            assertTrue(selected is NavigationMutationResult.Committed)
            val afterSelection = firstGraph.dashboardNavigation.capture()
            assertEquals(DashboardSelection.OneServer(ids[index]), afterSelection.selection)
            assertTrue(firstGraph.dashboardNavigation.rememberScope(afterSelection.revision, ids[index], scope)
                is NavigationMutationResult.Committed)
        }

        // Drop the old graph before constructing a fresh registry/navigation/runtime graph from
        // the exact encrypted files. This is controlled local reconstruction, not OS process death.
        val firstGraphLanes = firstGraph.serverRuntimeManager.all().flatMap { it.lanes() }
        retainGraphLanes(firstGraph, firstGraphLanes)
        retainedOriginalLanes += firstGraphLanes
        closeGraph(firstGraph)
        val cold = app.reconstructReadyGraph()
        assertTrue(cold.savedServerManagementEnabled)
        val coldCapture = cold.serverRegistry.capture()
        val coldGraphLanes = cold.serverRuntimeManager.all().flatMap { it.lanes() }
        retainGraphLanes(cold, coldGraphLanes)
        retainedOriginalLanes += coldGraphLanes
        assertEquals(setOf(a.serverId, b.serverId, c.serverId), coldCapture.records.map { it.serverId }.toSet())
        assertEquals(listOf(c.serverId, a.serverId, b.serverId), coldCapture.records
            .sortedBy { it.savedServer.sortOrder }.map { it.serverId })
        assertEquals("Production B", cold.serverRegistry.find(b.serverId)?.savedServer?.friendlyName)
        assertEquals("blue", cold.serverRegistry.find(b.serverId)?.savedServer?.colorKey)
        assertEquals("Paused C", cold.serverRegistry.find(c.serverId)?.savedServer?.friendlyName)
        assertEquals("amber", cold.serverRegistry.find(c.serverId)?.savedServer?.colorKey)
        assertFalse(cold.serverRegistry.find(c.serverId)!!.savedServer.monitoringEnabled)
        listOf(a, b, c).forEach { before ->
            val after = requireNotNull(cold.serverRegistry.find(before.serverId))
            assertEquals(before.activeConnection?.origin, after.activeConnection?.origin)
            assertEquals(before.activeConnection?.label, after.activeConnection?.label)
            assertEquals(before.activeConnection?.token, after.activeConnection?.token)
            assertEquals(before.credentialIncarnationId, after.credentialIncarnationId)
            assertEquals(before.credentialRevision, after.credentialRevision)
        }
        assertEquals(DashboardSelection.OneServer(ids.last()), cold.dashboardNavigation.capture().selection)
        scopes.forEachIndexed { index, scope ->
            assertEquals(scope, cold.dashboardNavigation.capture().scopes[ids[index]])
        }

        // Exercise each committed owner through the real runtime repository and authenticated HTTPS
        // client. Selection is changed by the real navigation CAS, and lookup starts from that
        // saved ID; the independent backend response and wire evidence must match that exact row.
        val observedSnapshots = mutableListOf<com.lateapex.collie.network.SnapshotResponse>()
        identities.forEachIndexed { index, identity ->
            val navigation = cold.dashboardNavigation.capture()
            val selected = cold.dashboardNavigation.select(navigation.revision, DashboardSelection.OneServer(ids[index]))
            assertTrue(selected is NavigationMutationResult.Committed)
            val selectedId = (cold.dashboardNavigation.capture().selection as DashboardSelection.OneServer).serverId
            val record = requireNotNull(cold.serverRegistry.find(selectedId))
            cold.serverRuntimeManager.reconcileNow()
            val runtime = requireNotNull(cold.serverRuntimeManager.find(selectedId))
            assertEquals(selectedId, runtime.owner.serverId)
            assertEquals(record.credentialIncarnationId, runtime.owner.credentialIncarnation)
            val actor = requireNotNull(runtime.interactive.repository.readContext(scopes[index]))
            val result = runBlocking { runtime.interactive.repository.snapshot(scopes[index], actor) }
            assertTrue("The real owner-bound HTTPS snapshot succeeds for ${identity.id}", result is ApiResult.Success)
            val snapshot = (result as ApiResult.Success).value
            assertEquals(identity.marker, snapshot.bridge)
            assertEquals(identity.paneId, snapshot.shellPanes.single().paneId)
            assertEquals(identity.sessionId, snapshot.shellPanes.single().sessionName)
            assertEquals(identity.sessionId, scopes[index].session)
            observedSnapshots += snapshot
        }
        assertEquals("Equal inner pane IDs remain scoped under three distinct bridge response markers",
            listOf("body-marker-a", "body-marker-b", "body-marker-c"), observedSnapshots.map { it.bridge })
        assertEquals(listOf("shared-pane"), observedSnapshots.flatMap { it.shellPanes }.map { it.paneId }.distinct())
        assertEquals(listOf("shared-session"), observedSnapshots.flatMap { it.shellPanes }.map { it.sessionName }.distinct())

        val requests = app.https.takeRequests(3)
        assertEquals("One real scoped request was observed per saved owner", 3, requests.size)
        identities.forEachIndexed { index, identity ->
            val expectedMount = Uri.parse(urls[index]).path
            val request = requests.single { it.url.encodedPath == expectedMount + "api/snapshot" }
            assertEquals("Bearer ${identity.token}", request.headers["Authorization"])
            assertEquals(identity.id, request.url.queryParameter("host"))
            assertEquals(identity.sessionId, request.url.queryParameter("session"))
            assertEquals("The endpoint body is selected by the exact distinct mount", identity.marker,
                app.https.markerFor(request.url.encodedPath))
        }
        app.https.clearRequests()

        // Repair C through its captured same-ID owner, then remove that repaired owner and pair its
        // mount again under a fresh ID. The two siblings remain committed and usable throughout.
        val beforeRepair = requireNotNull(cold.serverRegistry.find(c.serverId))
        val originalCLanes = cold.serverRuntimeManager.find(c.serverId)?.lanes().orEmpty()
        assertEquals("Capture all three canonical C runtime projections before repair", 3, originalCLanes.size)
        retainGraphLanes(cold, originalCLanes)
        val originalBOwner = requireNotNull(cold.serverRuntimeManager.find(b.serverId))
        val originalBRecord = requireNotNull(cold.serverRegistry.find(b.serverId))
        val originalBConnection = requireNotNull(originalBRecord.activeConnection)
        val originalBIncarnation = originalBRecord.credentialIncarnationId
        val originalBCredentialRevision = originalBRecord.credentialRevision
        val originalBActor = requireNotNull(originalBOwner.interactive.repository.readContext(scopes[1]))
        val originalCConnection = requireNotNull(beforeRepair.activeConnection)
        val originalCIncarnation = beforeRepair.credentialIncarnationId
        val originalCRevision = beforeRepair.credentialRevision
        val originalCCustody = removalOriginalOwner(originalCConnection, originalCIncarnation)
        val repair = requireNotNull(cold.serverPairingService.captureRepair(c.serverId))
        val repairInput = ServerPairingInput(
            ServerPairingMode.Repair(c.serverId), urls[2], "fixture-server-c", "repair-code-server-c",
        )
        val repairRevision = cold.dashboardNavigation.capture().revision
        val repairPrepared = (cold.serverPairingService.prepare(repairInput, { true }, repairRevision, repair)
            as PairingPrepareResult.Ready).prepared
        assertEquals(PairingNetworkResult.Paired,
            runBlocking { cold.serverPairingService.pair(repairPrepared, repairInput) { true } })
        val repaired = cold.serverPairingService.commit(repairPrepared) { true } as PairingSaveResult.Saved
        assertEquals(c.serverId, repaired.serverId)
        assertNotEquals(beforeRepair.credentialIncarnationId, repaired.credentialIncarnation)
        val repairedRecord = requireNotNull(cold.serverRegistry.find(c.serverId))
        assertEquals("Paused C", repairedRecord.savedServer.friendlyName)
        assertEquals("amber", repairedRecord.savedServer.colorKey)
        assertFalse(repairedRecord.savedServer.monitoringEnabled)
        assertEquals("same-origin-token-c-repaired", repairedRecord.activeConnection?.token)
        val repairStatus = requireNotNull(repaired.retirement) { "A committed repair must retain its exact retirement receipt" }
        assertRetirementReceipt(cold, repairStatus, beforeRepair, originalCCustody, "repair", repaired.credentialIncarnation)
        val completedRepairStatus = finishPendingRetirement(cold, repairStatus, beforeRepair, originalCCustody,
            "repair", repaired.credentialIncarnation, originalCLanes)
        assertRetirementReceipt(cold, completedRepairStatus, beforeRepair, originalCCustody, "repair",
            repaired.credentialIncarnation, complete = true)
        originalCLanes.forEach { assertTrue("Repair disposes every captured original C repository", it.repository.disposalComplete) }
        val repairRequest = app.https.takeRequests(1).single()
        assertEquals(Uri.parse(urls[2]).path + "api/pair", repairRequest.url.encodedPath)
        assertNull("Repair bootstrap is isolated from every saved bearer", repairRequest.headers["Authorization"])
        app.https.clearRequests()

        val chooseA = cold.dashboardNavigation.capture()
        assertTrue(cold.dashboardNavigation.select(chooseA.revision, DashboardSelection.OneServer(a.serverId))
            is NavigationMutationResult.Committed)
        val removalRevision = cold.dashboardNavigation.capture().revision
        val repairedLanes = cold.serverRuntimeManager.find(c.serverId)?.lanes().orEmpty()
        assertEquals("Capture repaired C lanes before removal", 3, repairedLanes.size)
        retainGraphLanes(cold, repairedLanes)
        retainedOriginalLanes += repairedLanes
        val repairedCustody = removalOriginalOwner(requireNotNull(repairedRecord.activeConnection), repairedRecord.credentialIncarnationId)
        val removal = cold.serverRemovalCoordinator.remove(repairedRecord, removalRevision)
        val removed = completeRemoval(cold, removal, repairedRecord, repairedCustody, repairedLanes)
        assertEquals("remove", removed.kind)
        assertTrue(removed.complete)
        repairedLanes.forEach { assertTrue("Removal disposes every captured repaired C repository", it.repository.disposalComplete) }
        assertNull(cold.serverRegistry.find(c.serverId))
        assertEquals(DashboardSelection.OneServer(a.serverId), cold.dashboardNavigation.capture().selection)
        assertEquals("C's exact removal retires only C's remembered inner scope", null,
            cold.dashboardNavigation.capture().scopes[c.serverId])
        assertEquals(b.credentialIncarnationId, cold.serverRegistry.find(b.serverId)?.credentialIncarnationId)
        assertEquals(b.activeConnection?.token, cold.serverRegistry.find(b.serverId)?.activeConnection?.token)
        assertSame("B retains the exact canonical runtime created before C retirement", originalBOwner,
            requireNotNull(cold.serverRuntimeManager.find(b.serverId)))
        assertEquals("B's exact committed record remains unchanged while C is removed", originalBRecord,
            requireNotNull(cold.serverRegistry.find(b.serverId)))
        assertEquals(originalBConnection, cold.serverRegistry.find(b.serverId)?.activeConnection)
        assertEquals(originalBIncarnation, cold.serverRegistry.find(b.serverId)?.credentialIncarnationId)
        assertEquals(originalBCredentialRevision, cold.serverRegistry.find(b.serverId)?.credentialRevision)
        assertTrue("B's pre-transition actor remains admitted after C removal",
            originalBOwner.interactive.repository.isCurrent(originalBActor))

        val readdedId = ServerId.random()
        val readdInput = ServerPairingInput(
            ServerPairingMode.Add(readdedId, "Re-added C"), urls[2], "fixture-server-c", "readd-code-server-c",
        )
        val readdRevision = cold.dashboardNavigation.capture().revision
        val readdPrepared = (cold.serverPairingService.prepare(readdInput, { true }, readdRevision)
            as PairingPrepareResult.Ready).prepared
        assertEquals(PairingNetworkResult.Paired,
            runBlocking { cold.serverPairingService.pair(readdPrepared, readdInput) { true } })
        val readded = cold.serverPairingService.commit(readdPrepared) { true } as PairingSaveResult.Saved
        assertEquals(readdedId, readded.serverId)
        assertNotEquals(c.serverId, readded.serverId)
        assertNotEquals(repaired.credentialIncarnation, readded.credentialIncarnation)
        val readdedRecord = requireNotNull(cold.serverRegistry.find(readdedId))
        assertEquals("same-origin-token-c-readded", readdedRecord.activeConnection?.token)
        assertNull("A re-added ID receives no retired C scope or action authority",
            cold.dashboardNavigation.capture().scopes[readdedId])
        assertEquals(b.activeConnection?.token, cold.serverRegistry.find(b.serverId)?.activeConnection?.token)
        assertSame("B's canonical runtime survives same-mount C re-add", originalBOwner,
            requireNotNull(cold.serverRuntimeManager.find(b.serverId)))
        assertEquals(originalBConnection, cold.serverRegistry.find(b.serverId)?.activeConnection)
        assertEquals(originalBIncarnation, cold.serverRegistry.find(b.serverId)?.credentialIncarnationId)
        assertEquals(originalBCredentialRevision, cold.serverRegistry.find(b.serverId)?.credentialRevision)
        assertTrue("B's same original actor remains admitted after same-mount re-add",
            originalBOwner.interactive.repository.isCurrent(originalBActor))
        val readdPair = app.https.takeRequests(1).single()
        assertEquals(Uri.parse(urls[2]).path + "api/pair", readdPair.url.encodedPath)
        assertNull(readdPair.headers["Authorization"])
        app.https.clearRequests()

        val selectB = cold.dashboardNavigation.capture()
        assertTrue(cold.dashboardNavigation.select(selectB.revision, DashboardSelection.OneServer(b.serverId))
            is NavigationMutationResult.Committed)
        cold.serverRuntimeManager.reconcileNow()
        val bRuntime = requireNotNull(cold.serverRuntimeManager.find(b.serverId))
        assertSame("Selected B still resolves to its exact original canonical runtime", originalBOwner, bRuntime)
        val bSnapshotResult = runBlocking { bRuntime.interactive.repository.snapshot(scopes[1], originalBActor) }
        assertTrue(bSnapshotResult is ApiResult.Success)
        val bSnapshot = (bSnapshotResult as ApiResult.Success).value
        assertEquals("body-marker-b", bSnapshot.bridge)
        assertEquals("shared-pane", bSnapshot.shellPanes.single().paneId)
        assertEquals("shared-session", bSnapshot.shellPanes.single().sessionName)
        val siblingRequest = app.https.takeRequests(1).single()
        assertEquals(Uri.parse(urls[1]).path + "api/snapshot", siblingRequest.url.encodedPath)
        assertEquals("Bearer ${identities[1].token}", siblingRequest.headers["Authorization"])
        assertEquals(identities[1].id, siblingRequest.url.queryParameter("host"))
        assertEquals("shared-session", siblingRequest.url.queryParameter("session"))
    }

    private fun assertRetirementReceipt(
        graph: AppContainer,
        status: SavedServerRemovalStatus,
        original: com.lateapex.collie.data.ServerRegistryRecord,
        owner: com.lateapex.collie.data.ScopedCustodyOwner,
        kind: String,
        replacementIncarnation: String? = null,
        complete: Boolean = status.complete,
    ): SavedServerRemovalReceipt {
        assertEquals(original.serverId, status.serverId)
        assertEquals(kind, status.kind)
        assertEquals(complete, status.complete)
        val receipt = graph.serverRegistry.removalReceipts().single { it.operationId == status.operationId }
        assertEquals(original.serverId.value, receipt.serverId)
        assertEquals(original.credentialRevision, receipt.credentialRevision)
        assertEquals(original.credentialIncarnationId, receipt.credentialIncarnation)
        assertEquals(requireNotNull(original.activeConnection).origin.value, receipt.origin)
        assertEquals(owner, receipt.originalOwner)
        assertEquals(kind, receipt.kind)
        if (kind == "repair") assertEquals(replacementIncarnation, receipt.replacementIncarnation)
        assertEquals(complete, receipt.complete)
        return receipt
    }

    private fun finishPendingRetirement(
        graph: AppContainer,
        status: SavedServerRemovalStatus,
        original: com.lateapex.collie.data.ServerRegistryRecord,
        owner: ScopedCustodyOwner,
        kind: String,
        replacementIncarnation: String?,
        originalLanes: List<ServerRuntimeLane>,
    ): SavedServerRemovalStatus {
        if (status.complete) return status
        assertEquals(original.serverId, status.serverId)
        assertEquals(kind, status.kind)
        assertTrue("Only the original admission/runtime boundary may await the Main-pumped frontier: ${status.pendingStep}",
            status.pendingStep in setOf("original-admission", "original-runtimes"))
        assertEquals("The retry joins only captured original-owner lanes", 3, originalLanes.size)
        val retry = retryAfterOriginalFrontier(graph, originalLanes, status.operationId, "$kind retirement")
        assertTrue("One exact same-operation retirement retry completes: $retry",
            retry is SavedServerRemovalResult.Completed && retry.status.complete)
        val completed = (retry as SavedServerRemovalResult.Completed).status
        assertEquals(status.operationId, completed.operationId)
        assertRetirementReceipt(graph, completed, original, owner, kind, replacementIncarnation, complete = true)
        return completed
    }

    private fun completeRemoval(
        graph: AppContainer,
        initial: SavedServerRemovalResult,
        original: com.lateapex.collie.data.ServerRegistryRecord,
        owner: ScopedCustodyOwner,
        lanes: List<ServerRuntimeLane>,
    ): SavedServerRemovalStatus {
        val status = when (initial) {
            is SavedServerRemovalResult.Completed -> initial.status
            is SavedServerRemovalResult.Pending -> initial.status
            else -> throw AssertionError("The production removal must either complete or retain its exact receipt: $initial")
        }
        assertRetirementReceipt(graph, status, original, owner, "remove")
        if (initial is SavedServerRemovalResult.Pending) {
            assertTrue("Only original admission/runtime cleanup may remain: ${status.pendingStep}",
                status.pendingStep in setOf("original-admission", "original-runtimes"))
            assertEquals(3, lanes.size)
            val retried = retryAfterOriginalFrontier(graph, lanes, status.operationId, "remove retirement")
            assertTrue("One exact same-operation remove retry completes: $retried",
                retried is SavedServerRemovalResult.Completed && retried.status.complete)
            val completed = (retried as SavedServerRemovalResult.Completed).status
            assertEquals(status.operationId, completed.operationId)
            assertRetirementReceipt(graph, completed, original, owner, "remove", complete = true)
            return completed
        }
        assertTrue(status.complete)
        assertRetirementReceipt(graph, status, original, owner, "remove", complete = true)
        return status
    }
}

/** The only injected dependencies are deterministic AES-GCM test crypto and a TLS test endpoint. */
class SavedServerM1AcceptanceApplication : DefaultStartupApplication() {
    internal val https by lazy { SharedOriginSavedServersHttpsFixture() }
    internal var reconstructedGraph: AppContainer? = null

    override fun createContainer(): AppContainer = AppContainer(this, cipher, https.client).also { graph ->
        graph.legacyMigrationSource.save(Connection(
            graph.originValidator.requireValid(https.baseUrl(https.identities.first())),
            "original phone", https.identities.first().token,
        ))
    }

    internal fun reconstructReadyGraph(): AppContainer {
        // Drop only the process-local committed backend after the old graph and its lanes have
        // completed shutdown. The new container must read the retained encrypted preference row.
        EncryptedServerRegistryStore.forgetBackendForTesting(getSharedPreferences(
            EncryptedServerRegistryStore.PREFERENCES, android.content.Context.MODE_PRIVATE,
        ))
        return AppContainer(this, cipher, https.client).also { graph ->
        graph.initializeStartupMigration()
        graph.resumeServerServices()
        reconstructedGraph = graph
        }
    }
}

/** One real TLS listener, three independently addressed HTTPS mount identities. */
internal class SharedOriginSavedServersHttpsFixture : Closeable {
    internal data class Identity(
        val id: String,
        val mount: String,
        val token: String,
        val marker: String,
        val paneId: String = "shared-pane",
        val sessionId: String = "shared-session",
    )

    val identities = listOf(
        Identity("server-a", "/alpha/collie/", "same-origin-token-a", "body-marker-a"),
        Identity("server-b", "/beta/collie/", "same-origin-token-b", "body-marker-b"),
        Identity("server-c", "/gamma/collie/", "same-origin-token-c", "body-marker-c"),
    )
    private val heldCertificate = HeldCertificate.Builder().commonName("localhost")
        .addSubjectAlternativeName("localhost").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(heldCertificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(heldCertificate.certificate).build()
    private val server = MockWebServer().apply {
        useHttps(serverTls.sslSocketFactory())
        start()
    }
    val client: OkHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val seen = CopyOnWriteArrayList<RecordedRequest>()
    private val pairCounts = ConcurrentHashMap<String, AtomicInteger>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                val identity = identities.firstOrNull { request.url.encodedPath.startsWith(it.mount) }
                    ?: return MockResponse.Builder().code(404).body("unknown mount").build()
                return when {
                    request.url.encodedPath == identity.mount + "api/pair" -> {
                        val count = pairCounts.computeIfAbsent(identity.id) { AtomicInteger() }.incrementAndGet()
                        val token = when {
                            identity.id == "server-c" && count == 2 -> "${identity.token}-repaired"
                            identity.id == "server-c" && count == 3 -> "${identity.token}-readded"
                            else -> identity.token
                        }
                        MockResponse.Builder().setHeader("Content-Type", "application/json")
                            .body("""{"token":"$token","label":"fixture-${identity.id}"}""").build()
                    }
                    request.url.encodedPath == identity.mount + "api/snapshot" -> MockResponse.Builder()
                        .setHeader("Content-Type", "application/json")
                        .setHeader("X-Collie-Fixture-Server", identity.marker)
                        .body("""{"bridge":"${identity.marker}","agents":[],"shellPanes":[{"paneId":"${identity.paneId}","workspaceId":"workspace-1","workspaceLabel":"Shared","workspaceNumber":1,"tabId":"tab-1","agent":"fixture","status":"idle","cwd":"/fixture","focused":false,"sessionName":"${identity.sessionId}","session":"${identity.sessionId}"}],"workspaces":[],"tabs":[],"sessions":[],"ts":1}""")
                        .build()
                    else -> MockResponse.Builder().code(404).body("unhandled ${request.url.encodedPath}").build()
                }
            }
        }
    }

    fun baseUrl(identity: Identity): String = server.url(identity.mount).toString()
    fun markerFor(path: String): String = identities.single { path.startsWith(it.mount) }.marker
    fun clearRequests() { seen.clear() }

    fun takeRequests(expected: Int): List<RecordedRequest> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (seen.size < expected && System.nanoTime() < deadline) Thread.sleep(10)
        return seen.toList()
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        server.close()
    }
}
