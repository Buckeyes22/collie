package com.lateapex.collie.data

import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.multiserver.ContractServerRegistry
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.network.CollieApi
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerRegistryContractTest {
    private val origins = OriginValidator()

    @Test
    fun metadataOnEitherRecordPreservesAConnectionAndCommittedWitness() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        val b = server("https://b.example/collie", "B")
        registry.insert(a)
        registry.insert(b)
        val storeA = registry.projection(a.id)
        val before = storeA.captureServerCommitted()
        val beforeCompatibility = storeA.captureCommitted()

        assertTrue(registry.updateMetadata(
            a.id,
            patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Renamed A")),
        ) is RegistryMutationResult.Committed)
        assertTrue(registry.updateMetadata(
            b.id,
            patch = ServerMetadataPatch(sortOrder = FieldUpdate.Set(4)),
        ) is RegistryMutationResult.Committed)

        val after = storeA.captureServerCommitted()
        assertSame(before, after)
        assertSame(beforeCompatibility, storeA.captureCommitted())
        assertEquals(before, after)
        assertSame(before.connection, registry.find(a.id)!!.connection)
        assertEquals("Renamed A", registry.find(a.id)!!.savedServer.friendlyName)
        assertEquals(1, registry.find(a.id)!!.metadataRevision)
        assertEquals(1, registry.find(b.id)!!.metadataRevision)
        assertTrue(storeA.compareAndSetServer(before, connection("https://a.example/collie", "new A")))
    }

    @Test
    fun staleMetadataRevisionConflictsWithoutWritingCopiedConnection() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val original = registry.find(a.id)!!
        val replacement = connection("https://a.example/collie", "paired again")
        assertTrue(registry.replaceCredential(witness(original), replacement) is RegistryMutationResult.Committed)
        // Credential replacement leaves metadata revision unchanged. Make the captured metadata
        // witness stale with an actual independent metadata edit before attempting the rename.
        assertTrue(registry.updateMetadata(
            a.id,
            expectedMetadataRevision = original.metadataRevision,
            patch = ServerMetadataPatch(sortOrder = FieldUpdate.Set(1)),
        ) is RegistryMutationResult.Committed)

        val conflict = registry.updateMetadata(
            a.id,
            expectedMetadataRevision = 0,
            patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Stale rename")),
        )

        assertTrue(conflict is RegistryMutationResult.Conflict)
        assertEquals("A", registry.find(a.id)!!.savedServer.friendlyName)
        assertSame(replacement, registry.find(a.id)!!.connection)
    }

    @Test
    fun credentialReplacementDoesNotInvalidateCurrentMetadataWitnessOrOverwriteItsCredential() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val original = registry.find(a.id)!!
        val replacement = connection("https://a.example/collie", "paired again")
        assertTrue(registry.replaceCredential(witness(original), replacement) is RegistryMutationResult.Committed)
        val paired = registry.find(a.id)!!
        val renamed = registry.updateMetadata(
            a.id,
            expectedMetadataRevision = original.metadataRevision,
            patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Renamed A")),
        )
        assertTrue(renamed is RegistryMutationResult.Committed)
        val actual = registry.find(a.id)!!
        assertEquals("Renamed A", actual.savedServer.friendlyName)
        assertSame(replacement, actual.connection)
        assertEquals(witness(paired), witness(actual))
    }

    @Test
    fun oldWitnessCannotClearReplacementOrReAddedRecordAtSameUrl() {
        val registry = ContractServerRegistry()
        val original = server("https://a.example/collie", "A")
        registry.insert(original)
        val before = registry.find(original.id)!!
        val stale = witness(before)
        val replacement = connection("https://a.example/collie", "new credential")

        assertTrue(registry.replaceCredential(stale, replacement) is RegistryMutationResult.Committed)
        assertTrue(registry.remove(stale) is RegistryMutationResult.Conflict)
        val successor = registry.find(original.id)!!
        assertSame(replacement, successor.connection)
        assertNotEquals(stale.credentialIncarnationId, successor.credentialIncarnationId)

        val oldId = original.id
        assertTrue(registry.remove(witness(successor)) is RegistryMutationResult.Committed)
        val reAdded = server("https://a.example/collie", "A again")
        assertNotEquals(oldId, reAdded.id)
        assertTrue(registry.insert(reAdded) is RegistryMutationResult.Committed)
        assertTrue(registry.remove(stale) is RegistryMutationResult.Conflict)
        assertEquals(reAdded.id, registry.capture().records.single().serverId)
    }

    @Test
    fun duplicateOriginInsertIsRejectedButDifferentMountIsDistinct() {
        val registry = ContractServerRegistry()
        val normalized = server(" HTTPS://EXAMPLE.test:443/collie ", "First")
        val duplicate = server("https://example.test/collie/", "Duplicate")
        val differentMount = server("https://example.test/admin", "Admin")

        assertTrue(registry.insert(normalized) is RegistryMutationResult.Committed)
        assertTrue(registry.insert(duplicate) is RegistryMutationResult.DuplicateOrigin)
        assertTrue(registry.insert(differentMount) is RegistryMutationResult.Committed)
        assertEquals(2, registry.capture().records.size)
    }

    @Test
    fun legacyMissingIncarnationStaysMissingUntilCredentialReplacementCommits() {
        val registry = ContractServerRegistry()
        val legacy = server("https://legacy.example/collie", "Legacy")
        assertTrue(registry.insert(legacy, credentialIncarnationId = null) is RegistryMutationResult.Committed)
        val legacyRecord = registry.find(legacy.id)!!
        assertNull(legacyRecord.credentialIncarnationId)

        assertTrue(registry.updateMetadata(
            legacy.id,
            patch = ServerMetadataPatch(colorKey = FieldUpdate.Set("blue")),
        ) is RegistryMutationResult.Committed)
        assertNull(registry.find(legacy.id)!!.credentialIncarnationId)
        assertTrue(registry.replaceCredential(
            witness(registry.find(legacy.id)!!),
            connection("https://legacy.example/collie", "paired"),
        ) is RegistryMutationResult.Committed)
        assertTrue(registry.find(legacy.id)!!.credentialIncarnationId!!.isNotBlank())
    }

    @Test
    fun concurrentUnrelatedMetadataEditAndCredentialCasBothCommit() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        val b = server("https://b.example/collie", "B")
        registry.insert(a)
        registry.insert(b)
        val expectedA = witness(registry.find(a.id)!!)
        val start = CountDownLatch(1)
        val ready = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val metadata = pool.submit<RegistryMutationResult> {
                ready.countDown()
                start.await()
                registry.updateMetadata(b.id, patch = ServerMetadataPatch(sortOrder = FieldUpdate.Set(7)))
            }
            val credential = pool.submit<RegistryMutationResult> {
                ready.countDown()
                start.await()
                registry.replaceCredential(expectedA, connection("https://a.example/collie", "A paired"))
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(metadata.get(2, TimeUnit.SECONDS) is RegistryMutationResult.Committed)
            assertTrue(credential.get(2, TimeUnit.SECONDS) is RegistryMutationResult.Committed)
        } finally {
            pool.shutdownNow()
        }

        assertEquals(7, registry.find(b.id)!!.savedServer.sortOrder)
        assertEquals("A", registry.find(a.id)!!.savedServer.friendlyName)
        assertEquals("A paired", registry.find(a.id)!!.connection!!.label)
    }

    @Test
    fun competingCredentialCasAgainstOneWitnessAllowsExactlyOneWinner() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val expected = witness(registry.find(a.id)!!)
        val start = CountDownLatch(1)
        val ready = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf("first", "second").map { label ->
                pool.submit<RegistryMutationResult> {
                    ready.countDown()
                    start.await()
                    registry.replaceCredential(expected, connection("https://a.example/collie", label))
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            val results = attempts.map { it.get(2, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it is RegistryMutationResult.Committed })
            assertEquals(1, results.count { it is RegistryMutationResult.Conflict })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun observersAreInvokedOutsideMutationLockAndCanReenterStore() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val mutationLockHeld = AtomicBoolean(false)
        val reentered = AtomicBoolean(false)
        val observed = CountDownLatch(2)
        val subscription = registry.observe { capture ->
            if (Thread.holdsLock(registry.mutationLockForTest())) mutationLockHeld.set(true)
            observed.countDown()
            if (capture.registryRevision == 1L && reentered.compareAndSet(false, true)) {
                registry.updateMetadata(a.id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Reentered")))
            }
        }

        assertTrue(observed.await(2, TimeUnit.SECONDS))
        subscription.close()
        assertFalse(mutationLockHeld.get())
        assertEquals("Reentered", registry.find(a.id)!!.savedServer.friendlyName)
        assertEquals(2L, registry.capture().registryRevision)
    }

    @Test
    fun connectionProjectionSupportsAtomicCompatibilityCasAndRejectsWrongOwner() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        val b = server("https://b.example/collie", "B")
        registry.insert(a)
        registry.insert(b)
        val storeA = registry.projection(a.id)
        val witnessA = storeA.captureServerCommitted()
        val witnessB = registry.projection(b.id).captureServerCommitted()

        assertFalse(storeA.compareAndSetServer(witnessB, connection("https://b.example/collie", "B swapped")))
        val replacement = connection("https://a.example/collie", "paired A")
        assertTrue(storeA.compareAndSet(witnessA.toLegacySnapshot(), replacement))
        assertFalse(storeA.compareAndSet(witnessA.toLegacySnapshot(), null))
        assertFalse(storeA.compareAndSet(witnessA.connection!!, replacement))
        assertSame(replacement, registry.find(a.id)!!.connection)
        assertEquals(witnessB, registry.projection(b.id).captureServerCommitted())
        val successor = connection("https://a.example/collie", "paired A again")
        assertTrue(storeA.compareAndSet(replacement, successor))
        assertSame(successor, storeA.captureCommitted().connection)
    }

    @Test
    fun clearRetainsMetadataButRemovesActiveCredentialAndReadAdmissionUntilRepaired() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val store = registry.projection(a.id)
        val repository = repository(store)
        assertTrue(repository.readContext() != null)
        val original = store.captureCommitted()
        val before = registry.find(a.id)!!

        store.clear()

        val cleared = registry.find(a.id)!!
        assertEquals(before.savedServer.id, cleared.savedServer.id)
        assertEquals(before.savedServer.friendlyName, cleared.savedServer.friendlyName)
        assertEquals(before.metadataRevision, cleared.metadataRevision)
        assertEquals(before.normalizedBaseUrl, cleared.normalizedBaseUrl)
        assertNull(cleared.savedServer.connection.token)
        assertNull(cleared.activeConnection)
        assertNull(cleared.connection)
        assertNull(cleared.credentialIncarnationId)
        assertNull(store.connection.value)
        assertNull(store.connection.replayCache.single())
        assertNull(store.captureCommitted().connection)
        assertNull(repository.readContext())
        assertFalse(store.compareAndSet(original, connection(a.normalizedBaseUrl.value, "stale")))

        val paired = connection(a.normalizedBaseUrl.value, "paired")
        store.save(paired)
        assertSame(paired, store.connection.value)
        assertNotEquals(original.incarnationId, store.captureCommitted().incarnationId)
        assertTrue(repository.readContext() != null)
        assertTrue(registry.remove(store.captureServerCommitted()) is RegistryMutationResult.Committed)
        assertNull(registry.find(a.id))
        assertNull(repository.readContext())
        assertFalse(store.compareAndSet(store.captureCommitted(), paired))
    }

    @Test
    fun metadataAndSupportedLegacyProjectionNeverInventReadAuthority() {
        val registry = ContractServerRegistry()
        val a = server("https://legacy.example/collie", "Legacy")
        registry.insert(a, credentialIncarnationId = null)
        val store = registry.projection(a.id)
        val repository = repository(store)
        val original = store.captureCommitted()
        assertSame(a.connection, original.connection)
        assertNull(original.incarnationId)
        assertNull(repository.readContext())
        registry.updateMetadata(a.id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Renamed")))
        assertEquals(original, store.captureCommitted())
        assertNull(repository.readContext())
    }

    @Test
    fun projectionObserversSeeCommittedStateOutsideLockAndCannotUndoCommitByThrowing() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val store = registry.projection(a.id)
        val seen = mutableListOf<CommittedConnectionSnapshot>()
        val subscription = store.observeCommitted { capture ->
            assertFalse(Thread.holdsLock(registry.mutationLockForTest()))
            assertEquals(capture, store.captureCommitted())
            seen += capture
            if (capture.connection == null) throw IllegalStateException("Observer failure")
        }
        store.clear()
        assertEquals(2, seen.size)
        assertNull(store.captureCommitted().connection)
        assertNull(registry.find(a.id)!!.savedServer.connection.token)
        subscription.close()
    }

    @Test
    fun diagnosticsNeverPrintCredentialOrDestinationFromActiveConnection() {
        val registry = ContractServerRegistry()
        val a = server("https://private.example/collie", "Private")
        registry.insert(a)
        val record = registry.find(a.id)!!
        for (diagnostic in listOf(record.toString(), witness(record).toString(), registry.projection(a.id).captureCommitted().toString())) {
            assertFalse(diagnostic.contains("private.example"))
            assertFalse(diagnostic.contains("token-Private"))
            assertFalse(diagnostic.contains("Private"))
        }
    }

    @Test
    fun competingCompatibilityCasAgainstSameCaptureHasOneWinner() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        registry.insert(a)
        val store = registry.projection(a.id)
        val expected = store.captureCommitted()
        val start = CountDownLatch(1)
        val ready = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf("first", "second").map { label ->
                pool.submit<Boolean> {
                    ready.countDown()
                    start.await()
                    store.compareAndSet(expected, connection(a.normalizedBaseUrl.value, label))
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            assertEquals(1, attempts.count { it.get(2, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun registryAndWitnessRejectMalformedOrNoncanonicalIncarnationsWithoutCommit() {
        val registry = ContractServerRegistry()
        val a = server("https://a.example/collie", "A")
        val canonical = "12345678-1234-1234-1234-123456789abc"
        for (invalid in listOf("", " ", "inc-a", canonical.uppercase(), " $canonical", "$canonical\n",
            "12345678-1234-1234-1234-123456789abg", "12345678-1234-1234-1234-123456789ab", "12345678123412341234123456789abc")) {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                registry.insert(a, credentialIncarnationId = invalid)
            }
            assertEquals(0L, registry.capture().registryRevision)
            assertTrue(registry.capture().records.isEmpty())
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                ServerConnectionWitness(a.id, 0, invalid, a.connection)
            }
        }
        assertTrue(registry.insert(a, credentialIncarnationId = canonical) is RegistryMutationResult.Committed)
        assertEquals(canonical, registry.find(a.id)!!.credentialIncarnationId)
        assertEquals(canonical, witness(registry.find(a.id)!!).credentialIncarnationId)
    }

    private fun server(url: String, name: String) = SavedServer(
        ServerId.random(),
        name,
        connection(url, name),
    )

    private fun connection(url: String, label: String) =
        Connection(origins.requireValid(url), label, token = "token-$label")

    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(
        record.serverId,
        record.credentialRevision,
        record.credentialIncarnationId,
        record.connection,
    )

    private fun ServerConnectionWitness.toLegacySnapshot() = CommittedConnectionSnapshot(
        credentialRevision,
        credentialIncarnationId,
        connection,
    )

    private fun repository(store: ConnectionStore): CollieRepository {
        val api = Proxy.newProxyInstance(CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java)) { _, _, _ ->
            throw AssertionError("Read admission must not call the network")
        } as CollieApi
        return CollieRepository(api, store, origins)
    }
}
