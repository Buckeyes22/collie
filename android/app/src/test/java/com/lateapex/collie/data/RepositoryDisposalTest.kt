package com.lateapex.collie.data

import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.ActionResponse
import com.lateapex.collie.network.CollieApi
import com.lateapex.collie.network.DeviceAuthorization
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.PairResult
import com.lateapex.collie.network.SnapshotResponse
import com.lateapex.collie.network.PromptColumns
import com.lateapex.collie.network.BridgeConfigResponse
import com.lateapex.collie.network.CreateResponse
import com.lateapex.collie.network.StartTarget
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.ui.ReadSourceState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class RepositoryDisposalTest {
    private val original = Connection(CollieOrigin("https://dispose.fixture/"), "fixture", "paired")

    private class CountingStore(initial: Connection) : ConnectionStore {
        private val mutable = MutableStateFlow<Connection?>(initial)
        override val connection: StateFlow<Connection?> = mutable
        private val listeners = ConcurrentHashMap.newKeySet<(CommittedConnectionSnapshot) -> Unit>()
        private var revision = 1L
        private var incarnation = "11111111-2222-3333-4444-555555555555"
        val observerCount: Int get() = listeners.size
        override fun captureCommitted() = CommittedConnectionSnapshot(revision, incarnation, mutable.value)
        override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable {
            listeners.add(observer)
            observer(captureCommitted()!!)
            return AutoCloseable { listeners.remove(observer) }
        }
        override fun save(connection: Connection) {
            mutable.value = connection
            revision++
            listeners.forEach { it(captureCommitted()!!) }
        }
        override fun clear() {
            mutable.value = null
            revision++
            incarnation = "22222222-3333-4444-5555-666666666666"
            listeners.forEach { it(captureCommitted()!!) }
        }
    }

    private fun api(
        base: CollieApi,
        snapshot: suspend () -> ApiResult<SnapshotResponse> = {
            ApiResult.Success(SnapshotResponse("fixture", device = DeviceAuthorization(true, "fixture", true), agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
        },
        pair: suspend () -> ApiResult<PairResult> = { error("unexpected pair") },
        reply: suspend () -> ApiResult<ActionResponse> = { error("unexpected reply") },
        config: suspend () -> ApiResult<BridgeConfigResponse> = { ApiResult.Success(BridgeConfigResponse(receiptContextBound = true), 200) },
        launch: suspend (String) -> ApiResult<CreateResponse> = { error("unexpected frozen launch") },
    ): CollieApi = object : CollieApi by base {
        override suspend fun snapshot(connection: Connection, scope: Scope) = snapshot()
        override suspend fun pair(origin: CollieOrigin, code: String, label: String) = pair()
        override suspend fun reply(connection: Connection, address: PaneAddress, text: String, submit: Boolean, expectedPrompt: String?, expectedColumns: PromptColumns?) = reply()
        override suspend fun config(connection: Connection, scope: Scope) = config()
        override suspend fun startLaunchFrozen(connection: Connection, scope: Scope, canonicalBody: String) = launch(canonicalBody)
    }

    private fun app() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun repeatedDisposalClosesCommittedAndFeatureRegistrations() {
        val store = CountingStore(original)
        repeat(20) {
            val repository = CollieRepository(explicitRepositoryTestApi(), store, OriginValidator())
            assertEquals(1, store.observerCount)
            val feature = repository.onCommittedConnectionChanged { }
            assertEquals(2, store.observerCount)
            repository.close()
            repository.dispose()
            feature.close()
            assertTrue(repository.disposalComplete)
            assertEquals(0, store.observerCount)
        }
    }

    @Test fun disposeRetiresOnlyItsLaneAndDoesNotChangeSharedCredential() = runBlocking {
        val store = CountingStore(original)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bApi = api(explicitRepositoryTestApi(), snapshot = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ApiResult.Success(SnapshotResponse("fixture", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
        })
        val a = CollieRepository(explicitRepositoryTestApi(), store, OriginValidator())
        val b = CollieRepository(bApi, store, OriginValidator())
        val actorA = requireNotNull(a.readContext())
        val actorB = requireNotNull(b.readContext())
        assertNotEquals(actorA.laneId, actorB.laneId)
        var retiredA: AuthorityRetirement? = null
        var retiredB: AuthorityRetirement? = null
        var callbackOutsideLock = false
        a.onAuthorityRetired { retiredA = it }
        a.onAuthorityRetired { callbackOutsideLock = !Thread.holdsLock(readAdmissionLock(a)) }
        b.onAuthorityRetired { retiredB = it }

        val bRead = async { b.snapshot(expectedContext = actorB) }
        entered.await()
        a.dispose()
        release.complete(Unit)
        assertTrue(bRead.await() is ApiResult.Success)

        assertEquals(AuthorityInvalidation.SCOPE_CHANGED, retiredA?.reason)
        assertTrue(retiredA!!.affects(actorA))
        assertFalse(retiredA!!.affects(actorB))
        assertNull(retiredB)
        assertTrue(callbackOutsideLock)
        assertTrue(b.isCurrent(actorB))
        assertTrue(b.readSource.value is ReadSourceState.Live)
        assertSame(original, store.connection.value)
        assertTrue(a.snapshot() is ApiResult.Failure)
        assertTrue(a.health(actorA) is ApiResult.Failure)
        b.dispose()
    }

    @Test fun cancellationResistantLateReadCannotPublishAfterDispose() = runBlocking {
        val store = CountingStore(original)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val controlled = api(explicitRepositoryTestApi(), snapshot = {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ApiResult.Success(SnapshotResponse("fixture", agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
        })
        val repository = CollieRepository(controlled, store, OriginValidator())
        val actor = requireNotNull(repository.readContext())
        val read = async { repository.snapshot() }
        entered.await()
        repository.dispose()
        release.complete(Unit)
        val result = read.await()
        assertTrue(result is ApiResult.Failure)
        assertFalse(repository.isCurrent(actor))
        assertTrue(repository.readSource.value is ReadSourceState.Unavailable)
    }

    @Test fun dispatchedPairReplyAfterDisposeIsStaleAndNeverCommitsOrRetries() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val controlled = api(explicitRepositoryTestApi(), pair = {
            calls.incrementAndGet(); entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ApiResult.Success(PairResult.Paired("new-token", "fixture"), 200)
        })
        ExplicitSavedPairingFixture(controlled).use { f ->
            val originalRow = f.insert(original)
            RegistryServerConnectionStore(f.registry, originalRow.serverId).use { projection ->
                val repository = CollieRepository(controlled, projection, OriginValidator())
                val actor = repository.readContext()!!
                val input = f.input(original, ServerPairingMode.Repair(originalRow.serverId))
                val prepared = (f.prepare(input, f.service.captureRepair(originalRow.serverId)) as PairingPrepareResult.Ready).prepared
                val pairing = async { f.service.pair(prepared, input) { repository.isCurrent(actor) } }
                entered.await()
                repository.dispose()
                yield(); assertEquals(1, calls.get())
                release.complete(Unit)
                assertEquals(PairingNetworkResult.Stale, pairing.await())
                assertEquals(PairingSaveResult.Stale, f.service.commit(prepared) { repository.isCurrent(actor) })
                assertEquals(1, calls.get())
                assertSame(original, f.registry.find(originalRow.serverId)!!.connection)
                assertEquals(1, f.service.uncertainAttempts().size)
            }
        }
    }

    @Test fun dispatchedTerminalReplyRunsOnceAndLateLostReplyStaysConservative() = runBlocking {
        val store = CountingStore(original)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val controlled = api(explicitRepositoryTestApi(), reply = {
            calls.incrementAndGet()
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("reply lost"))
        })
        val repository = CollieRepository(controlled, store, OriginValidator())
        val scope = Scope(host = "desk", session = "session")
        repository.selectSubject(scope, "pane")
        assertTrue(repository.snapshot() is ApiResult.Success)
        assertTrue(repository.writesAllowed(scope, "pane"))
        val actor = requireNotNull(repository.readContext(scope, "pane"))
        val address = PaneAddress(scope, "pane")
        val pending = async { repository.reply(address, "one-shot", true, null, null, actor) }
        entered.await()
        repository.dispose()
        release.complete(Unit)
        assertTrue(pending.await() is ApiResult.Failure)
        assertEquals("an already dispatched terminal write is never retried", 1, calls.get())
        assertFalse(repository.writesAllowed(scope, "pane"))
        assertSame(original, store.connection.value)
    }

    @Test(timeout = 15_000) fun disposedInFlightLaunchPersistsExactUnknownReceiptWithoutRetry() = runBlocking<Unit> {
        val context = app()
        context.getSharedPreferences("collie_launch_intents", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val journal = LaunchIntentStore(context, object : SecretCipher {
            override fun encrypt(plaintext: ByteArray) = CipherEnvelope(ByteArray(12) { 7 }, plaintext)
            override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext
        }, Json)
        val store = CountingStore(original)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val controlled = api(explicitRepositoryTestApi(), launch = {
            calls.incrementAndGet()
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Network("reply lost"))
        })
        val repository = CollieRepository(controlled, store, OriginValidator(), launchIntentStore = journal)
        assertTrue(repository.snapshot() is ApiResult.Success)
        val requestId = "33333333-4444-4333-8444-333333333333"
        val pending = async { repository.startLaunchIntent(Scope(), StartTarget(shell = true), requestId, confirmedNoPrompts = false) }
        try {
            kotlinx.coroutines.withTimeout(5_000) { entered.await() }
            assertEquals("The actual first dispatch occurred", 1, calls.get())
            val frozenBody = requireNotNull(journal.get(requestId)).intent.canonicalBody
            repository.dispose()
            release.complete(Unit)
            assertTrue(kotlinx.coroutines.withTimeout(5_000) { pending.await() } is ApiResult.Failure)
            val unresolved = requireNotNull(journal.get(requestId))
            assertEquals(LaunchIntentState.unknown, unresolved.state)
            assertEquals(frozenBody, unresolved.intent.canonicalBody)
            assertEquals(1, calls.get())
            assertTrue(repository.retryLaunchIntent(Scope(), requestId) is ApiResult.Failure)
            assertEquals("A closed lane cannot retry the dispatched receipt", 1, calls.get())
        } finally {
            release.complete(Unit)
            withContext(NonCancellable) { kotlinx.coroutines.withTimeout(5_000) { pending.join() } }
            repository.dispose()
            context.getSharedPreferences("collie_launch_intents", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun delayedSavedCopySettlementCannotRepublishAfterDispose() {
        val repository = CollieRepository(explicitRepositoryTestApi(), CountingStore(original), OriginValidator())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        repository.onAuthorityRetired { event ->
            if (event.reason == AuthorityInvalidation.SAVED_COPY) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        Thread {
            try { repository.showSavedCopy(123) } finally { finished.countDown() }
        }.start()
        assertTrue("saved-copy callback entered", entered.await(5, TimeUnit.SECONDS))
        repository.dispose()
        release.countDown()
        assertTrue("transition settled", finished.await(5, TimeUnit.SECONDS))
        assertTrue(repository.readSource.value is ReadSourceState.Unavailable)
    }

    private fun readAdmissionLock(repository: CollieRepository): Any =
        CollieRepository::class.java.getDeclaredField("readAdmissionLock").let { field ->
            field.isAccessible = true
            field.get(repository)
        }
}
