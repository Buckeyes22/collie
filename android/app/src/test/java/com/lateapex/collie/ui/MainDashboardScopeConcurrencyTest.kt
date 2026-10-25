package com.lateapex.collie.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import java.io.File
import java.lang.reflect.Proxy
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real MainViewModels, independent exact registry projections, and the actual encrypted NAV CAS. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class MainDashboardScopeConcurrencyTest {
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun resetDispatcher() { Dispatchers.resetMain() }

    @Test fun heldOlderTaskCannotBorrowObservedForeignRevisionToOverwriteSameServersNewerScope() {
        Fixture().use { f ->
            val a = f.model(); val b = f.model()
            val original = f.navigation.capture()
            val older = Scope("host-a", "same-session")
            val newer = Scope("host-b", "same-session")
            a.vm.selectScope(older) // Its persistence worker has not run yet.
            b.vm.selectScope(newer)
            b.worker.runAll()
            assertEquals(newer, f.navigation.capture().scopes[f.serverId])
            a.worker.runAll() // Both observers have already seen B's committed revision.
            assertEquals(newer, f.navigation.capture().scopes[f.serverId])
            assertEquals(original.revision + 1, f.navigation.capture().revision)
            assertTrue(a.vm.state.value.dashboardScopeSaveFailed)
            assertEquals(older, a.vm.currentScope)
            assertEquals(newer, b.vm.currentScope)
            f.assertSiblingAndAuthorityPreserved()
        }
    }

    @Test fun rapidOwnQueuedGesturesCoalesceToLatestWithoutLosingItsPreference() {
        Fixture().use { f ->
            val lane = f.model(); val original = f.navigation.capture().revision
            lane.vm.selectScope(Scope("first"))
            lane.vm.selectScope(Scope("second"))
            val last = Scope("third", "last-session")
            lane.vm.selectScope(last)
            lane.worker.runAll()
            assertEquals(last, f.navigation.capture().scopes[f.serverId])
            assertEquals(original + 1, f.navigation.capture().revision)
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
            f.assertSiblingAndAuthorityPreserved()
        }
    }

    @Test fun latestOwnGestureCanChainOnlyItsAlreadyInFlightPredecessorsActualCommit() {
        Fixture().use { f ->
            val lane = f.model(); val original = f.navigation.capture().revision
            val hold = f.holdNextCommit()
            lane.vm.selectScope(Scope("first"))
            val running = lane.worker.startOne()
            try {
                hold.awaitEntered()
                hold.releaseWhenCallerBlocks { lane.vm.selectScope(Scope("latest", "same-session")) }
            } finally { hold.release.countDown(); running.finish() }
            // The second gesture captured the original revision before the first write finished.
            lane.worker.runAll()
            assertEquals(Scope("latest", "same-session"), f.navigation.capture().scopes[f.serverId])
            assertEquals(original + 2, f.navigation.capture().revision)
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
            f.assertSiblingAndAuthorityPreserved()
        }
    }

    @Test fun foreignCommitBetweenOwnPredecessorAndPendingFollowerBreaksTheLocalCommitChain() {
        Fixture().use { f ->
            val a = f.model(); val b = f.model()
            val hold = f.holdNextCommit()
            a.vm.selectScope(Scope("a-first"))
            val running = a.worker.startOne()
            try {
                hold.awaitEntered()
                hold.releaseWhenCallerBlocks { a.vm.selectScope(Scope("a-pending")) }
            } finally { hold.release.countDown(); running.finish() }
            val foreign = Scope("b-latest", "same-session")
            b.vm.selectScope(foreign); b.worker.runAll()
            a.worker.runAll()
            assertEquals(foreign, f.navigation.capture().scopes[f.serverId])
            assertTrue(a.vm.state.value.dashboardScopeSaveFailed)
            f.assertSiblingAndAuthorityPreserved()
        }
    }

    @Test fun oldInFlightFailureCannotPublishIntoNewerGestureBeforeItsOwnWriteRuns() {
        Fixture().use { f ->
            val lane = f.model(); val hold = f.holdNextCommit(fail = true)
            lane.vm.selectScope(Scope("old-failing"))
            val running = lane.worker.startOne()
            try {
                hold.awaitEntered()
                hold.releaseWhenCallerBlocks { lane.vm.selectScope(Scope("new-pending")) }
            } finally { hold.release.countDown(); running.finish() }
            assertFalse("A's old failure cannot paint the newer pending gesture", lane.vm.state.value.dashboardScopeSaveFailed)
            lane.worker.runAll()
            assertEquals(Scope("new-pending"), f.navigation.capture().scopes[f.serverId])
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
        }
    }

    @Test fun stoppedPresentationIgnoresLateFailureAndNewGestureStillPersists() {
        Fixture().use { f ->
            val lane = f.model(); val hold = f.holdNextCommit(fail = true)
            lane.vm.selectScope(Scope("stopped-write"))
            val running = lane.worker.startOne()
            try {
                hold.awaitEntered()
                lane.vm.stopPolling()
            } finally { hold.release.countDown(); running.finish() }
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
            lane.vm.selectScope(Scope("resumed-gesture")); lane.worker.runAll()
            assertEquals(Scope("resumed-gesture"), f.navigation.capture().scopes[f.serverId])
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
        }
    }

    @Test fun stoppingDoesNotDiscardAValidOriginalGestureOrPermitForeignRebase() {
        Fixture().use { f ->
            val lane = f.model(); val desired = Scope("last-before-stop")
            lane.vm.selectScope(desired); lane.vm.stopPolling(); lane.worker.runAll()
            assertEquals(desired, f.navigation.capture().scopes[f.serverId])
            val a = f.model(); val b = f.model()
            a.vm.selectScope(Scope("stale-stopped")); a.vm.stopPolling()
            val current = Scope("foreign-current")
            b.vm.selectScope(current); b.worker.runAll(); a.worker.runAll()
            assertEquals(current, f.navigation.capture().scopes[f.serverId])
            assertFalse(a.vm.state.value.dashboardScopeSaveFailed)
        }
    }

    @Test fun clearedViewModelCannotRunQueuedScopeWriteOrPublishLateAcknowledgment() {
        Fixture().use { f ->
            val lane = f.model(); val before = f.navigation.capture()
            lane.vm.selectScope(Scope("never-admitted")); lane.models.clear()
            val state = lane.vm.state.value
            lane.worker.runAll()
            assertEquals(before, f.navigation.capture())
            assertEquals(state, lane.vm.state.value)
            f.assertSiblingAndAuthorityPreserved()
        }
    }

    @Test fun queuedOriginalActorCannotPersistIntoSameIdReplacementOrPaintRetiredStatus() {
        Fixture().use { f ->
            val lane = f.model(mutableProjection = true); val before = f.navigation.capture()
            lane.vm.selectScope(Scope("original-private-hint"))
            val originalActor = lane.repository.readContext()!!
            val successor = f.replaceCredential()
            f.awaitRegistryPublication()
            assertFalse(lane.repository.isCurrent(originalActor))
            lane.worker.runAll()
            assertEquals(before, f.navigation.capture())
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
            // This mutable fixture projection could expose B; the retained VM must still refuse
            // to capture B as replacement authority for another scope write.
            lane.vm.selectScope(Scope("cannot-reborrow-successor")); lane.worker.runAll()
            assertEquals(before, f.navigation.capture())
            assertSame(successor, f.record()!!.connection)
            f.assertSiblingAndGlobalPreserved()
        }
    }

    @Test fun queuedOriginalActorCannotRecreateRemovedOwnersScopeOrPublishFailureAfterRemoval() {
        Fixture().use { f ->
            val lane = f.model(); val before = f.navigation.capture()
            lane.vm.selectScope(Scope("removed-owner-hint"))
            val actor = lane.repository.readContext()!!
            f.removeCredential()
            f.awaitRegistryPublication()
            assertFalse(lane.repository.isCurrent(actor))
            lane.worker.runAll()
            assertEquals(before, f.navigation.capture())
            assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
            assertNull(f.record())
            f.assertSiblingAndGlobalPreserved()
        }
    }

    @Test fun credentialReplacementSerializesBehindAnAlreadyAdmittedRealNavigationCommit() {
        Fixture().use { f ->
            val lane = f.model(); val desired = Scope("committed-before-retirement")
            val hold = f.holdNextCommit()
            lane.vm.selectScope(desired)
            val navigation = lane.worker.startOne()
            val attempted = CountDownLatch(1)
            val changed = CountDownLatch(1)
            val failure = AtomicReference<Throwable?>()
            val replacement = Thread {
                attempted.countDown()
                try { f.replaceCredential() } catch (error: Throwable) { failure.set(error) }
                finally { changed.countDown() }
            }
            try {
                hold.awaitEntered(); replacement.start()
                assertTrue(attempted.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (replacement.state != Thread.State.BLOCKED && changed.count != 0L && System.nanoTime() < deadline) Thread.yield()
                assertEquals("Replacement waits at the credential fence, not a check-then-write gap", Thread.State.BLOCKED, replacement.state)
                assertEquals(1L, changed.count)
            } finally { hold.release.countDown(); navigation.finish(); replacement.join(5_000) }
            assertFalse(replacement.isAlive); failure.get()?.let { throw AssertionError(it) }
            f.awaitRegistryPublication()
            assertEquals(desired, f.navigation.capture().scopes[f.serverId])
            lane.vm.selectScope(Scope("stale-after-replacement")); lane.worker.runAll()
            assertEquals(desired, f.navigation.capture().scopes[f.serverId])
        }
    }

    @Test fun scopeObserversRunAfterBothAuthorityGuardsAndCannotRepublishOriginalStatus() {
        Fixture().use { f ->
            val lane = f.model(); val initial = f.navigation.capture().revision
            val observerFailure = AtomicReference<Throwable?>()
            val delivered = CountDownLatch(1)
            val subscription = f.navigation.observe { capture ->
                if (capture.revision > initial && delivered.count != 0L) {
                    val replacement = Thread { try { f.replaceCredential() } catch (error: Throwable) { observerFailure.set(error) } }
                    replacement.start(); replacement.join(5_000)
                    if (replacement.isAlive) observerFailure.set(AssertionError("NAV observer ran under credential/repository admission"))
                    delivered.countDown()
                }
            }
            try {
                lane.vm.selectScope(Scope("original-committed")); lane.worker.runAll()
                assertEquals(0L, delivered.count)
                f.awaitRegistryPublication()
                observerFailure.get()?.let { throw AssertionError(it) }
                assertFalse(lane.vm.state.value.dashboardScopeSaveFailed)
                val after = f.navigation.capture()
                lane.vm.selectScope(Scope("retired-callback")); lane.worker.runAll()
                assertEquals(after, f.navigation.capture())
            } finally { subscription.close() }
        }
    }

    @Test fun deferredStoreReceiptIsSilentUntilExplicitSinglePublication() {
        Fixture().use { f ->
            val observed = java.util.concurrent.atomic.AtomicInteger()
            val initial = f.navigation.capture().revision
            val subscription = f.navigation.observe { if (it.revision > initial) observed.incrementAndGet() }
            try {
                val deferred = f.navigation.rememberScopeDeferred(initial, f.serverId, Scope("deferred"))
                assertTrue(deferred.result is NavigationMutationResult.Committed)
                assertEquals(Scope("deferred"), f.navigation.capture().scopes[f.serverId])
                assertEquals(0, observed.get())
                deferred.publish(); deferred.publish()
                assertEquals(1, observed.get())
            } finally { subscription.close() }
        }
    }

    @Test fun deliberateSavedDisconnectFinishesOnlyItsOriginalHintResetBeforeRetiringCredential() {
        Fixture().use { f ->
            val lane = f.model()
            lane.vm.selectScope(Scope("previous")); lane.worker.runAll()
            lane.vm.disconnect(); lane.worker.runAll()
            assertEquals(Scope(), f.navigation.capture().scopes[f.serverId])
            assertNull(f.record()!!.connection)
            f.assertSiblingAndGlobalPreserved()
        }
    }

    private class Fixture : AutoCloseable {
        private val app = ApplicationProvider.getApplicationContext<Application>()
        private val name = "main-scope-race-${UUID.randomUUID()}"
        private val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(app.noBackupFilesDir, name).apply { mkdirs() }
            override fun getSharedPreferences(key: String, mode: Int) = app.getSharedPreferences("$name-$key", mode)
        }
        private val cipher = AesCipher()
        private val registry = EncryptedServerRegistryStore(context, cipher, kotlinx.serialization.json.Json, OriginValidator())
        val serverId = ServerId.random()
        private val siblingId = ServerId.random()
        private val original = Connection(CollieOrigin("https://scope-race.fixture/"), "phone", "fixture-token")
        private val siblingScope = Scope("sibling-host", "same-session")
        private val globalScope = Scope("phone-global-sentinel")
        val navigation = DashboardNavigationStore(context, cipher)
        private val lanes = mutableListOf<Lane>()
        private val projections = mutableListOf<RegistryServerConnectionStore>()
        init {
            registry.insert(SavedServer(serverId, "Same name", original))
            registry.insert(SavedServer(siblingId, "Same name", Connection(CollieOrigin("https://sibling-scope.fixture/"), "phone", "sibling-token")))
            navigation.initializeIfAbsent(UUID.randomUUID().toString(), serverId, Scope())
            navigation.rememberScope(navigation.capture().revision, siblingId, siblingScope)
            NativePreferences(app).dashboardScope = globalScope
        }
        private val api = Proxy.newProxyInstance(CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ControlledScopeReadApi"
                else -> ApiResult.Failure(ApiFailure.Network("Controlled local scope fixture"))
            }
        } as CollieApi
        fun model(mutableProjection: Boolean = false): Lane {
            val source = RegistryServerConnectionStore(registry, serverId).also(projections::add)
            val row = requireNotNull(registry.find(serverId))
            val projection = if (mutableProjection) source else RuntimeOwnerConnectionStore(source,
                ServerConnectionWitness(serverId, row.credentialRevision, row.credentialIncarnationId, row.connection))
            val repository = CollieRepository(api, projection, OriginValidator())
            val worker = QueuedDispatcher()
            val vm = MainViewModel(app, repository, initialScope = Scope(), dashboardNavigation = navigation,
                dashboardServerId = serverId, scopePersistenceDispatcher = worker)
            return Lane(vm, repository, worker, ViewModelStore().apply { put("actual-main", vm) }).also(lanes::add)
        }
        fun holdNextCommit(fail: Boolean = false): Hold {
            val hold = Hold()
            val file = DashboardNavigationStore::class.java.getDeclaredField("file").run {
                isAccessible = true; get(navigation) as VerifiedEncryptedStateFile<*>
            }
            file.beforeCommitForTesting = {
                file.beforeCommitForTesting = {}
                hold.entered.countDown()
                check(hold.release.await(5, TimeUnit.SECONDS)) { "Scope test did not release actual NAV transaction" }
                if (fail) error("Controlled original NAV commit failure")
            }
            return hold
        }
        fun awaitRegistryPublication() {
            val pending = CountDownLatch(projections.size)
            val subscriptions = projections.map { projection ->
                val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
                projection.observeCommitted { if (delivered.compareAndSet(false, true)) pending.countDown() }
            }
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (pending.count != 0L && System.nanoTime() < deadline) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.yield()
                }
                assertEquals("Real projection retirement and Main custody ACK completed", 0L, pending.count)
            } finally { subscriptions.forEach { it.close() } }
        }
        fun record(): ServerRegistryRecord? = registry.find(serverId)
        fun replaceCredential(): Connection {
            val row = requireNotNull(record())
            val successor = Connection(row.normalizedBaseUrl, "successor", "successor-token")
            check(registry.replaceCredential(ServerConnectionWitness(serverId, row.credentialRevision,
                row.credentialIncarnationId, row.connection), successor) is RegistryMutationResult.Committed)
            return successor
        }
        fun removeCredential() {
            val row = requireNotNull(record())
            check(registry.remove(ServerConnectionWitness(serverId, row.credentialRevision,
                row.credentialIncarnationId, row.connection)) is RegistryMutationResult.Committed)
        }
        fun assertSiblingAndGlobalPreserved() {
            assertEquals(siblingScope, navigation.capture().scopes[siblingId])
            assertEquals(globalScope, NativePreferences(app).dashboardScope)
        }
        fun assertSiblingAndAuthorityPreserved() {
            assertEquals(siblingScope, navigation.capture().scopes[siblingId])
            assertEquals(DashboardSelection.OneServer(serverId), navigation.capture().selection)
            assertSame(original, registry.find(serverId)!!.connection)
            assertEquals(globalScope, NativePreferences(app).dashboardScope)
        }
        override fun close() {
            awaitRegistryPublication()
            lanes.forEach { it.models.clear(); it.worker.runAll(); it.repository.dispose() }
            projections.forEach { it.close() }
            context.noBackupFilesDir.deleteRecursively()
        }
    }
    private class Lane(val vm: MainViewModel, val repository: CollieRepository, val worker: QueuedDispatcher, val models: ViewModelStore)
    private class Hold(val entered: CountDownLatch = CountDownLatch(1), val release: CountDownLatch = CountDownLatch(1)) {
        fun awaitEntered() { assertTrue("Actual encrypted NAV write entered", entered.await(5, TimeUnit.SECONDS)) }
        fun releaseWhenCallerBlocks(action: () -> Unit) {
            val caller = Thread.currentThread()
            val failure = AtomicReference<Throwable?>()
            val releaser = Thread {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (caller.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
                if (caller.state != Thread.State.BLOCKED) failure.set(AssertionError("New gesture did not serialize with admitted write"))
                release.countDown()
            }.apply { start() }
            try { action() } finally { release.countDown(); releaser.join(5_000) }
            assertFalse(releaser.isAlive)
            failure.get()?.let { throw AssertionError(it) }
        }
    }
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { synchronized(queue) { queue.addLast(block) } }
        fun runOne(): Boolean {
            val next = synchronized(queue) { if (queue.isEmpty()) null else queue.removeFirst() } ?: return false
            next.run(); return true
        }
        fun runAll() { while (runOne()) Unit }
        fun startOne(): Running {
            val failure = AtomicReference<Throwable?>()
            val thread = Thread { try { check(runOne()) } catch (error: Throwable) { failure.set(error) } }.apply { start() }
            return Running(thread, failure)
        }
    }
    private class Running(private val thread: Thread, private val failure: AtomicReference<Throwable?>) {
        fun finish() {
            thread.join(5_000)
            assertFalse("NAV worker completed", thread.isAlive)
            failure.get()?.let { throw AssertionError("NAV worker failed", it) }
        }
    }
    private class AesCipher : SecretCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 27).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); CipherEnvelope(iv, doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); doFinal(envelope.ciphertext)
        }
    }
}
