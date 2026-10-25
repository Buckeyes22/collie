package com.lateapex.collie

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.SavedServer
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
import java.util.UUID
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Actual saved runtimes share an HTTPS origin and inner address while retaining separate custody. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedServerM1ContentIsolationApplication::class)
class SavedServerM1ContentIsolationTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedServerM1ContentIsolationApplication>()
    private val closedGraphs = mutableSetOf<AppContainer>()
    private val frontiers = IdentityHashMap<AppContainer, GraphFrontier>()

    @After fun closeFixture() {
        var failure: Throwable? = null
        listOfNotNull(app.container, app.reconstructedGraph).distinct().forEach { graph ->
            try { closeGraph(graph) } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        }
        try { app.https.close() } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        failure?.let { throw AssertionError("Content-isolation fixture cleanup failed", it) }
    }

    @Test fun sameOriginSavedOwnersKeepPaneCacheConfigRetentionDraftAndReceiptCustodySeparate() = runBlocking {
        val first = app.container
        assertTrue("The actual default startup graph reaches Ready", first.savedServerManagementEnabled)
        val identities = app.https.identities
        val urls = identities.map(app.https::baseUrl)
        val parsed = urls.map { Uri.parse(it) }
        assertEquals(1, parsed.map { listOf(it.scheme, it.host, it.port) }.distinct().size)
        assertEquals(3, parsed.map { it.path }.distinct().size)
        assertEquals(1, identities.map { it.paneId }.distinct().size)
        assertEquals(1, identities.map { it.sessionId }.distinct().size)

        val ids = mutableListOf(first.serverRegistry.capture().records.single().serverId)
        identities.drop(1).forEachIndexed { index, identity ->
            val id = ServerId.random()
            val origin = first.originValidator.requireValid(urls[index + 1])
            val inserted = first.serverRegistry.insert(
                SavedServer(id, "Saved ${identity.key}", Connection(origin, "fixture-${identity.key}", identity.token)),
                UUID.randomUUID().toString(),
            )
            assertTrue("The committed registry accepts the saved fixture owner", inserted is RegistryMutationResult.Committed)
            ids += id
        }
        first.nativePreferences.offlineContentStore.apply {
            assertTrue(chooseRetention(OfflineContentStore.Retention.ONE_DAY))
            assertTrue(chooseDrafts(true))
        }
        val originalFirstFrontier = readyCanonicalFrontier(first, ids)
        frontiers[first] = originalFirstFrontier
        val originalRecords = ids.map { requireNotNull(first.serverRegistry.find(it)) }
        val scope = Scope(host = "same-crew-host", session = "same-session")
        val address = PaneAddress(scope, "same-pane")
        val originalActors = identities.indices.map { index ->
            val runtime = requireNotNull(first.serverRuntimeManager.find(ids[index]))
            assertEquals(ids[index], runtime.owner.serverId)
            val actor = requireNotNull(runtime.interactive.repository.readContext(scope, address.paneId))
            assertEquals(scope.host, actor.key.host)
            assertEquals(scope.session, actor.key.session)
            actor
        }
        val firstBodies = identities.indices.map { index ->
            val repository = requireNotNull(first.serverRuntimeManager.find(ids[index])).interactive.repository
            val result = repository.readPane(address, expectedContext = originalActors[index])
            assertTrue("Each owner gets its own initial pane body", result is ApiResult.Success)
            val success = result as ApiResult.Success
            assertFalse(success.value.notModified)
            assertEquals(200, success.status)
            assertEquals("body-${identities[index].key}", success.value.pane.text)
            assertEquals("same-etag", success.etag)
            assertEquals("build-${identities[index].key}", success.buildId)
            repository.retainPane(originalActors[index], success.value.pane)
            success.value
        }
        val conditionalBodies = identities.indices.map { index ->
            val repository = requireNotNull(first.serverRuntimeManager.find(ids[index])).interactive.repository
            val result = repository.readPane(address, expectedContext = originalActors[index])
            assertTrue("Each original owner receives a real conditional pane response", result is ApiResult.Success)
            val success = result as ApiResult.Success
            assertEquals(304, success.status)
            assertTrue(success.value.notModified)
            assertEquals("body-${identities[index].key}", success.value.pane.text)
            assertEquals("same-etag", success.etag)
            success.value
        }
        assertEquals(firstBodies.map { it.pane.text }, conditionalBodies.map { it.pane.text })
        identities.indices.forEach { index ->
            val repository = requireNotNull(first.serverRuntimeManager.find(ids[index])).interactive.repository
            val actor = originalActors[index]
            val retainedScope = requireNotNull(repository.retentionScope(actor))
            val offline = first.nativePreferences.offlineContentStore
            assertEquals(firstBodies[index].pane.text, offline.pane(retainedScope)?.value?.pane?.text)
            first.nativePreferences.savePaneDraft("same-draft-key", "draft-${identities[index].key}", retainedScope.owner, retainedScope)
            assertEquals("draft-${identities[index].key}", first.nativePreferences.paneDraft("same-draft-key", retainedScope.owner, retainedScope))
        }

        identities.indices.forEach { index ->
            val runtime = requireNotNull(first.serverRuntimeManager.find(ids[index]))
            val result = runtime.interactive.repository.config(scope, originalActors[index])
            assertTrue("Each owner receives its own actual config response", result is ApiResult.Success)
            val configResponse = result as ApiResult.Success
            assertEquals("build-${identities[index].key}", configResponse.buildId)
            val config = configResponse.value
            assertEquals("mux-${identities[index].key}", config.mux?.name)
            assertEquals(index == 0, config.mux?.supportsNew("paneLayout"))
            assertEquals(index == 1, config.mux?.supportsNew("portableLayouts"))
            assertEquals(index == 2, config.mux?.supportsNew("agentAutomation"))
        }

        val receiptRows = identities.indices.map { index ->
            val runtime = requireNotNull(first.serverRuntimeManager.find(ids[index]))
            val actor = originalActors[index]
            val owner = requireNotNull(ScopedControlReceiptOwner.from(actor, ScopedControlReceiptStore.PANE_METADATA))
            val row = ScopedControlReceipt(
                owner = owner,
                version = actor.custodyVersion,
                requestId = "same-valid-request-id",
                bodySha256 = ScopedControlReceiptStore.bodySha256("same typed request body".encodeToByteArray()),
            )
            assertEquals(ScopedControlReceiptReservation.Reserved,
                first.scopedControlReceiptStore.reserve(runtime.interactive.repository, actor, row))
            row
        }
        assertEquals("Equal valid IDs and body hashes remain independently reserved per saved route",
            3, receiptRows.map { it.owner.route?.serverId }.distinct().size)
        assertFalse("A foreign actor cannot CAS/acknowledge a sibling receipt",
            first.scopedControlReceiptStore.acknowledgeTerminal(
                requireNotNull(first.serverRuntimeManager.find(ids[1])).interactive.repository,
                originalActors[1], receiptRows[0],
            ))

        // Rebuild from the same encrypted application files; this is controlled local reconstruction.
        closeGraph(first)
        val cold = app.reconstructReadyGraph()
        assertTrue(cold.savedServerManagementEnabled)
        val originalColdFrontier = readyCanonicalFrontier(cold, ids)
        frontiers[cold] = originalColdFrontier
        originalRecords.forEach { before ->
            val after = requireNotNull(cold.serverRegistry.find(before.serverId))
            assertEquals("The new encrypted-registry backend preserves the exact original credential revision",
                before.credentialRevision, after.credentialRevision)
            assertEquals(before.credentialIncarnationId, after.credentialIncarnationId)
            assertEquals(before.activeConnection?.origin, after.activeConnection?.origin)
            assertEquals(before.activeConnection?.label, after.activeConnection?.label)
            assertEquals(before.activeConnection?.token, after.activeConnection?.token)
        }
        val coldActors = identities.indices.map { index ->
            val runtime = requireNotNull(cold.serverRuntimeManager.find(ids[index]))
            requireNotNull(runtime.interactive.repository.readContext(scope, address.paneId))
        }
        val proposalRows = identities.indices.map { index ->
            val actor = coldActors[index]
            receiptRows[index].copy(
                owner = requireNotNull(ScopedControlReceiptOwner.from(actor, ScopedControlReceiptStore.PANE_METADATA)),
                version = actor.custodyVersion,
                requestId = receiptRows[index].requestId,
            )
        }
        identities.indices.forEach { index ->
            val repository = requireNotNull(cold.serverRuntimeManager.find(ids[index])).interactive.repository
            val actor = coldActors[index]
            val retainedScope = requireNotNull(repository.retentionScope(actor))
            assertEquals("Encrypted retained pane is still exact to ${identities[index].key}",
                "body-${identities[index].key}", cold.nativePreferences.offlineContentStore.pane(retainedScope)?.value?.pane?.text)
            assertEquals("Encrypted draft is still exact to ${identities[index].key}",
                "draft-${identities[index].key}", cold.nativePreferences.paneDraft("same-draft-key", retainedScope.owner, retainedScope))
            assertEquals("The reconstructed encrypted draft row is present without consulting the facade's RAM copy",
                "draft-${identities[index].key}", cold.nativePreferences.offlineContentStore.draft(
                    encryptedDraftKey("same-draft-key", retainedScope), retainedScope.owner, retainedScope,
                ))
            val pending = cold.scopedControlReceiptStore.pending(receiptRows[index].owner) as ScopedControlReceiptRead.Available
            assertEquals("A reconstructed pending receipt remains UNKNOWN and exact", "unknown", pending.rows.single().state)
            assertEquals(receiptRows[index].requestId, pending.rows.single().requestId)
            assertEquals("Same-route replay remains the exact UNKNOWN row; no request is replayed",
                ScopedControlReceiptReservation.Unresolved(pending.rows.single()),
                cold.scopedControlReceiptStore.reserve(repository, actor, proposalRows[index]))
            val foreign = cold.scopedControlReceiptStore.pending(receiptRows[(index + 1) % 3].owner) as ScopedControlReceiptRead.Available
            assertEquals(1, foreign.rows.size)
            assertEquals(receiptRows[(index + 1) % 3].owner, foreign.rows.single().owner)
            assertEquals("unknown", foreign.rows.single().state)
        }
        val coldReads = identities.indices.map { index ->
            val repository = requireNotNull(cold.serverRuntimeManager.find(ids[index])).interactive.repository
            val result = repository.readPane(address, expectedContext = coldActors[index])
            assertTrue(result is ApiResult.Success)
            val success = result as ApiResult.Success
            assertFalse("A cold graph has no process-local pane cache", success.value.notModified)
            assertEquals("body-${identities[index].key}", success.value.pane.text)
            success
        }
        assertEquals(listOf("build-alpha", "build-beta", "build-gamma"), coldReads.map { it.buildId })

        val aRecord = requireNotNull(cold.serverRegistry.find(ids[0]))
        assertEquals("Removal is captured against A's committed credential incarnation", aRecord.credentialIncarnationId,
            originalColdFrontier.runtimes.single { it.owner.serverId == ids[0] }.owner.credentialIncarnation)
        val bRuntime = requireNotNull(cold.serverRuntimeManager.find(ids[1]))
        val aRuntime = requireNotNull(cold.serverRuntimeManager.find(ids[0]))
        val originalBActor = coldActors[1]
        val originalBScope = requireNotNull(bRuntime.interactive.repository.retentionScope(originalBActor))
        val originalBRetained = requireNotNull(cold.nativePreferences.offlineContentStore.pane(originalBScope)).value
        val originalBDraft = cold.nativePreferences.paneDraft("same-draft-key", originalBScope.owner, originalBScope)
        val originalBReceipt = (cold.scopedControlReceiptStore.pending(receiptRows[1].owner) as ScopedControlReceiptRead.Available)
            .rows.single()
        assertEquals("unknown", originalBReceipt.state)
        val originalAActor = coldActors[0]
        val originalAScope = requireNotNull(requireNotNull(cold.serverRuntimeManager.find(ids[0])).interactive.repository.retentionScope(originalAActor))
        val originalAReceiptOwner = receiptRows[0].owner
        val removalRevision = cold.dashboardNavigation.capture().revision
        val initialRemoval = cold.serverRemovalCoordinator.remove(aRecord, removalRevision)
        val removalStatus = completeOneLocalRemoval(cold, originalColdFrontier, aRecord, initialRemoval)
        assertEquals("remove", removalStatus.kind)
        assertTrue(removalStatus.complete)
        assertNull(cold.serverRegistry.find(ids[0]))
        assertNull("A-only retirement removes A retained pane custody", cold.nativePreferences.offlineContentStore.pane(originalAScope))
        assertEquals("A-only retirement removes A's route-scoped draft", "",
            cold.nativePreferences.paneDraft("same-draft-key", originalAScope.owner, originalAScope))
        val retiredAReceipt = (cold.scopedControlReceiptStore.pending(originalAReceiptOwner) as ScopedControlReceiptRead.Available)
            .rows.single()
        assertEquals("Removal keeps A's ambiguous receipt in UNKNOWN custody", "unknown", retiredAReceipt.state)
        assertTrue("A's receipt remains bound to A's retired route", retiredAReceipt.owner.route?.serverId == ids[0])
        assertTrue("No receipt was acknowledged or replayed during removal", when (
            val read = cold.scopedControlReceiptStore.pending(originalAReceiptOwner)
        ) {
            is ScopedControlReceiptRead.Available -> read.rows.singleOrNull() == retiredAReceipt
            ScopedControlReceiptRead.Unavailable -> false
        })
        assertTrue("The captured B actor remains current across A retirement", bRuntime.interactive.repository.isCurrent(originalBActor))
        assertEquals("B retained pane body and provenance remain exact", originalBRetained,
            cold.nativePreferences.offlineContentStore.pane(originalBScope)?.value)
        assertEquals("B's encrypted draft remains exact", originalBDraft,
            cold.nativePreferences.paneDraft("same-draft-key", originalBScope.owner, originalBScope))
        assertEquals("A retirement preserves B's durable encrypted draft row, independent of facade RAM",
            originalBDraft, cold.nativePreferences.offlineContentStore.draft(
                encryptedDraftKey("same-draft-key", originalBScope), originalBScope.owner, originalBScope,
            ))
        assertNotNull("B had durable retained content before A retired", originalBRetained.pane)
        assertNotNull("B had a durable draft before A retired", originalBDraft)
        val bReadAfterARemoval = bRuntime.interactive.repository.readPane(address, expectedContext = originalBActor)
        assertTrue("The original B actor can still perform its own conditional read", bReadAfterARemoval is ApiResult.Success)
        val bConditional = bReadAfterARemoval as ApiResult.Success
        assertEquals(304, bConditional.status)
        assertTrue(bConditional.value.notModified)
        assertEquals("body-beta", bConditional.value.pane.text)
        val postRemovalBReceipt = (cold.scopedControlReceiptStore.pending(originalBReceipt.owner) as ScopedControlReceiptRead.Available)
            .rows.single()
        assertEquals(originalBReceipt, postRemovalBReceipt)
        assertTrue("B's original receipt remains UNKNOWN and cannot be acknowledged by the removed A actor",
            postRemovalBReceipt.state == "unknown" && !cold.scopedControlReceiptStore.acknowledgeTerminal(
                aRuntime.interactive.repository,
                originalAActor, postRemovalBReceipt,
            ))
        assertTrue("All A lanes from the pre-removal graph acknowledge disposal",
            originalColdFrontier.runtimes.single { it.owner.serverId == ids[0] }.lanes().all { it.repository.disposalComplete })
        assertTrue("B's committed credential remains unchanged", cold.serverRegistry.find(ids[1])?.activeConnection?.token == identities[1].token)

        val wire = app.https.takeRequests(13)
        assertEquals("No pairing, mutation, revoke or receipt replay is issued by local retirement", 13, wire.size)
        identities.forEachIndexed { index, identity ->
            val mount = Uri.parse(urls[index]).encodedPath
            val paneRequests = wire.filter { it.url.encodedPath == mount + "api/pane/same-pane" }
            val expectedCount = if (index == 1) 4 else 3
            assertEquals("Each owner receives its own initial, conditional and cold pane requests", expectedCount, paneRequests.size)
            val expectedEtags = if (index == 1) listOf(null, "same-etag", null, "same-etag") else listOf(null, "same-etag", null)
            assertEquals(expectedEtags, paneRequests.map { it.headers["If-None-Match"] })
            assertTrue(paneRequests.all { it.headers["Authorization"] == "Bearer ${identity.token}" })
            assertTrue(paneRequests.all { it.url.queryParameter("host") == scope.host && it.url.queryParameter("session") == scope.session })
            val configs = wire.filter { it.url.encodedPath == mount + "api/config" }
            assertEquals(1, configs.size)
            assertEquals("Bearer ${identity.token}", configs.single().headers["Authorization"])
            assertEquals(scope.host, configs.single().url.queryParameter("host"))
            assertEquals(scope.session, configs.single().url.queryParameter("session"))
        }
    }

    private fun closeGraph(graph: AppContainer) {
        if (graph in closedGraphs) return
        var failure: Throwable? = null
        val frontier = frontiers[graph] ?: try {
            // A failed setup can precede normal capture. Join existing construction before
            // taking the fallback references; never accept an early empty runtime snapshot.
            awaitOnMainPump { graph.serverRuntimeManager.awaitQueuedReconciliationForTesting() }
            captureFrontier(graph).also { frontiers[graph] = it }
        } catch (error: Throwable) {
            failure = error
            GraphFrontier(emptyList(), emptyList(), emptyList())
        }
        try { graph.operatorTypefaceRestorer.close() }
        catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        try {
            awaitOriginalFrontier(graph, frontier)
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
        }
        try { graph.serverRuntimeManager.close() }
        catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        try { awaitProjectionFrontier(frontier) }
        catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        frontier.lanes.forEach { lane ->
            try { assertTrue("Every runtime lane completes disposal", lane.repository.disposalComplete) }
            catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        }
        if (failure == null) closedGraphs += graph
        failure?.let { throw AssertionError("Saved runtime graph cleanup failed", it) }
    }

    private fun encryptedDraftKey(key: String, scope: RetainedReadScope): String {
        val route = requireNotNull(scope.savedServerRoute)
        return "draft:server-route:v1:${route.routeHash}:${route.ownerHash}:$key"
    }

    private data class GraphFrontier(
        val runtimes: List<ServerRuntime>,
        val lanes: List<ServerRuntimeLane>,
        val projections: List<RegistryServerConnectionStore>,
    )

    /** reconcileNow may coalesce with an active drainer and return before installation. */
    private fun readyCanonicalFrontier(graph: AppContainer, ids: List<ServerId>): GraphFrontier {
        val expectedRecords = graph.serverRegistry.capture().records
        assertEquals("Readiness starts from the three already-committed explicit saved IDs",
            ids.toSet(), expectedRecords.map { it.serverId }.toSet())
        awaitOnMainPump {
            graph.serverRuntimeManager.reconcileNow()
            graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
        }
        // Exactly one capture follows the actual queued production construction frontier.
        // No sleep/find retry loop, destination creation, selected owner or successor lookup.
        return captureFrontier(graph).also { frontier ->
            assertEquals(ids.toSet(), frontier.runtimes.map { it.owner.serverId }.toSet())
            assertEquals(3, frontier.runtimes.size)
            assertEquals(9, frontier.lanes.size)
            assertEquals(9, frontier.projections.size)
            assertEquals(9, frontier.lanes.map { it.repository.laneId }.distinct().size)
            expectedRecords.forEach { record ->
                val runtime = frontier.runtimes.single { it.owner.serverId == record.serverId }
                assertEquals(record.credentialIncarnationId, runtime.owner.credentialIncarnation)
                assertSame(record.activeConnection, runtime.record.activeConnection)
                val canonical = runtime.lanes()
                assertEquals(3, canonical.size)
                assertEquals(setOf(ServerRuntimeLaneKind.OVERVIEW, ServerRuntimeLaneKind.INTERACTIVE,
                    ServerRuntimeLaneKind.BACKGROUND), canonical.map { it.kind }.toSet())
                canonical.forEach { lane ->
                    assertEquals(runtime.owner, lane.owner)
                    val committed = lane.connectionStore.captureServerCommitted()
                    assertEquals(record.serverId, committed.serverId)
                    assertEquals(record.credentialRevision, committed.credentialRevision)
                    assertEquals(record.credentialIncarnationId, committed.credentialIncarnationId)
                    assertSame(record.activeConnection, committed.connection)
                }
            }
        }
    }

    private fun captureFrontier(graph: AppContainer): GraphFrontier {
        val runtimes = graph.serverRuntimeManager.all()
        val lanes = runtimes.flatMap { it.lanes() }
        return GraphFrontier(runtimes, lanes, lanes.map { it.connectionStore }.distinct())
    }

    private fun awaitOriginalFrontier(graph: AppContainer, frontier: GraphFrontier) = awaitOnMainPump {
        graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
        frontier.projections.forEach { it.awaitPublicationForTesting() }
    }

    private fun awaitProjectionFrontier(frontier: GraphFrontier) = awaitOnMainPump {
        frontier.projections.forEach { it.awaitPublicationForTesting() }
    }

    private fun awaitOnMainPump(join: () -> Unit) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ms032-original-frontier").apply { isDaemon = true }
        }
        try {
            val result = worker.submit<Unit> { join() }
            while (!result.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("Original runtime and projection frontiers join within the existing ten-second bound",
                result.isDone && System.nanoTime() < deadline)
            result.get(0, TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
    }

    private fun completeOneLocalRemoval(
        graph: AppContainer,
        frontier: GraphFrontier,
        original: ServerRegistryRecord,
        initial: SavedServerRemovalResult,
    ): SavedServerRemovalStatus {
        val initialStatus = when (initial) {
            is SavedServerRemovalResult.Completed -> initial.status
            is SavedServerRemovalResult.Pending -> initial.status
            else -> throw AssertionError("Exact original-owner removal did not commit: $initial")
        }
        val connection = requireNotNull(original.activeConnection)
        val expectedOwner = removalOriginalOwner(connection, original.credentialIncarnationId)
        val expectedOrigin = original.savedServer.normalizedBaseUrl.value
        val originalReceipt = graph.serverRegistry.removalReceipts().single { it.operationId == initialStatus.operationId }
        assertEquals(original.serverId, initialStatus.serverId)
        assertEquals(expectedOrigin, initialStatus.origin)
        assertEquals("remove", initialStatus.kind)
        assertEquals(original.serverId.value, originalReceipt.serverId)
        assertEquals(original.credentialRevision, originalReceipt.credentialRevision)
        assertEquals(original.credentialIncarnationId, originalReceipt.credentialIncarnation)
        assertEquals(expectedOrigin, originalReceipt.origin)
        assertEquals(expectedOwner, originalReceipt.originalOwner)
        assertEquals("remove", originalReceipt.kind)
        assertEquals(initialStatus.operationId, originalReceipt.operationId)
        var completed = initialStatus
        if (initial is SavedServerRemovalResult.Pending) {
            assertFalse(initialStatus.complete)
            assertTrue("Only the documented original admission/runtime cleanup boundary may remain: ${initialStatus.pendingStep}",
                initialStatus.pendingStep in setOf("original-admission", "original-runtimes"))
            val aLanes = frontier.runtimes.single { it.owner.serverId == original.serverId }.lanes()
            assertEquals("The retry joins the three captured original-owner lanes", 3, aLanes.size)
            val retry = retryAfterOriginalFrontier(graph, frontier, aLanes, initialStatus.operationId)
            assertTrue("One exact same-operation off-main local retry durably completes cleanup: $retry",
                retry is SavedServerRemovalResult.Completed && retry.status.complete)
            completed = (retry as SavedServerRemovalResult.Completed).status
        }
        assertEquals(initialStatus.operationId, completed.operationId)
        assertEquals(original.serverId, completed.serverId)
        assertEquals(expectedOrigin, completed.origin)
        assertEquals("remove", completed.kind)
        assertTrue(completed.complete)
        assertNull(completed.pendingStep)
        val durableReceipt = graph.serverRegistry.removalReceipts().single { it.operationId == initialStatus.operationId }
        assertEquals(original.serverId.value, durableReceipt.serverId)
        assertEquals(original.credentialRevision, durableReceipt.credentialRevision)
        assertEquals(original.credentialIncarnationId, durableReceipt.credentialIncarnation)
        assertEquals(expectedOrigin, durableReceipt.origin)
        assertEquals(expectedOwner, durableReceipt.originalOwner)
        assertEquals("remove", durableReceipt.kind)
        assertEquals(initialStatus.operationId, durableReceipt.operationId)
        assertEquals(durableReceipt.requiredSteps.toSet(), durableReceipt.completedSteps.toSet())
        assertTrue("The durable receipt records every required cleanup ACK", durableReceipt.complete)
        val originalLanes = frontier.runtimes.single { it.owner.serverId == original.serverId }.lanes()
        assertEquals(3, originalLanes.size)
        originalLanes.forEach { lane ->
            assertTrue("Each original-owner repository acknowledges disposal", lane.repository.disposalComplete)
        }
        return completed
    }

    private fun retryAfterOriginalFrontier(
        graph: AppContainer,
        frontier: GraphFrontier,
        originalLanes: List<ServerRuntimeLane>,
        operationId: String,
    ): SavedServerRemovalResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        assertEquals("Retry scope is the three captured original-owner lanes", 3, originalLanes.size)
        assertTrue("Every original lane projection belongs to the captured graph frontier",
            originalLanes.all { lane -> frontier.projections.any { it === lane.connectionStore } })
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ms032-removal-retry").apply { isDaemon = true }
        }
        try {
            val result = worker.submit<SavedServerRemovalResult> {
                graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
                val retried = graph.serverRemovalCoordinator.retry(operationId)
                graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
                retried
            }
            while (!result.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("The original manager/projection frontier and single cleanup retry finish within one 10-second deadline",
                result.isDone && System.nanoTime() < deadline)
            return result.get(0, TimeUnit.SECONDS)
        } finally {
            worker.shutdownNow()
        }
    }
}

