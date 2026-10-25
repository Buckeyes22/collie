package com.lateapex.collie.data

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.SavedPairingCompositionApplication
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OriginValidator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Complete production container cleanup binding, actual runtime lanes and encrypted stores. */
@RunWith(RobolectricTestRunner::class)
@Config(application = SavedPairingCompositionApplication::class)
class SavedServerRemovalCompositionTest {
    private val app get() = ApplicationProvider.getApplicationContext<SavedPairingCompositionApplication>()
    @After fun closeFixture() {
        app.container.serverRemovalCoordinator.beforeCleanupForTesting = {}
        app.https.close()
    }

    @Test fun removalClosesTwoOriginalDestinationLanesAndPreservesReadableSibling() = runBlocking<Unit> {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val sibling = addTarget()
        val first = requireNotNull(graph.serverRuntimeManager.open(original))
        val second = requireNotNull(graph.serverRuntimeManager.open(original))
        val firstActor = requireNotNull(first.repository.readContext())
        val secondActor = requireNotNull(second.repository.readContext())
        assertNotSame(firstActor.laneId, secondActor.laneId)
        val siblingLane = requireNotNull(graph.serverRuntimeManager.open(sibling))
        val siblingActor = requireNotNull(siblingLane.repository.readContext())
        val result = graph.serverRemovalCoordinator.remove(original)
        assertNull(graph.serverRegistry.find(original.serverId))
        assertFalse(first.repository.isCurrent(firstActor))
        assertFalse(second.repository.isCurrent(secondActor))
        val completed = complete(result)
        assertTrue(completed.status.complete)
        assertTrue(first.repository.disposalComplete)
        assertTrue(second.repository.disposalComplete)
        assertSame(sibling.connection, graph.serverRegistry.find(sibling.serverId)?.connection)
        assertTrue(siblingLane.repository.isCurrent(siblingActor))
        app.https.endpoints[1].success(app.https.endpoints[1].snapshotResponse())
        assertTrue(siblingLane.repository.snapshot(Scope(), siblingActor) is ApiResult.Success)
        assertEquals(0, app.https.endpoints[0].server.requestCount)
        assertEquals(1, app.https.endpoints[1].server.requestCount)
        graph.serverRuntimeManager.dispose(siblingLane)
    }

    @Test fun everyDurableCleanupBoundaryRemainsRetiredAndRequiresExplicitOriginalRetry() {
        val graph = app.container
        val sibling = graph.serverRegistry.capture().records.single()
        val boundaries = listOf("original-admission", "original-runtimes") + SavedServerRemovalCoordinator.REQUIRED_STORE_STEPS.sorted()
        for (boundary in boundaries) {
            val target = addTarget()
            var reached = false
            graph.serverRemovalCoordinator.beforeCleanupForTesting = {
                if (it == boundary) { reached = true; error("Controlled local cleanup interruption") }
            }
            val result = graph.serverRemovalCoordinator.remove(target)
            assertTrue("$boundary must be a visible pending cleanup", result is SavedServerRemovalResult.Pending)
            val pending = (result as SavedServerRemovalResult.Pending).status
            assertTrue("Injected boundary $boundary must actually be reached; pending=${pending.pendingStep}; failure=${graph.serverRemovalCoordinator.lastCleanupFailureForTesting}", reached)
            assertEquals(boundary, pending.pendingStep)
            assertNull("$boundary cannot resurrect the credential", graph.serverRegistry.find(target.serverId))
            val receipt = graph.serverRegistry.removalReceipts().single { it.operationId == pending.operationId }
            assertFalse(receipt.complete)
            assertFalse("The reached injected boundary cannot be acknowledged", boundary in receipt.completedSteps)
            assertEquals(target.credentialIncarnationId, receipt.credentialIncarnation)
            graph.serverRemovalCoordinator.beforeCleanupForTesting = {}
            val completed = complete(graph.serverRemovalCoordinator.retry(pending.operationId))
            assertTrue(completed.status.complete)
            assertNull(graph.serverRegistry.find(target.serverId))
            assertSame(sibling.connection, graph.serverRegistry.find(sibling.serverId)?.connection)
        }
        assertEquals("Local retirement/retry performs no HTTP mutation", 0, app.https.endpoints.sumOf { it.server.requestCount })
    }

