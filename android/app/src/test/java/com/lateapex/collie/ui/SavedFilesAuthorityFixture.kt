package com.lateapex.collie.ui

import android.os.Looper
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.ServerRuntimeFactory
import com.lateapex.collie.ServerRuntimeLane
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.CollieApi
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf

/** Actual saved lanes for Files unit responses; transport integration uses separate HTTPS suites. */
internal class SavedFilesAuthorityFixture(
    val app: CollieApplication,
    first: Connection,
    private val api: CollieApi,
) : AutoCloseable {
    val originalOwner = LegacyFixtureDependencies.captureOwner(app.container, first, api)
    private val factory = runtimeFactoryForFixture(app.container) as ServerRuntimeFactory
    private val lanes = mutableListOf<ServerRuntimeLane>()
    private val owners = mutableListOf(originalOwner)
    var owner = originalOwner
        private set
    private var committedRecord = originalOwner.checkCurrent()
    var lane = factory.openOwnedLane(committedRecord)!!.also { lanes += it }
        private set
    val repository get() = lane.repository
    val images get() = lane.imageLoader
    val store get() = lane.connectionStore
    fun repositoryFor(actor: ScopedReadContext) = lanes.single { it.repository.laneId === actor.laneId }.repository

    fun enter(next: SavedFixtureOwner) {
        next.checkCurrent()
        owner = next
        lane = factory.openOwnedLane(next.checkCurrent())!!.also { lanes += it }
    }

    fun captureActivity(activity: FilesActivity, addressed: SavedFixtureOwner) {
        val destination = ActivityServerDestination.retain(activity, app.container)
        val actual = LegacyFixtureDependencies.capturedDestinationLane(app.container, addressed)
        check(actual.repository === destination.repository && actual.owner.serverId == addressed.serverId &&
            actual.owner.credentialIncarnation == addressed.credentialIncarnation)
        owner = addressed
        lane = actual
        if (actual !in lanes) lanes += actual
    }

    private fun witness(row: ServerRegistryRecord) = ServerConnectionWitness(row.serverId, row.credentialRevision,
        row.credentialIncarnationId, row.connection)

    /** Source-boundary test only: commits exact registry CAS independently of observer delivery. */
    @Synchronized fun rawReplace(replacement: Connection?): SavedCredentialReplacementResult {
        val mutation = app.container.serverRegistry.replaceCredential(witness(committedRecord), replacement)
        val committed = mutation as? RegistryMutationResult.Committed ?: error("Original fixture registry CAS refused")
        committedRecord = requireNotNull(committed.capture.find(originalOwner.serverId))
        check(committedRecord.connection === replacement)
        return SavedCredentialReplacementResult(mutation, null)
    }

    /** Management tests retain the real postcommit journal/admission/cleanup protocol. */
    @Synchronized fun managedReplace(replacement: Connection, interruptBeforeAdmission: Boolean = false): SavedCredentialReplacementResult {
        if (interruptBeforeAdmission) app.container.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
            if (step == "original-admission") error("Controlled retirement interruption")
        }
        val result = try { app.container.serverRemovalCoordinator.replaceCredential(witness(committedRecord), replacement) }
            finally { app.container.serverRemovalCoordinator.beforeCleanupForTesting = {} }
        committedRecord = requireNotNull((result.mutation as RegistryMutationResult.Committed).capture.find(originalOwner.serverId))
        check(committedRecord.connection === replacement)
        return result
    }

    fun captureSuccessor(result: SavedCredentialReplacementResult, replacement: Connection): SavedFixtureOwner =
        LegacyFixtureDependencies.captureCommittedSuccessor(app.container, owner, result, replacement, api).also { owners += it }

    fun replaceAndEnter(replacement: Connection) {
        val result = managedReplace(replacement)
        enter(captureSuccessor(result, replacement))
    }

    /** Harmless metadata publication preserves the exact credential and original actor. */
    @Synchronized fun recommitMetadata() {
        val prior = committedRecord
        val color = if (prior.savedServer.colorKey == null) "fixture-publication" else null
        val result = app.container.serverRegistry.updateMetadata(prior.serverId, prior.metadataRevision,
            ServerMetadataPatch(colorKey = FieldUpdate.Set(color))) as RegistryMutationResult.Committed
        committedRecord = requireNotNull(result.capture.find(prior.serverId))
        check(committedRecord.connection === prior.connection &&
            committedRecord.credentialIncarnationId == prior.credentialIncarnationId &&
            committedRecord.credentialRevision == prior.credentialRevision)
    }

    fun assertPublicationLocksReleased() {
        val backend = EncryptedServerRegistryStore::class.java.getDeclaredField("backend").apply { isAccessible = true }.get(app.container.serverRegistry)
        val fence = CredentialPublicationFence::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(CredentialPublicationFence)
        assertFalse("Registry persistence monitor is released before private-copy ACK", Thread.holdsLock(backend))
        assertFalse("Credential publication fence is released before private-copy ACK", Thread.holdsLock(fence))
    }

    fun joinFrontier(pumpMain: Boolean = true) {
        val captured = lanes.toList()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val joined = worker.submit {
                app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                captured.forEach { it.connectionStore.awaitPublicationForTesting() }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!joined.isDone && System.nanoTime() < deadline) {
                if (pumpMain) shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            joined.get(1, TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
    }

    fun retryManagement(result: SavedCredentialReplacementResult) {
        val retirement = requireNotNull(result.retirement)
        val worker = Executors.newSingleThreadExecutor()
        fun attempt(): SavedServerRemovalResult {
            val pending = worker.submit<SavedServerRemovalResult> { app.container.serverRemovalCoordinator.retry(retirement.operationId) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!pending.isDone && System.nanoTime() < deadline) { shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
            return pending.get(1, TimeUnit.SECONDS)
        }
        try {
            val first = attempt()
            joinFrontier()
            val final = if (first is SavedServerRemovalResult.Pending) attempt() else first
            assertTrue("Exact original retirement receipt must ACK", final is SavedServerRemovalResult.Completed)
        } finally { worker.shutdownNow() }
    }

    override fun close() {
        app.container.serverRemovalCoordinator.beforeCleanupForTesting = {}
        lanes.forEach { it.connectionStore.beforePublicationForTesting = {} }
        lanes.asReversed().forEach { factory.dispose(it) }
        // This row came from this fixture's committed CAS chain, including unadmitted ABA.
        app.container.serverRemovalCoordinator.remove(committedRecord)
        joinFrontier()
        lanes.asReversed().forEach { if (!it.repository.disposalComplete) factory.dispose(it) }
    }
}
