package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.ServerRuntimeLane
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.removalOriginalOwner
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.FilesTarget
import com.lateapex.collie.network.UnavailableFixtureApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Historical class name; restoration now exercises real saved owner lanes after cutover. */
@RunWith(RobolectricTestRunner::class)
class LegacyDestinationRestorationTest {
    @Test fun restoredParentAndUnopenedChildCannotAdoptSelectedReplacementOwnerWithEqualInnerId() {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        LegacyActivityFixture(app).use { fixture ->
            val bare = FilesActivity.intent(app, FilesTarget.Pane("equal-pane"), Scope())
            val originalFrameworkIntent = Intent(bare)
            val originalOwner = LegacyFixtureDependencies.captureOwner(app.container,
                Connection(CollieOrigin("https://original-restoration.fixture.invalid/"), "Original", "original-token"),
                UnavailableFixtureApi)
            originalOwner.envelope(NavigationTarget(NavigationTargetKind.FILES, subjectId = "equal-pane")).putOn(bare)
            val originalRecord = originalOwner.record
            joinRuntimeReadiness(app)
            val originalRuntime = requireNotNull(app.container.serverRuntimeManager.find(originalOwner.serverId))
            assertEquals(originalOwner.serverId, originalRuntime.owner.serverId)
            assertEquals(originalOwner.credentialIncarnation, originalRuntime.owner.credentialIncarnation)
            assertSame(originalOwner.connection, originalRuntime.record.connection)
            val canonicalLanes = originalRuntime.lanes().toList()
            assertEquals(3, canonicalLanes.size)
            val parent = Robolectric.buildActivity(FilesActivity::class.java, bare).create()
            val destination = ActivityServerDestination.retain(parent.get(), app.container)
            assertTrue(destination.hasLane)
            val originalDestinationLane = LegacyFixtureDependencies.capturedDestinationLane(app.container, originalOwner)
            assertSame(destination.repository, originalDestinationLane.repository)
            val originalLanes = canonicalLanes + originalDestinationLane
            assertEquals(4, originalLanes.map { it.repository.laneId }.distinct().size)
            originalLanes.forEach { lane ->
                assertEquals(originalRuntime.owner, lane.owner)
                val committed = lane.connectionStore.captureServerCommitted()
                assertEquals(originalRecord.serverId, committed.serverId)
                assertEquals(originalRecord.credentialIncarnationId, committed.credentialIncarnationId)
                assertSame(originalRecord.connection, committed.connection)
            }
            val restored = Intent(parent.get().intent)
            val child = destination.putOn(FilesActivity.intent(app, FilesTarget.Pane("equal-pane"), Scope()),
                NavigationTarget(NavigationTargetKind.FILES, subjectId = "equal-pane"))
            val savedState = Bundle()
            parent.saveInstanceState(savedState)
            parent.destroy()
            completeOriginalRemoval(app, originalRecord, originalLanes)
            assertNull(app.container.serverRuntimeManager.find(originalRecord.serverId))
            val replacement = LegacyFixtureDependencies.captureOwner(app.container,
                Connection(CollieOrigin("https://replacement.fixture.invalid/"), "Replacement", "fixture-token"),
                UnavailableFixtureApi)
            assertNotEquals(originalOwner.serverId, replacement.serverId)
            assertTrue(app.container.dashboardNavigation.select(app.container.dashboardNavigation.capture().revision,
                DashboardSelection.OneServer(replacement.serverId)) is NavigationMutationResult.Committed)
            val navigation = app.container.dashboardNavigation.capture()
            for ((intent, state) in listOf(restored to null, child to null, originalFrameworkIntent to savedState)) {
                val activity = Robolectric.buildActivity(FilesActivity::class.java, intent).create(state)
                try {
                    assertFalse("Original or missing address cannot borrow replacement credentials",
                        ActivityServerDestination.retain(activity.get(), app.container).hasLane)
                    assertEquals(navigation, app.container.dashboardNavigation.capture())
                } finally { activity.destroy() }
            }
            val freshIntent = replacement.envelope(NavigationTarget(
                NavigationTargetKind.FILES, subjectId = "equal-pane",
            )).putOn(FilesActivity.intent(app, FilesTarget.Pane("equal-pane"), Scope()))
            val fresh = Robolectric.buildActivity(FilesActivity::class.java, freshIntent).create()
            try {
                val exact = ActivityServerDestination.retain(fresh.get(), app.container)
                assertTrue("A deliberate explicit replacement entry captures its own owner", exact.hasLane)
                assertEquals(replacement.serverId, exact.serverId)
                assertEquals(replacement.credentialIncarnation, exact.credentialIncarnation)
                assertSame(replacement.connection, exact.repository.readContext()!!.connection)
            } finally { fresh.destroy() }
        }
    }