    @Test fun repairRetiresOnlyOriginalCredentialAndReportsOldCleanupPendingIndependently() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val originalLane = requireNotNull(graph.serverRuntimeManager.open(original))
        val actor = requireNotNull(originalLane.repository.readContext())
        val replacement = Connection(original.normalizedBaseUrl, "new phone", "new-token")
        graph.serverRemovalCoordinator.beforeCleanupForTesting = { if (it == "pane-pins") error("Controlled original-owner cleanup interruption") }
        val committed = graph.serverRemovalCoordinator.replaceCredential(witness(original), replacement)
        assertTrue(committed.mutation is RegistryMutationResult.Committed)
        val pending = requireNotNull(committed.retirement)
        assertEquals("repair", pending.kind)
        assertFalse(pending.complete)
        assertEquals("pane-pins", pending.pendingStep)
        assertFalse(originalLane.repository.isCurrent(actor))
        assertSame(replacement, graph.serverRegistry.find(original.serverId)?.connection)
        assertNotEquals(original.credentialIncarnationId, graph.serverRegistry.find(original.serverId)?.credentialIncarnationId)
        graph.serverRemovalCoordinator.beforeCleanupForTesting = {}
        complete(graph.serverRemovalCoordinator.retry(pending.operationId))
        assertSame(replacement, graph.serverRegistry.find(original.serverId)?.connection)
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
    }

    @Test fun aStaleRemovalConfirmationCannotDeleteARepairedCredential() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val replacement = Connection(original.normalizedBaseUrl, "new phone", "new-token")
        val repaired = graph.serverRemovalCoordinator.replaceCredential(witness(original), replacement)
        assertTrue(repaired.mutation is RegistryMutationResult.Committed)
        val result = graph.serverRemovalCoordinator.remove(original)
        assertTrue(result is SavedServerRemovalResult.Conflict)
        assertSame(replacement, graph.serverRegistry.find(original.serverId)?.connection)
    }

    @Test fun originalConstructionHeldAcrossRemovalKeepsRuntimeAckPendingUntilOneExactRetry() {
        val graph = app.container
        val original = graph.serverRegistry.capture().records.single()
        val sibling = addTarget()
        val factory = (com.lateapex.collie.AppContainer::class.java.getDeclaredField("runtimeFactory\$delegate")
            .apply { isAccessible = true }.get(graph) as Lazy<*>).value as com.lateapex.collie.ServerRuntimeFactory
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val done = CountDownLatch(1)
        val held = AtomicReference<com.lateapex.collie.ServerRuntimeLane?>()
        val actor = AtomicReference<ScopedReadContext?>()
        val opened = AtomicReference<com.lateapex.collie.ui.OwnedDestinationLane?>()
        val failure = AtomicReference<Throwable?>()
        factory.beforeLanePublicationForTesting = { lane ->
            if (lane.owner.serverId == original.serverId && lane.kind == com.lateapex.collie.ServerRuntimeLaneKind.DESTINATION) {
                held.set(lane); actor.set(requireNotNull(lane.repository.readContext()))
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            }
        }
        val worker = Thread {
            try { opened.set(graph.serverRuntimeManager.open(original)) }
            catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }.apply { isDaemon = true; start() }
        try {
            pumpUntil { entered.count == 0L }
            val pending = graph.serverRemovalCoordinator.remove(original) as SavedServerRemovalResult.Pending
            val receipt = graph.serverRegistry.removalReceipts().single { it.operationId == pending.status.operationId }
            assertEquals("original-runtimes", pending.status.pendingStep)
            assertFalse("A counted original constructor cannot be ACKed early", "original-runtimes" in receipt.completedSteps)
            assertTrue(SavedServerRemovalCoordinator.REQUIRED_STORE_STEPS.all { it in receipt.completedSteps })
            assertFalse(requireNotNull(held.get()).repository.isCurrent(requireNotNull(actor.get())))
            assertNull(graph.serverRegistry.find(original.serverId))
            release.countDown(); pumpUntil { done.count == 0L }; worker.join(1_000)
            failure.get()?.let { throw AssertionError("Original construction failed", it) }
            assertNull("The late original lane cannot publish", opened.get())
            val completed = complete(pending, listOf(requireNotNull(held.get()).connectionStore))
            assertTrue(completed.status.complete)
            assertTrue(requireNotNull(held.get()).repository.disposalComplete)
            assertSame(sibling.connection, graph.serverRegistry.find(sibling.serverId)?.connection)
        } finally {
            release.countDown(); factory.beforeLanePublicationForTesting = {}
            pumpUntil { done.count == 0L }; worker.join(1_000)
        }
        assertEquals(0, app.https.endpoints.sumOf { it.server.requestCount })
    }

    private fun pumpUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!predicate() && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertTrue("Actual original cleanup frontier completed", predicate())
    }

    private fun addTarget(): ServerRegistryRecord {
        val graph = app.container
        val id = ServerId.random()
        val connection = Connection(OriginValidator().requireValid(app.https.endpoints[1].baseUrl), "sibling phone", "fixture-token-b")
        val result = graph.serverRegistry.insert(SavedServer(id, "Target", connection,
            sortOrder = graph.serverRegistry.capture().records.size))
        return (result as RegistryMutationResult.Committed).capture.find(id)!!
    }

    private fun complete(result: SavedServerRemovalResult, projections: List<RegistryServerConnectionStore> = emptyList()): SavedServerRemovalResult.Completed {
        if (result is SavedServerRemovalResult.Completed) return result
        assertTrue(result.toString(), result is SavedServerRemovalResult.Pending)
        val pending = (result as SavedServerRemovalResult.Pending).status
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Thread {
            try {
                app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                projections.forEach { it.awaitPublicationForTesting() }
            }
            catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }.apply { isDaemon = true; start() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (done.count != 0L && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle(); Thread.yield()
        }
        assertEquals(0L, done.count)
        failure.get()?.let { throw AssertionError(it) }
        val retry = app.container.serverRemovalCoordinator.retry(pending.operationId)
        assertTrue("One supported original-obligation retry must complete: $retry", retry is SavedServerRemovalResult.Completed)
        return retry as SavedServerRemovalResult.Completed
    }

    private fun witness(row: ServerRegistryRecord) = ServerConnectionWitness(row.serverId,
        row.credentialRevision, row.credentialIncarnationId, row.connection)
}