/** The only injected pieces are deterministic AES-GCM crypto and a pinned HTTPS test client. */
class SavedServerM1ContentIsolationApplication : DefaultStartupApplication() {
    internal val https by lazy { SameOriginContentIsolationHttpsFixture() }
    internal var reconstructedGraph: AppContainer? = null

    override fun createContainer(): AppContainer = AppContainer(this, cipher, https.client).also { graph ->
        graph.legacyMigrationSource.save(Connection(
            graph.originValidator.requireValid(https.baseUrl(https.identities.first())),
            "original fixture", https.identities.first().token,
        ))
    }

    internal fun reconstructReadyGraph(): AppContainer = AppContainer(this, cipher, https.client).also { graph ->
        EncryptedServerRegistryStore.forgetBackendForTesting(
            getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE),
        )
        graph.initializeStartupMigration()
        graph.resumeServerServices()
        reconstructedGraph = graph
    }
}

/** One TLS listener. Its only dispatch key is the actual HTTP request mount. */
internal class SameOriginContentIsolationHttpsFixture : Closeable {
    internal data class Identity(val key: String, val mount: String, val token: String,
        val paneId: String = "same-pane", val sessionId: String = "same-session")
    val identities = listOf(
        Identity("alpha", "/alpha/collie/", "content-token-alpha"),
        Identity("beta", "/beta/collie/", "content-token-beta"),
        Identity("gamma", "/gamma/collie/", "content-token-gamma"),
    )
    private val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    private val server = MockWebServer().apply { useHttps(serverTls.sslSocketFactory()); start() }
    val client: OkHttpClient = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val seen = CopyOnWriteArrayList<RecordedRequest>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request
                val identity = identities.singleOrNull { request.url.encodedPath.startsWith(it.mount) }
                    ?: return MockResponse.Builder().code(404).body("unknown mount").build()
                val config = identities.indexOf(identity) % 3
                return when {
                    request.url.encodedPath == identity.mount + "api/pane/${identity.paneId}" -> {
                        if (request.headers["If-None-Match"] == "same-etag") MockResponse.Builder().code(304)
                            .setHeader("ETag", "same-etag").setHeader("X-Collie-Build", "build-${identity.key}").build()
                        else MockResponse.Builder().setHeader("Content-Type", "application/json")
                            .setHeader("ETag", "same-etag").setHeader("X-Collie-Build", "build-${identity.key}")
                            .body("""{"paneId":"${identity.paneId}","text":"body-${identity.key}","truncated":false,"revision":1}""").build()
                    }
                    request.url.encodedPath == identity.mount + "api/config" -> {
                        val caps = when (config) {
                            0 -> "\"paneLayout\":true,\"portableLayouts\":false,\"agentAutomation\":false"
                            1 -> "\"paneLayout\":false,\"portableLayouts\":true,\"agentAutomation\":false"
                            else -> "\"paneLayout\":false,\"portableLayouts\":false,\"agentAutomation\":true"
                        }
                        MockResponse.Builder().setHeader("Content-Type", "application/json")
                            .setHeader("X-Collie-Build", "build-${identity.key}")
                            .body("""{"mux":{"name":"mux-${identity.key}","capabilities":{$caps}}}""").build()
                    }
                    else -> MockResponse.Builder().code(404).body("unhandled ${request.url.encodedPath}").build()
                }
            }
        }
    }

    fun baseUrl(identity: Identity): String = server.url(identity.mount).toString()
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
