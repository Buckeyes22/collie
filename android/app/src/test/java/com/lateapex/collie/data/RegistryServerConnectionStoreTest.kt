package com.lateapex.collie.data

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.content.SharedPreferences
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RegistryServerConnectionStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val validator = OriginValidator()
    private val cipher = FixtureCipher()
    private val preferences = context.getSharedPreferences("projection-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    private val registry = EncryptedServerRegistryStore(
        context,
        cipher,
        Json { ignoreUnknownKeys = false },
        validator,
        preferences,
    )
    private val projections = Collections.synchronizedList(mutableListOf<RegistryServerConnectionStore>())

    @After fun closeProjections() {
        projections.forEach(RegistryServerConnectionStore::close)
    }

    @Test fun metadataEditsOnEitherRecordPreserveExactProjectionWitnessesAndSnapshots() {
        val (idA, connectionA) = insert("https://a.example/", "token-a")
        val (idB, connectionB) = insert("https://b.example/", "token-b")
        val a = projection(idA)
        val b = projection(idB)
        val witnessA = a.captureServerCommitted()
        val snapshotA = a.captureCommitted()
        val witnessB = b.captureServerCommitted()
        val snapshotB = b.captureCommitted()

        assertCommitted(registry.updateMetadata(idA, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("A renamed"))))
        assertCommitted(registry.updateMetadata(idB, patch = ServerMetadataPatch(monitoringEnabled = FieldUpdate.Set(false))))

        assertSame(witnessA, a.captureServerCommitted())
        assertSame(snapshotA, a.captureCommitted())
        assertSame(witnessB, b.captureServerCommitted())
        assertSame(snapshotB, b.captureCommitted())
        assertSame(connectionA, a.connection.value)
        assertSame(connectionB, b.connection.replayCache.single())
    }

    @Test fun ownerCasSurvivesUnrelatedRecordEditAndCompetingCredentialCasHasOneWinner() {
        val (idA, originalA) = insert("https://a.example/", "token-a")
        val (idB, originalB) = insert("https://b.example/", "token-b")
        val a = projection(idA)
        val b = projection(idB)
        val oldA = a.captureServerCommitted()
        assertCommitted(registry.updateMetadata(idB, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("B changed"))))
        assertTrue(a.compareAndSetServer(oldA, null))
        assertNull(a.captureCommitted().connection)
        assertSame(originalB, b.captureCommitted().connection)

        val witnessB = b.captureServerCommitted()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val winners = AtomicInteger()
        val threads = listOf("winner-one", "winner-two").map { token ->
            Thread {
                ready.countDown()
                check(start.await(2, TimeUnit.SECONDS))
                if (b.compareAndSetServer(witnessB, connection("https://b.example/", token))) winners.incrementAndGet()
            }.apply { start() }
        }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        threads.forEach { it.join(2_000) }

        assertEquals(1, winners.get())
        val successor = b.captureServerCommitted()
        assertNotSame(originalB, successor.connection)
        assertFalse(witnessB.credentialIncarnationId == successor.credentialIncarnationId)
    }

    @Test fun compatibilityCasIsServerBoundAndReplacementCannotChangeOrigin() {
        val (idA, originalA) = insert("https://a.example/", "token-a")
        val (idB, originalB) = insert("https://b.example/", "token-b")
        val a = projection(idA)
        val b = projection(idB)
        val snapshotA = a.captureCommitted()

        assertFalse(b.compareAndSet(snapshotA, connection("https://b.example/", "cross-owner")))
        assertFalse(b.compareAndSet(originalA, connection("https://b.example/", "legacy-cross-owner")))
        val replacementA = connection("https://a.example/", "snapshot-cas")
        assertTrue(a.compareAndSet(snapshotA, replacementA))
        assertFalse(a.compareAndSet(snapshotA, originalA))
        val replacementB = connection("https://b.example/", "connection-cas")
        assertTrue(b.compareAndSet(originalB, replacementB))
        a.save(connection("https://a.example/", "save"))
        b.clear()
        assertNull(b.captureCommitted().connection)
        assertThrows(IllegalArgumentException::class.java) {
            a.compareAndSetServer(a.captureServerCommitted(), connection("https://b.example/", "wrong-origin"))
        }
        assertEquals("save", a.captureCommitted().connection?.token)
    }

    @Test fun staleWitnessCannotRetireSuccessorAndRemovedUrlCanReturnOnlyUnderNewId() {
        val (oldId, original) = insert("https://same.example/mount/", "first-token")
        val oldProjection = projection(oldId)
        val stale = oldProjection.captureServerCommitted()
        val duplicate = registry.insert(
            SavedServer(ServerId.random(), "Duplicate", connection("https://same.example/mount/", "duplicate-token")),
        )
        assertTrue(duplicate is RegistryMutationResult.DuplicateOrigin)
        assertEquals(oldId, (duplicate as RegistryMutationResult.DuplicateOrigin).existingServerId)

        val intermediate = connection("https://same.example/mount/", "intermediate-token")
        assertTrue(oldProjection.compareAndSetServer(stale, intermediate))
        val intermediateWitness = oldProjection.captureServerCommitted()
        assertTrue(oldProjection.compareAndSetServer(intermediateWitness, original))
        val successorWitness = oldProjection.captureServerCommitted()
        assertSame(original, successorWitness.connection)
        assertNotSame(stale, successorWitness)
        assertFalse(stale.credentialIncarnationId == successorWitness.credentialIncarnationId)
        assertFalse(oldProjection.compareAndSetServer(stale, null))
        assertCommitted(registry.remove(successorWitness))

        val newId = ServerId.random()
        assertCommitted(registry.insert(SavedServer(newId, "Re-added", connection("https://same.example/mount/", "new-token"))))
        val newProjection = projection(newId)

        assertNull(oldProjection.captureCommitted().connection)
        assertFalse(oldProjection.compareAndSetServer(successorWitness, null))
        assertEquals("new-token", newProjection.captureCommitted().connection?.token)
        assertNotSame(original, newProjection.captureCommitted().connection)
        assertNotSame(successorWitness, newProjection.captureServerCommitted())
    }

    @Test fun removalAndCredentialRetirementRaceHaveOneWinnerAndFenceTheOldProjection() {
        val (id, original) = insert("https://race.example/", "race-token")
        val store = projection(id)
        val witness = store.captureServerCommitted()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val outcomes = Collections.synchronizedList(mutableListOf<Boolean>())
        val retire = Thread {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            outcomes += store.compareAndSetServer(witness, null)
        }.apply { start() }
        val remove = Thread {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            outcomes += registry.remove(witness) is RegistryMutationResult.Committed
        }.apply { start() }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        retire.join(2_000)
        remove.join(2_000)

        assertEquals(1, outcomes.count { it })
        val absent = store.captureServerCommitted()
        assertNull(absent.connection)
        assertTrue(absent.credentialRevision > witness.credentialRevision)
        assertFalse(store.compareAndSetServer(witness, original))
    }

    @Test fun stateFlowValueReplayAndInitialCollectionReadCommittedValueWhilePublicationIsHeld() = runBlocking {
        val (id) = insert("https://flow.example/", "old-token")
        val store = projection(id)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.beforePublicationForTesting = {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }
        val observed = Collections.synchronizedList(mutableListOf<ServerConnectionWitness>())
        val subscription = store.observeServerCommitted { observed += it }
        try {
            assertTrue("publisher did not reach the hold seam", entered.await(2, TimeUnit.SECONDS))
            val replacement = connection("https://flow.example/", "new-token")
            assertTrue(store.compareAndSetServer(store.captureServerCommitted(), replacement))

            assertSame(replacement, store.connection.value)
            assertSame(replacement, store.connection.replayCache.single())
            assertSame(replacement, store.connection.first())
        } finally {
            release.countDown()
            subscription.close()
        }
    }

    @Test fun notificationsCoalesceReconcileLatestAndAllowReentrantRegistryEdits() {
        val (id, original) = insert("https://notify.example/", "old-token")
        val store = projection(id)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queuedDrain = CountDownLatch(1)
        val publicationRuns = AtomicInteger()
        store.beforePublicationForTesting = {
            when (publicationRuns.incrementAndGet()) {
                1 -> {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                else -> queuedDrain.countDown()
            }
        }
        val delivered = Collections.synchronizedList(mutableListOf<ServerConnectionWitness>())
        val callbackFinished = CountDownLatch(1)
        val calls = AtomicInteger()
        val subscription = store.observeServerCommitted { witness ->
            delivered += witness
            if (calls.incrementAndGet() == 1) {
                val workerFinished = CountDownLatch(1)
                Thread {
                    registry.updateMetadata(id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("callback edit")))
                    workerFinished.countDown()
                }.apply { start() }
                check(workerFinished.await(2, TimeUnit.SECONDS))
                callbackFinished.countDown()
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val first = connection("https://notify.example/", "first")
            assertTrue(store.compareAndSetServer(store.captureServerCommitted(), first))
            val second = connection("https://notify.example/", "latest")
            assertTrue(store.compareAndSetServer(store.captureServerCommitted(), second))
            release.countDown()
            assertTrue(callbackFinished.await(2, TimeUnit.SECONDS))
            assertTrue(queuedDrain.await(2, TimeUnit.SECONDS))

            assertEquals(1, delivered.size)
            assertSame(second, delivered.single().connection)
            assertNotSame(original, delivered.single().connection)
        } finally {
            release.countDown()
            subscription.close()
        }
    }

    @Test fun concurrentCloseAndObserverRegistrationDoesNotRetainLateObservers() {
        val (id) = insert("https://dispose.example/", "dispose-token")
        val store = projection(id)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val lateHandle = AtomicReference<AutoCloseable?>()
        val register = Thread {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            lateHandle.set(store.observeServerCommitted { })
        }.apply { start() }
        val dispose = Thread {
            ready.countDown()
            check(start.await(2, TimeUnit.SECONDS))
            store.close()
        }.apply { start() }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        start.countDown()
        register.join(2_000)
        dispose.join(2_000)
        lateHandle.get()?.close()

        assertEquals(0, store.observerCountForTesting)
        store.observeServerCommitted { }
        assertEquals(0, store.observerCountForTesting)
    }

    @Test fun failedDurableCommitThroughProjectionPreservesExactCommittedWitness() {
        val (id) = insert("https://persist.example/", "persist-token")
        val failingRegistry = EncryptedServerRegistryStore(
            context,
            cipher,
            Json { ignoreUnknownKeys = false },
            validator,
            failCommits(preferences),
        )
        val store = RegistryServerConnectionStore(failingRegistry, id).also(projections::add)
        val witness = store.captureServerCommitted()

        assertThrows(IllegalStateException::class.java) {
            store.compareAndSetServer(witness, connection("https://persist.example/", "uncommitted"))
        }

        assertSame(witness, store.captureServerCommitted())
        assertSame(witness.connection, store.captureCommitted().connection)
        assertEquals("persist-token", store.captureCommitted().connection?.token)
    }

    @Test fun constructorClosesRegistrySubscriptionWhenPostRegistrationCaptureFails() {
        val (id) = insert("https://constructor.example/", "constructor-token")
        val captures = AtomicInteger()
        val activeObservers = AtomicInteger()
        val flakyRegistry = object : ServerRegistryStore by registry {
            override fun capture(): ServerRegistryCapture {
                if (captures.incrementAndGet() == 2) error("recovery became unavailable")
                return registry.capture()
            }

            override fun observe(observer: (ServerRegistryCapture) -> Unit): AutoCloseable {
                activeObservers.incrementAndGet()
                val subscription = registry.observe(observer)
                return AutoCloseable {
                    activeObservers.decrementAndGet()
                    subscription.close()
                }
            }
        }

        assertThrows(IllegalStateException::class.java) {
            RegistryServerConnectionStore(flakyRegistry, id)
        }
        assertEquals(0, activeObservers.get())
    }

    private fun insert(origin: String, token: String): Pair<ServerId, Connection> {
        val id = ServerId.random()
        val connection = connection(origin, token)
        assertCommitted(registry.insert(SavedServer(id, "Server ${id.value.take(4)}", connection)))
        return id to connection
    }

    private fun connection(origin: String, token: String) =
        Connection(validator.requireValid(origin), "phone", token)

    private fun projection(id: ServerId) = RegistryServerConnectionStore(registry, id).also(projections::add)

    private fun assertCommitted(result: RegistryMutationResult) {
        assertTrue("expected committed mutation, got $result", result is RegistryMutationResult.Committed)
    }

    private fun failCommits(delegate: SharedPreferences): SharedPreferences =
        java.lang.reflect.Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            if (method.name == "edit") {
                val editor = delegate.edit()
                lateinit var wrappedEditor: Any
                wrappedEditor = java.lang.reflect.Proxy.newProxyInstance(
                    SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(SharedPreferences.Editor::class.java),
                ) { _, editorMethod, editorArgs ->
                    if (editorMethod.name == "commit") false
                    else editorMethod.invoke(editor, *(editorArgs ?: emptyArray())).let { returned ->
                        if (returned === editor) wrappedEditor else returned
                    }
                }
                wrappedEditor
            } else method.invoke(delegate, *(args ?: emptyArray()))
        } as SharedPreferences

    private class FixtureCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = CipherEnvelope(
            byteArrayOf(7),
            plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray(),
        )

        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }
}