    /** Existing readiness join now runs off Main with a finite five-second fixture bound. */
    private fun joinRuntimeReadiness(app: CollieApplication) {
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        try {
            val ready = worker.submit { app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting() }
            awaitMain(ready, deadline, "Actual original runtime construction must finish")
        } finally { worker.shutdownNow() }
    }

    /** All references were captured before parent destruction; never re-resolve an old or selected lane. */
    private fun completeOriginalRemoval(
        app: CollieApplication,
        original: ServerRegistryRecord,
        originalLanes: List<ServerRuntimeLane>,
    ) {
        val graph = app.container
        val originalCustodyOwner = removalOriginalOwner(requireNotNull(original.connection), original.credentialIncarnationId)
        val previousOperations = graph.serverRegistry.removalReceipts().map { it.operationId }.toSet()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val remove = worker.submit<SavedServerRemovalResult> {
                graph.serverRemovalCoordinator.remove(original)
            }
            val initial = awaitMain(remove, deadline, "Exact original removal must return its actual result")
            val operationId = when (initial) {
                is SavedServerRemovalResult.Completed -> initial.status.operationId
                is SavedServerRemovalResult.Pending -> initial.status.operationId
                else -> throw AssertionError("Original removal cannot be replaced by another outcome: $initial")
            }
            assertFalse("This remove must create its own original receipt", operationId in previousOperations)
            fun originalReceipt() = graph.serverRegistry.removalReceipts().single { it.operationId == operationId }.also {
                assertEquals(original.serverId.value, it.serverId)
                assertEquals("remove", it.kind)
                assertEquals(original.credentialRevision, it.credentialRevision)
                assertEquals(original.credentialIncarnationId, it.credentialIncarnation)
                assertEquals(originalCustodyOwner, it.originalOwner)
            }
            originalReceipt()
            val removal = if (initial is SavedServerRemovalResult.Pending) {
                assertEquals(original.serverId, initial.status.serverId)
                assertEquals("remove", initial.status.kind)
                assertFalse(initial.status.complete)
                assertTrue("Only original admission/runtime ACK may still be in flight: ${initial.status.pendingStep}",
                    initial.status.pendingStep in setOf("original-admission", "original-runtimes"))
                val frontier = worker.submit {
                    graph.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                    originalLanes.forEach { it.connectionStore.awaitPublicationForTesting() }
                }
                awaitMain(frontier, deadline, "The captured original runtime and all four projection frontiers must ACK")
                assertTrue("Only the remaining original five-second cleanup budget permits one local retry",
                    System.nanoTime() < deadline)
                val retry = worker.submit<SavedServerRemovalResult> {
                    graph.serverRemovalCoordinator.retry(operationId)
                }
                awaitMain(retry, deadline, "One exact original-receipt cleanup retry must finish")
            } else initial
            assertTrue("All original cleanup completes within the single five-second fixture bound", System.nanoTime() < deadline)
            assertTrue("Exact original cleanup must complete: $removal; " +
                "failure=${graph.serverRemovalCoordinator.lastCleanupFailureForTesting}",
                removal is SavedServerRemovalResult.Completed)
            val status = (removal as SavedServerRemovalResult.Completed).status
            assertEquals(operationId, status.operationId)
            assertEquals(original.serverId, status.serverId)
            assertEquals("remove", status.kind)
            assertTrue(status.complete)
            assertTrue("The actual original durable receipt contains every cleanup ACK", originalReceipt().complete)
            assertNull(graph.serverRegistry.find(original.serverId))
            assertTrue(graph.serverRemovalCoordinator.pending().isEmpty())
            originalLanes.forEach { assertTrue("Every original repository finishes disposal before replacement", it.repository.disposalComplete) }
        } finally { worker.shutdownNow() }
    }

    private fun <T> awaitMain(future: Future<T>, deadline: Long, message: String): T {
        while (!future.isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.yield()
        }
        assertTrue("$message within the bounded original operation", future.isDone && System.nanoTime() < deadline)
        return future.get(0, TimeUnit.SECONDS)
    }
}
