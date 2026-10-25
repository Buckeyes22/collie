package com.lateapex.collie.ui

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class OwnedRetirementConsumersTest {
    private lateinit var legacyActivityFixture: LegacyActivityFixture
    @org.junit.Before fun installLegacyActivityDestinationFixture() {
        legacyActivityFixture = LegacyActivityFixture(androidx.test.core.app.ApplicationProvider.getApplicationContext<com.lateapex.collie.CollieApplication>())
    }
    @org.junit.After fun releaseLegacyActivityDestinationFixture() { legacyActivityFixture.close() }

    @Test fun sameExistingMainViewModelFreshBStateSurvivesLateAReadAndAuthorityCallbacks() = existingViewModel("main")
    @Test fun sameExistingPaneViewModelFreshBBodyAndComposerSurviveLateACallbacks() = existingViewModel("pane")
    @Test fun sameExistingChangesViewModelFreshBListSurvivesLateACallbacks() = existingViewModel("changes")
    @Test fun sameExistingSpaceViewModelFreshBWorkspaceSurvivesLateACallbacks() = existingViewModel("space")
    @Test fun freshIdentityViewModelBIdentitySurvivesLateACallbacksWhileOriginalARefusesReplacement() = existingViewModel("identity")
    @Test fun sameExistingCacheWatchViewModelFreshBPaneAndRuleCustodySurviveLateACallbacks() = existingViewModel("cache")

    private fun existingViewModel(kind: String) {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                Fixture().use { f ->
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val failure = AtomicReference<Throwable?>()
                    val hold = f.repository.onReadContextRetired { event ->
                        if (event.reason == AuthorityInvalidation.CONNECTION_CHANGED && event.owner == f.actorA.custodyOwner) {
                            try {
                                assertTrue(event.affects(f.actorA))
                                assertFalse(Thread.holdsLock(f.repository))
                                entered.countDown()
                                assertTrue(release.await(2, TimeUnit.SECONDS))
                            } catch (error: Throwable) { failure.set(error); entered.countDown() }
                        }
                    }
                    val address = PaneAddress(Scope(), "pane")
                    val main = if (kind == "main") MainViewModel(f.app, f.repository) else null
                    val pane = if (kind == "pane") PaneViewModel(f.app, address, "shell", f.repository) else null
                    val changes = if (kind == "changes") ChangesViewModel(f.app, f.repository, ChangesTarget.Workspace("workspace"), Scope()) else null
                    val space = if (kind == "space") SpaceViewModel(f.app, "workspace", Scope(), f.repository) else null
                    val originalIdentity = if (kind == "identity") AgentIdentityViewModel(f.app, address, f.repository) else null
                    var identity = originalIdentity
                    val cache = if (kind == "cache") CacheWatchViewModel(f.app, address, f.repository) else null
                    fun refresh() { main?.refresh(); pane?.refresh(); changes?.refresh(); space?.refresh(); identity?.refresh(); cache?.refresh(); dispatcher.scheduler.runCurrent() }
                    fun body(): String = when (kind) {
                        "main" -> main!!.state.value.snapshot!!.workspaces.single().label
                        "pane" -> pane!!.state.value.pane!!.text
                        "changes" -> changes!!.state.value.list!!.workspaceLabel!!
                        "space" -> space!!.state.value.content!!.workspace.label
                        "identity" -> identity!!.state.value.identity!!.agent!!
                        else -> cache!!.state.value.pane!!.cwd
                    }
                    try {
                        refresh()
                        assertEquals("A-private", body())
                        f.store.save(f.b)
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        if (originalIdentity != null) {
                            // Identity retries retain their original credential witness. Only a
                            // deliberate new B screen/model may admit B while A cleanup is held.
                            originalIdentity.refresh()
                            dispatcher.scheduler.runCurrent()
                            assertNull(originalIdentity.state.value.identity)
                            identity = AgentIdentityViewModel(f.app, address, f.repository)
                        }
                        refresh()
                        assertEquals("B-private", body())
                        // These read-only screens do not request snapshot authority themselves.
                        // Deliberately authorize this fixture's current B before the no-extra-read
                        // baseline; pairing or an identity/list response alone grants no writes.
                        if (kind == "identity" || kind == "changes") {
                            assertTrue(f.repository.snapshot() is ApiResult.Success)
                        }
                        val b = f.repository.readContext()!!
                        assertTrue(f.repository.isCurrent(b))
                        val reads = f.reads.get()
                        f.store.save(f.b)
                        assertTrue(f.repository.isCurrent(b))
                        release.countDown()
                        f.finishPublication { dispatcher.scheduler.runCurrent() }
                        assertNull(failure.get())
                        assertEquals("B-private", body())
                        assertEquals(reads, f.reads.get())
                        assertTrue(f.repository.isCurrent(b))
                        assertTrue(f.repository.writesAllowed())
                        assertTrue(f.repository.isActorRetired(f.actorA))
                    } finally { release.countDown(); hold.close(); main?.stopPolling(); pane?.stopPolling(); space?.stopPolling(); identity?.screenStopped(); originalIdentity?.screenStopped(); cache?.stop() }
                }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun sameActualIdentityActivityFreshBTextSurvivesOldAReadCallbackAndQueuedMainAck() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            Fixture().use { f ->
                val responseFixture = CollieRepository(f.api, f.store, f.app.container.originValidator)
                val owner = legacyActivityFixture.installRepository(responseFixture)
                // The persistent server caption is metadata, not the private identity body.
                // Keep its label distinct so both positive and erasure oracles observe the body.
                val beforeCaption = owner.record
                val captionMutation = f.app.container.serverRegistry.updateMetadata(owner.serverId,
                    beforeCaption.metadataRevision, ServerMetadataPatch(friendlyName = FieldUpdate.Set("Saved identity fixture")))
                assertTrue(captionMutation is RegistryMutationResult.Committed)
                val afterCaption = requireNotNull((captionMutation as RegistryMutationResult.Committed).capture.find(owner.serverId))
                assertEquals("Saved identity fixture", afterCaption.savedServer.friendlyName)
                assertSame(beforeCaption.connection, afterCaption.connection)
                assertEquals(beforeCaption.credentialRevision, afterCaption.credentialRevision)
                assertEquals(beforeCaption.credentialIncarnationId, afterCaption.credentialIncarnationId)
                assertEquals(removalOriginalOwner(requireNotNull(beforeCaption.connection), beforeCaption.credentialIncarnationId),
                    removalOriginalOwner(requireNotNull(afterCaption.connection), afterCaption.credentialIncarnationId))
                val address = PaneAddress(Scope(), "pane")
                val intent = AgentIdentityActivity.intent(f.app, address)
                owner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(intent)
                val controller = org.robolectric.Robolectric.buildActivity(AgentIdentityActivity::class.java,
                    intent).setup()
                val activity = controller.get()
                val repository = LegacyFixtureDependencies.activityBoundRepository(f.app.container, owner, activity)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val oldActor = repository.readContext()!!
                val hold = repository.onReadContextRetired { event ->
                    if (event.reason == AuthorityInvalidation.CONNECTION_CHANGED && event.owner == oldActor.custodyOwner) {
                        try { entered.countDown(); assertTrue(release.await(2, TimeUnit.SECONDS)) }
                        catch (error: Throwable) { failure.set(error) }
                    }
                }
                var successorOwner: SavedFixtureOwner? = null
                var successorController: org.robolectric.android.controller.ActivityController<AgentIdentityActivity>? = null
                val cleanupHook = f.app.container.serverRemovalCoordinator.beforeCleanupForTesting
                val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
                try {
                    dispatcher.scheduler.runCurrent()
                    assertTrue(texts(activity.window.decorView).contains("A-private"))
                    // Use the existing callback-entry budget for actual original-runtime readiness,
                    // before repair can remove it from the manager or expose a successor.
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                    val originalReady = pool.submit { f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting() }
                    while (!originalReady.isDone && System.nanoTime() < deadline) {
                        shadowOf(Looper.getMainLooper()).idle()
                        dispatcher.scheduler.runCurrent()
                        Thread.yield()
                    }
                    assertTrue("The actual original runtime is ready within the existing callback-entry budget", originalReady.isDone)
                    originalReady.get(0, TimeUnit.SECONDS)
                    val originalRecord = owner.record
                    val originalRuntime = requireNotNull(f.app.container.serverRuntimeManager.find(owner.serverId))
                    assertEquals(owner.serverId, originalRuntime.owner.serverId)
                    assertEquals(owner.credentialIncarnation, originalRuntime.owner.credentialIncarnation)
                    assertSame(owner.connection, originalRuntime.record.connection)
                    val originalLanes = originalRuntime.lanes().toList()
                    assertEquals(3, originalLanes.size)
                    val originalActivityProjection = LegacyFixtureDependencies.connectionStore(f.app.container, owner)
                    assertSame(repository, LegacyFixtureDependencies.repository(f.app.container, owner))
                    val originalRepositories = originalLanes.map { it.repository } + repository
                    assertEquals(4, originalRepositories.map { it.laneId }.distinct().size)
                    val originalProjections = originalLanes.map { it.connectionStore } + originalActivityProjection
                    originalProjections.forEach { projection ->
                        val committed = projection.captureServerCommitted()
                        assertEquals(owner.serverId, committed.serverId)
                        assertEquals(owner.credentialIncarnation, committed.credentialIncarnationId)
                        assertSame(owner.connection, committed.connection)
                    }
                    val originalCustodyOwner = removalOriginalOwner(owner.connection, owner.credentialIncarnation)
                    assertEquals(originalCustodyOwner, oldActor.custodyOwner)
                    assertTrue("Only the captured original A actor authorizes this fixture", repository.isCurrent(oldActor))
                    assertTrue("Repair still starts within the original callback-entry budget", System.nanoTime() < deadline)
                    f.app.container.serverRemovalCoordinator.beforeCleanupForTesting = { step ->
                        if (step == "original-admission") throw IllegalStateException("hold cleanup after the exact credential commit")
                    }
                    val replacement = owner.replaceCredential(f.b)
                    f.app.container.serverRemovalCoordinator.beforeCleanupForTesting = cleanupHook
                    assertTrue(replacement.mutation is RegistryMutationResult.Committed)
                    val retirement = requireNotNull(replacement.retirement)
                    assertFalse(retirement.complete)
                    val bOwner = LegacyFixtureDependencies.captureCommittedSuccessor(
                        f.app.container, owner, replacement, f.b, f.api,
                    )
                    successorOwner = bOwner
                    val delivery = pool.submit<SavedServerRemovalResult> {
                        f.app.container.serverRemovalCoordinator.retry(retirement.operationId)
                    }
                    try {
                        while (entered.count != 0L && System.nanoTime() < deadline) {
                            shadowOf(Looper.getMainLooper()).idle()
                            dispatcher.scheduler.runCurrent()
                            Thread.yield()
                        }
                        assertTrue("original A callback is held after the committed B result", entered.await(0, TimeUnit.SECONDS))
                        assertFalse(texts(activity.window.decorView).contains("A-private"))
                        val bIntent = AgentIdentityActivity.intent(f.app, address)
                        bOwner.envelope(NavigationTarget(NavigationTargetKind.AGENT, address.scope, subjectId = address.paneId)).putOn(bIntent)
                        val fresh = org.robolectric.Robolectric.buildActivity(AgentIdentityActivity::class.java, bIntent).setup()
                        successorController = fresh
                        dispatcher.scheduler.runCurrent()
                        assertTrue(texts(fresh.get().window.decorView).contains("B-private"))
                        assertFalse(texts(activity.window.decorView).contains("B-private"))
                        val freshRepository = ActivityServerDestination.retain(fresh.get(), f.app.container).repository
                        assertTrue("successor is usable while A's retirement callback remains held", runBlocking {
                            freshRepository.snapshot() is ApiResult.Success
                        })
                    } finally {
                        release.countDown()
                        try {
                            val deliveryDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                            while (!delivery.isDone && System.nanoTime() < deliveryDeadline) {
                                shadowOf(Looper.getMainLooper()).idle()
                                dispatcher.scheduler.runCurrent()
                                Thread.yield()
                            }
                            assertTrue("Removal retry completes while Main runs the queued original-owner ACK", delivery.isDone)
                            val delivered = delivery.get(0, TimeUnit.SECONDS)
                            val completed = if (delivered is SavedServerRemovalResult.Pending) {
                                assertEquals(retirement.operationId, delivered.status.operationId)
                                assertEquals(owner.serverId, delivered.status.serverId)
                                assertEquals("repair", delivered.status.kind)
                                assertTrue("Only original admission/runtime cleanup may remain: ${delivered.status.pendingStep}",
                                    delivered.status.pendingStep in setOf("original-admission", "original-runtimes"))
                                val originalReceipt = f.app.container.serverRegistry.removalReceipts().single {
                                    it.operationId == retirement.operationId
                                }
                                assertEquals(originalRecord.serverId.value, originalReceipt.serverId)
                                assertEquals("repair", originalReceipt.kind)
                                assertEquals(originalRecord.credentialRevision, originalReceipt.credentialRevision)
                                assertEquals(originalRecord.credentialIncarnationId, originalReceipt.credentialIncarnation)
                                assertEquals(originalCustodyOwner, originalReceipt.originalOwner)
                                assertEquals(bOwner.credentialIncarnation, originalReceipt.replacementIncarnation)
                                assertEquals(removalOriginalOwner(bOwner.connection, bOwner.credentialIncarnation),
                                    originalReceipt.replacementOwner)
                                val frontier = pool.submit {
                                    f.app.container.serverRuntimeManager.awaitQueuedReconciliationForTesting()
                                    originalProjections.forEach { it.awaitPublicationForTesting() }
                                }
                                while (!frontier.isDone && System.nanoTime() < deliveryDeadline) {
                                    shadowOf(Looper.getMainLooper()).idle()
                                    dispatcher.scheduler.runCurrent()
                                    Thread.yield()
                                }
                                assertTrue("The captured original runtime/projection frontier must really ACK", frontier.isDone)
                                frontier.get(0, TimeUnit.SECONDS)
                                assertTrue("The same original delivery budget still permits one local cleanup retry",
                                    System.nanoTime() < deliveryDeadline)
                                // One explicit retry of the same durable local receipt, never pairing or an effect replay.
                                val retry = pool.submit<SavedServerRemovalResult> {
                                    f.app.container.serverRemovalCoordinator.retry(retirement.operationId)
                                }
                                while (!retry.isDone && System.nanoTime() < deliveryDeadline) {
                                    shadowOf(Looper.getMainLooper()).idle()
                                    dispatcher.scheduler.runCurrent()
                                    Thread.yield()
                                }
                                assertTrue("One exact-receipt local retry finishes within the original delivery budget", retry.isDone)
                                retry.get(0, TimeUnit.SECONDS)
                            } else delivered
                            assertTrue("The entire cleanup stays within the original two-second delivery deadline",
                                System.nanoTime() < deliveryDeadline)
                            assertTrue("Original receipt ${retirement.operationId} returned $completed; " +
                                "cleanupFailure=${f.app.container.serverRemovalCoordinator.lastCleanupFailureForTesting}",
                                completed is SavedServerRemovalResult.Completed)
                            val completedStatus = (completed as SavedServerRemovalResult.Completed).status
                            assertEquals(retirement.operationId, completedStatus.operationId)
                            assertEquals(owner.serverId, completedStatus.serverId)
                            assertEquals("repair", completedStatus.kind)
                            assertTrue(completedStatus.complete)
                            assertTrue(f.app.container.serverRegistry.removalReceipts().single {
                                it.operationId == retirement.operationId
                            }.complete)
                            originalRepositories.forEach {
                                assertTrue("Every captured original A repository completes disposal", it.disposalComplete)
                            }
                            assertNotSame(originalRuntime, f.app.container.serverRuntimeManager.find(owner.serverId))
                            dispatcher.scheduler.runCurrent()
                        } finally { pool.shutdownNow() }
                    }
                    assertNull(failure.get())
                    assertTrue(repository.isActorRetired(oldActor))
                    assertFalse(texts(activity.window.decorView).contains("A-private"))
                    assertFalse(texts(activity.window.decorView).contains("B-private"))
                    assertTrue("Fresh B's actual private body survives the completed old A callbacks",
                        texts(successorController!!.get().window.decorView).contains("B-private"))
                    val freshRepository = ActivityServerDestination.retain(successorController!!.get(), f.app.container).repository
                    val current = freshRepository.readContext()!!
                    assertTrue(freshRepository.isCurrent(current))
                    assertEquals(bOwner.credentialIncarnation, current.connectionIncarnation)
                    val reads = f.reads.get()
                    dispatcher.scheduler.runCurrent()
                    assertEquals(reads, f.reads.get())
                } finally {
                    pool.shutdownNow()
                    f.app.container.serverRemovalCoordinator.beforeCleanupForTesting = cleanupHook
                    release.countDown(); hold.close()
                    successorController?.pause()?.stop()?.destroy()
                    controller.pause().stop().destroy()
                    runCatching { successorOwner?.remove() }
                }
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test fun exactSharedStoreRetirementRemovesOnlyOriginalPersistedAndVolatileDraftOwner() {
        Fixture().use { f ->
            val preferences = f.app.container.nativePreferences
            val old = f.actorA.custodyOwner
            val captured = AtomicReference<AuthorityRetirement>()
            val listener = f.repository.onAuthorityRetired { event -> if (event.owner == old) captured.compareAndSet(null, event) }
            val keyA = "a-${UUID.randomUUID()}"
            val keyB = "b-${UUID.randomUUID()}"
            val keyLargeA = "$keyA-large"
            val keyLargeB = "$keyB-large"
            try {
                preferences.savePaneDraft(keyA, "A-private", old)
                preferences.savePaneDraft(keyLargeA, "A".repeat(NativePreferences.MAX_PERSISTED_DRAFT_CHARS + 1), old)
                f.store.save(f.b)
                val actorB = f.repository.readContext()!!
                f.finishPublication { }
                val ownerB = actorB.custodyOwner
                preferences.savePaneDraft(keyB, "B-private", ownerB)
                val largeB = "B".repeat(NativePreferences.MAX_PERSISTED_DRAFT_CHARS + 1)
                preferences.savePaneDraft(keyLargeB, largeB, ownerB)
                // The direct repository unit produced an immutable original-owner retirement.
                // Apply it through the exact shared production store contract rather than
                // borrowing a process-global AppContainer repository callback.
                NativePreferences(f.app).retireSensitiveContent(requireNotNull(captured.get()?.owner))
                assertEquals("", NativePreferences(f.app).paneDraft(keyA))
                assertEquals("", NativePreferences(f.app).paneDraft(keyLargeA))
                assertEquals("B-private", NativePreferences(f.app).paneDraft(keyB))
                assertEquals(largeB, NativePreferences(f.app).paneDraft(keyLargeB))
                assertTrue(f.repository.isCurrent(actorB))
                assertEquals(0, f.reads.get())
            } finally {
                listener.close()
                listOf(keyA, keyB, keyLargeA, keyLargeB).forEach { preferences.savePaneDraft(it, "") }
            }
        }
    }

    @Test fun queuedMainCleanupRechecksCopiedBAtExecutionAndStillWipesRetainedAWithAckOutsideLocks() {
        Fixture().use { f ->
            val old = f.actorA
            val captured = AtomicReference<AuthorityRetirement>()
            val subscription = f.repository.onAuthorityRetired { event -> if (event.affects(old)) captured.compareAndSet(null, event) }
            try {
                f.store.save(f.b)
                val b = f.repository.readContext()!!
                f.finishPublication { }
                val event = captured.get()
                val copiedActor = AtomicReference(old)
                val text = AtomicReference("A-private")
                val started = CountDownLatch(1)
                val done = CountDownLatch(1)
                val error = AtomicReference<Throwable?>()
                Thread {
                    try {
                        started.countDown()
                        withRetirementOnMain(event, { copiedActor.get() }) {
                            assertFalse(Thread.holdsLock(f.repository))
                            text.set("")
                        }
                    } catch (failure: Throwable) { error.set(failure) }
                    finally { done.countDown() }
                }.start()
                assertTrue(started.await(2, TimeUnit.SECONDS))
                // Main has not executed the queued retirement. Replace the displayed COPY owner,
                // just as a successful fresh read does; the old event must compare again on Main.
                copiedActor.set(b); text.set("B-private")
                pump(done) { }
                assertNull(error.get())
                assertEquals("B-private", text.get())
                copiedActor.set(old); text.set("A-private")
                withRetirementOnMain(event, { copiedActor.get() }) { text.set("") }
                assertEquals("", text.get())
                assertEquals(0, f.reads.get())
                assertTrue(f.repository.isCurrent(b))
            } finally { subscription.close() }
        }
    }

    private class Fixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<CollieApplication>()
        private val preferences = app.getSharedPreferences("consumer-owned-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val cipher = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray) = CipherEnvelope(ByteArray(12), plaintext.map { (it.toInt() xor 0x6a).toByte() }.toByteArray())
            override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext.map { (it.toInt() xor 0x6a).toByte() }.toByteArray()
        }
        val store = EncryptedConnectionStore(app, cipher, Json, app.container.originValidator, preferences)
        val a = Connection(CollieOrigin("https://owned-consumers.fixture/"), "A-private", "paired-a")
        val b = Connection(a.origin, "B-private", "paired-b")
        val reads = AtomicInteger()
        val api = object : CollieApi by com.lateapex.collie.network.UnavailableFixtureApi {
            override suspend fun refresh(connection: Connection, scope: Scope) = ApiResult.Success(ActionResponse(true), 200).also { reads.incrementAndGet() }
            override suspend fun config(connection: Connection, scope: Scope) = ApiResult.Success(BridgeConfigResponse(mux = MuxConfigResponse(capabilities = mapOf("agentIdentity" to true))), 200).also { reads.incrementAndGet() }
            override suspend fun pane(connection: Connection, address: PaneAddress, lines: Int, etag: String?, markSeen: Boolean) =
                ApiResult.Success(PaneReadResponse(address.paneId, connection.label, false, if (connection === a) 1 else 2), 200).also { reads.incrementAndGet() }
            override suspend fun chat(connection: Connection, address: PaneAddress, limit: Int, after: ChatAfter?, before: ChatBefore?, etag: String?) =
                ApiResult.Success(PaneChatResponse(address.paneId, available = false), 200).also { reads.incrementAndGet() }
            override suspend fun launchers(connection: Connection, scope: Scope) = ApiResult.Success(LaunchersResponse(emptyList(), "/listed/home"), 200).also { reads.incrementAndGet() }
            override suspend fun snapshot(connection: Connection, scope: Scope) = ApiResult.Success(SnapshotResponse(
                "connected", agents = listOf(PaneSummary("pane", "workspace", connection.label, 1, "tab", "shell", AgentStatus.IDLE, connection.label, true)), shellPanes = emptyList(),
                workspaces = listOf(WorkspaceSummary("workspace", 1, connection.label, true, "tab", 1, 0)), tabs = emptyList(),
                device = DeviceAuthorization(true, "fixture", true), ts = 1,
            ), 200).also { reads.incrementAndGet() }
            override suspend fun paneAgentIdentity(connection: Connection, address: PaneAddress) = ApiResult.Success(
                AgentIdentityResponse(true, address.paneId, connection.label, AgentStatus.IDLE, stateAuthority = AgentStateAuthority(false)), 200,
            ).also { reads.incrementAndGet() }
            override suspend fun cacheWatch(connection: Connection, address: PaneAddress) = ApiResult.Success(CacheWatchResponse(true, false, true, 60), 200).also { reads.incrementAndGet() }
            override suspend fun changes(connection: Connection, target: ChangesTarget, scope: Scope, lookup: ChangesLookup) = ApiResult.Success(
                ChangesListAnswer(target, connection.label, null, ChangesListState.Available("/listed/root", emptyList(), false, false, emptyList())), 200,
            ).also { reads.incrementAndGet() }
        }
        val repository: CollieRepository
        val actorA: ScopedReadContext
        init {
            store.save(a)
            repository = CollieRepository(api, store, app.container.originValidator)
            actorA = repository.readContext()!!
            val done = CountDownLatch(1)
            val subscription = store.observeCommitted { done.countDown() }
            try { assertTrue(done.await(2, TimeUnit.SECONDS)) } finally { subscription.close() }
        }
        fun finishPublication(mainTasks: () -> Unit) {
            val done = CountDownLatch(1)
            val subscription = store.observeCommitted { done.countDown() }
            try { pump(done, mainTasks) } finally { subscription.close() }
        }
        override fun close() { preferences.edit().clear().commit() }
    }
    companion object {
        private fun texts(view: android.view.View): String = buildString {
            if (view is android.widget.TextView) append(view.text)
            if (view is android.view.ViewGroup) for (index in 0 until view.childCount) append(texts(view.getChildAt(index)))
        }
        private fun field(target: Any, name: String): Any = target.javaClass.getDeclaredField(name).run { isAccessible = true; get(target) }
        private fun pump(done: CountDownLatch, mainTasks: () -> Unit) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (done.count != 0L && System.nanoTime() < deadline) {
                // Drive only the real queued Main ACK and deliberate fixture jobs, without sleeps
                // or read/admission retries. Production refusal is asserted before ACK completion.
                shadowOf(Looper.getMainLooper()).idle()
                mainTasks()
                Thread.yield()
            }
            assertEquals(0L, done.count)
        }
    }
}
