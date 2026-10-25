package com.lateapex.collie.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.AuthorityInvalidation
import com.lateapex.collie.data.CollieRepository
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ActionResponse
import com.lateapex.collie.network.AgentIdentityResponse
import com.lateapex.collie.network.AgentStateAuthority
import com.lateapex.collie.network.AgentStatus
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.ControlAuthority
import com.lateapex.collie.network.DeviceAuthorization
import com.lateapex.collie.network.FailureFactor
import com.lateapex.collie.network.FailureSource
import com.lateapex.collie.network.MuxConfigResponse
import com.lateapex.collie.network.SnapshotResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual public repository calls, paused after initial result admission and before final commit. */
@RunWith(RobolectricTestRunner::class)
class RepositoryResultPublicationTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        legacyActivityFixture = LegacyActivityFixture(androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { legacyActivityFixture.close() }

    private val app: CollieApplication = ApplicationProvider.getApplicationContext()
    private val address = PaneAddress(Scope(), "w1:p1")

    @Test
    fun completedSavedCopyAccessFreezeAndWideNavigationAckWinAgainstOldSnapshotPublication() {
        for (boundary in listOf("saved", "access", "wide")) {
            legacyActivityFixture.close()
            legacyActivityFixture = LegacyActivityFixture(app)
            val f = Fixture()
            val responseFixture = f.repository
            val owner = legacyActivityFixture.installRepository(responseFixture)
            val intent = AgentIdentityActivity.intent(app, address)
            owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)
            val controller = Robolectric.buildActivity(AgentIdentityActivity::class.java,
                intent).create().start().resume().visible()
            f.repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
            val admitted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = AtomicReference<ApiResult<SnapshotResponse>?>()
            val workerFailure = AtomicReference<Throwable?>()
            var publishedRefusal: ApiFailure? = null
            val worker = Thread {
                try { result.set(runBlocking { f.repository.snapshot() }) }
                catch (error: Throwable) { workerFailure.set(error) }
            }
            val acknowledgements = AtomicInteger()
            val registration = f.repository.onAuthorityInvalidated { acknowledgements.incrementAndGet() }
            f.repository.beforeSnapshotPublicationForTesting = {
                if (Thread.currentThread() === worker) {
                    admitted.countDown()
                    assertTrue(release.await(2, TimeUnit.SECONDS))
                }
            }
            try {
                val activity = controller.get()
                shadowOf(activity.mainLooper).idle()
                assertTrue(text(activity.window.decorView).contains("private-old"))
                assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
                assertTrue(f.repository.writesAllowed())
                worker.start()
                assertTrue(admitted.await(2, TimeUnit.SECONDS))
                val accessRefusal = ApiFailure.Http(401, "gateway expired", "identity.expired",
                    source = FailureSource.GATEWAY, factor = FailureFactor.IDENTITY)
                when (boundary) {
                    "saved" -> f.repository.showSavedCopy(42)
                    "access" -> {
                        f.failure = accessRefusal
                        assertTrue(runBlocking { f.repository.config() } is ApiResult.Failure)
                    }
                    "wide" -> f.repository.selectScope(Scope(viewAll = true))
                }
                assertEquals("retirement and the actual Activity wipe ACK completed", 1, acknowledgements.get())
                assertFalse(text(activity.window.decorView).contains("private-old"))
                assertFalse(f.repository.writesAllowed())
                if (boundary == "saved") assertTrue(f.repository.readSource.value is ReadSourceState.SavedCopy)
                if (boundary == "access") {
                    val failure = requireNotNull(f.repository.accessFailure)
                    assertTrue("the gateway access refusal remains typed", failure is ApiFailure.Http)
                    val refusal = failure as ApiFailure.Http
                    assertEquals(accessRefusal.status, refusal.status)
                    assertEquals(accessRefusal.code, refusal.code)
                    assertEquals(accessRefusal.source, refusal.source)
                    assertEquals(accessRefusal.factor, refusal.factor)
                    publishedRefusal = refusal
                }
                release.countDown()
                worker.join(2_000)
                assertFalse(worker.isAlive)
                assertNull(workerFailure.get())
                assertTrue("an old successful response is discarded", result.get() is ApiResult.Failure)
                assertFalse(f.repository.readSource.value is ReadSourceState.Live)
                assertFalse(f.repository.writesAllowed())
                if (boundary == "saved") assertTrue(f.repository.readSource.value is ReadSourceState.SavedCopy)
                if (boundary == "access") assertTrue("old success cannot clear the published refusal", f.repository.accessFailure === publishedRefusal)
                assertTrue(runBlocking { f.repository.keys(address, listOf("Enter")) } is ApiResult.Failure)
                assertEquals("retired authority permits zero POSTs", 0, f.posts.get())
                f.failure = null
                f.repository.selectSubject(address.scope, address.paneId)
                assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
                assertTrue(f.repository.readSource.value is ReadSourceState.Live)
                assertNull(f.repository.accessFailure)
                assertTrue(f.repository.writesAllowed())
                assertTrue(runBlocking { f.repository.keys(address, listOf("Enter")) } is ApiResult.Success)
                assertEquals(1, f.posts.get())
            } finally {
                release.countDown()
                if (worker.state != Thread.State.NEW) worker.join(2_000)
                f.repository.beforeSnapshotPublicationForTesting = {}
                registration.close()
                controller.destroy()
            }
        }
    }

    @Test
    fun oldFailureAndOldControlAuthorityCannotMutateAReplacementWithAFreshSnapshot() {
        for (oldFailure in listOf<ApiFailure?>(pairingRefusal(), ApiFailure.Http(403, "gateway denied", null), ApiFailure.Protocol("old malformed body"), null)) {
            val f = Fixture()
            f.repository.selectSubject(address.scope, address.paneId)
            assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
            f.failure = oldFailure
            val admitted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val result = AtomicReference<ApiResult<BridgeConfigResponse>?>()
            val error = AtomicReference<Throwable?>()
            val worker = Thread {
                try { result.set(runBlocking { f.repository.config() }) }
                catch (failure: Throwable) { error.set(failure) }
            }
            f.repository.beforeConnectionResultPublicationForTesting = {
                if (Thread.currentThread() === worker) {
                    admitted.countDown()
                    assertTrue(release.await(2, TimeUnit.SECONDS))
                }
            }
            try {
                worker.start()
                assertTrue(admitted.await(2, TimeUnit.SECONDS))
                val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
                f.store.save(replacement) // Deliberately outside the repository lock.
                f.failure = null
                f.authority = ControlAuthority("replacement-lead", "2")
                assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
                val current = f.repository.readContext()!!
                assertTrue(f.repository.writesAllowed())
                release.countDown()
                worker.join(2_000)
                assertFalse(worker.isAlive)
                assertNull(error.get())
                assertTrue(result.get() is ApiResult.Failure)
                assertTrue(f.store.connection.value === replacement)
                assertNull(f.repository.accessFailure)
                assertTrue(f.repository.isCurrent(current))
                assertTrue(f.repository.writesAllowed())
                assertEquals(0, f.posts.get())
                assertTrue("old header cannot overwrite the replacement lead observation", runBlocking { f.repository.config() } is ApiResult.Success)
                assertTrue(f.repository.isCurrent(current))
                val identity = runBlocking { f.repository.paneAgentIdentity(address, current) }
                assertTrue(identity is ApiResult.Success)
                assertEquals("current-replacement", (identity as ApiResult.Success).value.agent)
            } finally {
                release.countDown()
                if (worker.state != Thread.State.NEW) worker.join(2_000)
                f.repository.beforeConnectionResultPublicationForTesting = {}
            }
        }
    }

    @Test
    fun replacementAtTheStoreCasBoundaryIsNotOverwrittenByAnAdmittedOldRefusal() {
        val f = Fixture()
        f.repository.selectSubject(address.scope, address.paneId)
        assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
        val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
        f.failure = pairingRefusal()
        f.store.beforeCompare = { f.store.save(replacement) }
        assertTrue(runBlocking { f.repository.config() } is ApiResult.Failure)
        assertTrue(f.store.connection.value === replacement)
        assertNull("uncommitted old refusal does not publish its error", f.repository.accessFailure)
        f.store.beforeCompare = null
        f.failure = null
        assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
        assertTrue(f.repository.writesAllowed())
        assertTrue(runBlocking { f.repository.paneAgentIdentity(address) } is ApiResult.Success)
        assertEquals(0, f.posts.get())
    }

    @Test
    fun replacementDuringActualOffMainWipeAckRetainsItsCredentialAndRecoversIdentity() {
        legacyActivityFixture.close()
        legacyActivityFixture = LegacyActivityFixture(app)
        val f = Fixture()
        val owner = legacyActivityFixture.installRepository(f.repository)
        val intent = AgentIdentityActivity.intent(app, address)
        owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)
        val controller = Robolectric.buildActivity(AgentIdentityActivity::class.java, intent).create()
        val repository = LegacyFixtureDependencies.activityBoundRepository(app.container, owner, controller.get())
        f.repository = repository
        controller.start().resume().visible()
        val activity = controller.get()
        shadowOf(activity.mainLooper).idle()
        assertTrue(text(activity.window.decorView).contains("private-old"))
        val oldActor = repository.readContext()!!
        val originalProjection = LegacyFixtureDependencies.connectionStore(app.container, owner)
        val afterAck = CountDownLatch(1)
        val releaseListener = CountDownLatch(1)
        val callbackFailure = AtomicReference<Throwable?>()
        val registration = repository.onReadContextRetired { event ->
            if (event.reason == AuthorityInvalidation.CONNECTION_CHANGED && event.owner == oldActor.custodyOwner) {
                try {
                    afterAck.countDown()
                    assertTrue(releaseListener.await(2, TimeUnit.SECONDS))
                } catch (error: Throwable) { callbackFailure.set(error); afterAck.countDown() }
            }
        }
        val replacement = Connection(f.old.origin, "phone", "replacement-fixture-token")
        val cleanupHook = app.container.serverRemovalCoordinator.beforeCleanupForTesting
        var successor: SavedFixtureOwner? = null
        var freshController: org.robolectric.android.controller.ActivityController<AgentIdentityActivity>? = null
        var delivery: java.util.concurrent.Future<SavedServerRemovalResult>? = null
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            app.container.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
                if (step == "original-admission") throw IllegalStateException("hold original cleanup after the exact credential commit")
            }
            val committed = owner.replaceCredential(replacement)
            app.container.serverRemovalCoordinator.beforeCleanupForTesting = cleanupHook
            assertTrue(committed.mutation is com.lateapex.collie.data.RegistryMutationResult.Committed)
            val retirement = requireNotNull(committed.retirement)
            assertFalse(retirement.complete)
            val successorOwner = LegacyFixtureDependencies.captureCommittedSuccessor(app.container, owner, committed, replacement, f.api)
            successor = successorOwner
            delivery = pool.submit<SavedServerRemovalResult> {
                app.container.serverRemovalCoordinator.retry(retirement.operationId)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (afterAck.count != 0L && System.nanoTime() < deadline) {
                shadowOf(activity.mainLooper).idle()
                Thread.yield()
            }
            assertTrue("A's callback is held after B's committed result", afterAck.await(0, TimeUnit.SECONDS))
            assertNull(callbackFailure.get())
            assertFalse(text(activity.window.decorView).contains("private-old"))
            assertFalse(text(activity.window.decorView).contains("current-replacement"))
            assertTrue(repository.isActorRetired(oldActor))
            val successorIntent = AgentIdentityActivity.intent(app, address)
            successorOwner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(successorIntent)
            val fresh = Robolectric.buildActivity(AgentIdentityActivity::class.java, successorIntent).create().start().resume().visible()
            freshController = fresh
            shadowOf(Looper.getMainLooper()).idle()
            val successorRepository = ActivityServerDestination.retain(fresh.get(), app.container).repository
            assertEquals(successorOwner.credentialIncarnation, ActivityServerDestination.retain(fresh.get(), app.container).credentialIncarnation)
            assertTrue(text(fresh.get().window.decorView).contains("current-replacement"))
            assertTrue(runBlocking { successorRepository.snapshot() } is ApiResult.Success)
            assertTrue(successorRepository.writesAllowed())
            assertFalse(text(activity.window.decorView).contains("current-replacement"))
            releaseListener.countDown()
            val deliveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (delivery?.isDone != true && System.nanoTime() < deliveryDeadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            val delivered = delivery!!.get(2, TimeUnit.SECONDS)
            val completed = if (delivered is SavedServerRemovalResult.Pending) {
                assertEquals(retirement.operationId, delivered.status.operationId)
                assertTrue("Only exact original admission/runtime ACKs may still be in flight: ${delivered.status.pendingStep}",
                    delivered.status.pendingStep in setOf("original-admission", "original-runtimes"))
                // Delivery may race the manager's original disposal or projection callback. Join
                // those actual original frontiers off Main before one deliberate receipt retry.
                val frontier = pool.submit {
                    app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                    originalProjection.awaitPublicationForTesting()
                }
                val frontierDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!frontier.isDone && System.nanoTime() < frontierDeadline) {
                    shadowOf(activity.mainLooper).idle()
                    Thread.yield()
                }
                assertTrue("The exact original manager/projection frontier ACKs within five seconds", frontier.isDone)
                frontier.get(0, TimeUnit.SECONDS)
                val retried = pool.submit<SavedServerRemovalResult> {
                    app.container.serverRemovalCoordinator.retry(retirement.operationId)
                }
                val retryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (!retried.isDone && System.nanoTime() < retryDeadline) {
                    shadowOf(activity.mainLooper).idle()
                    Thread.yield()
                }
                assertTrue("One deliberate retry of the original receipt returns within its original bound", retried.isDone)
                retried.get(0, TimeUnit.SECONDS)
            } else delivered
            assertTrue("The exact original receipt must complete, never an unacknowledged Pending result",
                completed is SavedServerRemovalResult.Completed)
            assertTrue("The original lane's private cleanup is actually acknowledged", repository.disposalComplete)
            assertNull(callbackFailure.get())
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("The original Activity cannot adopt B", text(activity.window.decorView).contains("current-replacement"))
            val committedSuccessor = requireNotNull(app.container.serverRegistry.find(owner.serverId))
            assertTrue("original A cleanup cannot overwrite B's committed registry credential",
                committedSuccessor.activeConnection === replacement &&
                    committedSuccessor.credentialIncarnationId == successorOwner.credentialIncarnation)
            assertTrue("the explicitly opened B Activity projection remains on B after A's ACK",
                LegacyFixtureDependencies.connectionStore(app.container, successorOwner).connection.value === replacement)
            assertEquals(0, f.posts.get())
        } finally {
            app.container.serverRemovalCoordinator.beforeCleanupForTesting = cleanupHook
            releaseListener.countDown()
            runCatching { delivery?.get(2, TimeUnit.SECONDS) }
            registration.close()
            freshController?.pause()?.stop()?.destroy()
            controller.destroy()
            pool.shutdownNow()
            runCatching { successor?.remove() }
        }
    }

    @Test
    fun currentAuthoritativeRefusalDemotesButUnknownAndGatewayRefusalsKeepCredentials() {
        for (failure in listOf(pairingRefusal(), ApiFailure.Http(403, "device expired", "pairing.expired"),
            ApiFailure.Http(403, "gateway expired", "pairing.expired", source = FailureSource.GATEWAY, factor = FailureFactor.IDENTITY))) {
            val f = Fixture()
            assertTrue(runBlocking { f.repository.snapshot() } is ApiResult.Success)
            f.failure = failure
            assertTrue(runBlocking { f.repository.config() } is ApiResult.Failure)
            assertFalse(f.repository.writesAllowed())
            if (failure.source == FailureSource.COLLIE) assertNull(f.store.connection.value?.token)
            else assertTrue(f.store.connection.value === f.old)
            assertEquals(0, f.posts.get())
        }
    }

    private fun pairingRefusal() = ApiFailure.Http(403, "fixture pairing expired", "pairing.expired",
        source = FailureSource.COLLIE, factor = FailureFactor.PAIRING)

    private inner class Fixture {
        val old = Connection(CollieOrigin("https://identity.fixture/"), "phone", "old-fixture-token")
        val store = Store(old)
        val posts = AtomicInteger()
        @Volatile var failure: ApiFailure? = null
        @Volatile var authority = ControlAuthority("original-lead", "1")
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(
                SnapshotResponse("fixture", controlAuthority = authority,
                    device = DeviceAuthorization(true, "phone", true), agents = emptyList(), shellPanes = emptyList(),
                    workspaces = emptyList(), tabs = emptyList(), ts = 1), 200,
            )
            override suspend fun config(connection: Connection, scope: Scope): ApiResult<BridgeConfigResponse> =
                failure?.let { ApiResult.Failure(it) } ?: ApiResult.Success(
                    BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentIdentity" to true))),
                    200, controlAuthority = authority,
                )
            override suspend fun paneAgentIdentity(connection: Connection, address: PaneAddress) = ApiResult.Success(
                AgentIdentityResponse(true, address.paneId, if (connection === old) "private-old" else "current-replacement",
                    AgentStatus.WORKING, null, AgentStateAuthority(false, null), null, null, null, null), 200,
            )
            override suspend fun keys(connection: Connection, address: PaneAddress, keys: List<String>, expectedPrompt: String?): ApiResult<ActionResponse> {
                posts.incrementAndGet()
                return ApiResult.Success(ActionResponse(true), 200)
            }
        }
        var repository = CollieRepository(api, store, app.container.originValidator)
    }

    private class Store(initial: Connection) : ConnectionStore {
        private val mutable = MutableStateFlow<Connection?>(initial)
        override val connection: StateFlow<Connection?> = mutable
        var beforeCompare: (() -> Unit)? = null
        override fun save(connection: Connection) { mutable.value = connection }
        override fun clear() { mutable.value = null }
        override fun compareAndSet(expected: Connection, replacement: Connection): Boolean {
            beforeCompare?.invoke()
            return mutable.compareAndSet(expected, replacement)
        }
    }

    private fun text(view: View): String = when (view) {
        is TextView -> view.text.toString()
        is ViewGroup -> (0 until view.childCount).joinToString(" ") { text(view.getChildAt(it)) }
        else -> ""
    }

}
