package com.lateapex.collie.data

import android.content.Context
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.lateapex.collie.AppContainer
import com.lateapex.collie.SavedPairingCompositionApplication
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.Config

/** Reconstituted whole process graph; actual production startup and every real retirement binding. */
@RunWith(RobolectricTestRunner::class)
@Config(application = RemovalStartupRecoveryApplication::class)
class SavedServerRemovalStartupRecoveryTest {
    private val app get() = ApplicationProvider.getApplicationContext<RemovalStartupRecoveryApplication>()
    private val graphs = mutableListOf<AppContainer>()
    @After fun close() {
        app.failProxyCleanup = false
        graphs.asReversed().forEach { it.operatorTypefaceRestorer.close(); it.serverRuntimeManager.close() }
        app.https.close()
    }

    @Test fun productionColdResumeKeepsRemovalAbsentAndUnknownThenExactRetryCompletesAcrossAnotherBoot() = runBlocking<Unit> {
        val old = app.container.also(graphs::add)
        val original = old.serverRegistry.capture().records.single()
        val siblingId = ServerId.random()
        val siblingConnection = Connection(OriginValidator().requireValid(app.https.endpoints[1].baseUrl), "sibling", "fixture-token-b")
        old.serverRegistry.insert(SavedServer(siblingId, "Sibling", siblingConnection, sortOrder = 1))
        val lane = requireNotNull(old.serverRuntimeManager.open(original))
        lane.repository.selectSubject(Scope(), "original-pane")
        val actor = requireNotNull(lane.repository.readContext(Scope(), "original-pane"))
        val owner = requireNotNull(ScopedControlReceiptOwner.from(actor, ScopedControlReceiptStore.PANE_METADATA))
        val row = ScopedControlReceipt(owner, actor.custodyVersion, "original-unknown", "a".repeat(64))
        assertEquals(ScopedControlReceiptReservation.Reserved, old.scopedControlReceiptStore.reserve(lane.repository, actor, row))
        old.serverRemovalCoordinator.beforeCleanupForTesting = { if (it == "proxy-identity") error("Process interrupted before exact proxy cleanup") }
        val pending = old.serverRemovalCoordinator.remove(original) as SavedServerRemovalResult.Pending
        assertNull(old.serverRegistry.find(original.serverId))
        assertFalse(lane.repository.isCurrent(actor))
        assertEquals("unknown", (old.scopedControlReceiptStore.pending(owner) as ScopedControlReceiptRead.Available).rows.single().state)
        old.serverRemovalCoordinator.beforeCleanupForTesting = {}
        // This simulates process reconstruction, never replacement of a live graph for A cleanup.
        closeGraph(old)
        assertTrue(lane.repository.disposalComplete)
        assertNull(old.serverRuntimeManager.open(requireNotNull(old.serverRegistry.find(siblingId))))

        app.failProxyCleanup = true
        val cold = app.reconstruct().also(graphs::add)
        assertTrue(cold.initializeStartupMigration() is StartupMigrationState.Ready)
        assertNull(cold.serverRegistry.find(original.serverId))
        cold.resumeServerServices() // Actual production dispatch -> resumeRetired(), all real steps.
        val current = cold.serverRegistry.removalReceipts().single { it.operationId == pending.status.operationId }
        assertEquals(SavedServerRemovalCoordinator.REQUIRED_STORE_STEPS + setOf("original-admission", "original-runtimes"), current.requiredSteps.toSet())
        assertFalse(current.complete)
        assertFalse("A real encrypted cleanup failure cannot become a durable ACK", "proxy-identity" in current.completedSteps)
        assertTrue("Other independent cleanup steps still ACK", "native-push" in current.completedSteps)
        assertEquals("unknown", (cold.scopedControlReceiptStore.pending(owner) as ScopedControlReceiptRead.Available).rows.single().state)
        assertNull(cold.serverRegistry.find(original.serverId))
        assertNull(cold.serverRuntimeManager.find(original.serverId))
        assertFalse(lane.repository.isCurrent(actor))
        val sibling = requireNotNull(cold.serverRegistry.find(siblingId))
        val siblingLane = requireNotNull(cold.serverRuntimeManager.open(sibling))
        val siblingActor = requireNotNull(siblingLane.repository.readContext())
        app.https.endpoints[1].success(app.https.endpoints[1].snapshotResponse())
        assertTrue(siblingLane.repository.snapshot(Scope(), siblingActor) is ApiResult.Success)
        assertEquals(1, app.https.endpoints[1].server.requestCount)
        assertEquals(0, app.https.endpoints[0].server.requestCount)

        app.failProxyCleanup = false
        val done = cold.serverRemovalCoordinator.retry(current.operationId) as SavedServerRemovalResult.Completed
        assertTrue(done.status.complete)
        assertEquals(sibling.credentialIncarnationId, cold.serverRegistry.find(siblingId)?.credentialIncarnationId)
        assertTrue(siblingLane.repository.isCurrent(siblingActor))
        closeGraph(cold)
        assertTrue(siblingLane.repository.disposalComplete)
        val nextBoot = app.reconstruct().also(graphs::add)
        assertTrue(nextBoot.initializeStartupMigration() is StartupMigrationState.Ready)
        nextBoot.resumeServerServices()
        assertTrue(nextBoot.serverRegistry.removalReceipts().single { it.operationId == current.operationId }.complete)
        assertTrue(nextBoot.serverRemovalCoordinator.pending().isEmpty())
        assertNull(nextBoot.serverRegistry.find(original.serverId))
        assertEquals(siblingId, nextBoot.serverRegistry.capture().records.single().serverId)
        assertEquals("unknown", (nextBoot.scopedControlReceiptStore.pending(owner) as ScopedControlReceiptRead.Available).rows.single().state)
        assertEquals("Recovery and startup perform no PAIR/revoke", 1, app.https.endpoints.sumOf { it.server.requestCount })
    }

    private fun closeGraph(graph: AppContainer) {
        graph.operatorTypefaceRestorer.close()
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        Thread {
            try { graph.serverRuntimeManager.awaitQueuedReconciliationForTesting() }
            catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }.apply { isDaemon = true; start() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (done.count != 0L && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertEquals("Original graph runtime frontier joined", 0L, done.count)
        failure.get()?.let { throw AssertionError("Original graph reconciliation failed", it) }
        val runtimes = graph.serverRuntimeManager.all()
        graph.serverRuntimeManager.close()
        runtimes.forEach { runtime -> runtime.lanes().forEach { assertTrue(it.repository.disposalComplete) } }
    }
}

class RemovalStartupRecoveryApplication : SavedPairingCompositionApplication() {
    internal var failProxyCleanup = false
    internal fun reconstruct(): AppContainer {
        EncryptedServerRegistryStore.forgetBackendForTesting(getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE))
        val actual = cipher
        val fault = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope {
                check(!failProxyCleanup || !plaintext.contentEquals("[]".encodeToByteArray())) { "Controlled proxy cleanup encryption failure" }
                return actual.encrypt(plaintext)
            }
            override fun decrypt(envelope: CipherEnvelope): ByteArray = actual.decrypt(envelope)
        }
        return AppContainer(this, fault, https.client)
    }
}
