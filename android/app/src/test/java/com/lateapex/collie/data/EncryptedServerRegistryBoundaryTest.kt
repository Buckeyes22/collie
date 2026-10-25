package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Exercises production storage against a preference fixture with separate memory/durable maps. */
@RunWith(RobolectricTestRunner::class)
class EncryptedServerRegistryBoundaryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = false }
    private val validator = OriginValidator()
    private val cipher = FaultCipher()
    private val incarnation = "12345678-1234-4234-8234-123456789abc"

    @Test fun constructionAndCaptureNeverImportOrClearLegacy() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        val connection = Connection(validator.requireValid("https://legacy.example/mount/"), "phone", "legacy-token")
        legacy.save(connection)
        val before = legacy.captureCommitted()
        val registryPreferences = FaultPreferences()

        val registry = store(registryPreferences)

        assertTrue(registry.capture().records.isEmpty())
        assertFalse(registryPreferences.contains(EncryptedServerRegistryStore.RECORD))
        assertFalse(registryPreferences.contains(EncryptedServerRegistryStore.MIGRATION_MARKER))
        assertSame(before, legacy.captureCommitted())
        assertSame(connection, legacy.captureCommitted().connection)
    }

    @Test fun failedImportMemoryIsInertForCaptureNewHandleAndRetry() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        val original = Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token")
        legacy.save(original)
        val registryPreferences = FaultPreferences()
        val first = store(registryPreferences)
        registryPreferences.failNextCommit = true

        assertThrows(IllegalStateException::class.java) { first.importLegacyIfNeeded(legacy) }

        // Android has already changed memory although the disk write failed.
        assertTrue(registryPreferences.contains(EncryptedServerRegistryStore.RECORD))
        assertFalse(registryPreferences.durableContains(EncryptedServerRegistryStore.RECORD))
        assertTrue(first.capture().records.isEmpty())
        val second = store(registryPreferences)
        assertTrue(second.capture().records.isEmpty())
        assertSame(original, legacy.captureCommitted().connection)
        assertTrue(store(registryPreferences.restart()).capture().records.isEmpty())

        val imported = second.importLegacyIfNeeded(legacy)
        assertEquals(1, imported.records.size)
        assertNull(legacy.captureCommitted().connection)
        val restarted = store(registryPreferences.restart())
        assertEquals(imported.records.single().serverId, restarted.capture().records.single().serverId)
        assertEquals(1, restarted.importLegacyIfNeeded(legacy).records.size)
    }

    @Test fun failedCredentialCommitPreservesOriginalWitnessAcrossHandlesAndRestart() {
        val preferences = FaultPreferences()
        val first = store(preferences)
        val server = server("https://one.example/", "original-token")
        first.insert(server)
        val before = first.find(server.id)!!
        val witness = witness(before)
        val observations = mutableListOf<Long>()
        val handle = first.observe { observations += it.registryRevision }
        val revisionBefore = first.capture().registryRevision
        preferences.failNextCommit = true

        assertThrows(IllegalStateException::class.java) {
            first.replaceCredential(witness, Connection(server.normalizedBaseUrl, "phone", "failed-token"))
        }

        assertSame(before.connection, first.find(server.id)!!.connection)
        val second = store(preferences)
        assertSame(before.connection, second.find(server.id)!!.connection)
        assertEquals(revisionBefore, second.capture().registryRevision)
        assertEquals(listOf(revisionBefore), observations)
        assertEquals("original-token", store(preferences.restart()).find(server.id)!!.connection!!.token)
        assertTrue(second.replaceCredential(witness, null) is RegistryMutationResult.Committed)
        assertNull(first.find(server.id)!!.connection)
        assertEquals(listOf(revisionBefore, revisionBefore + 1), observations)
        handle.close()
    }

    @Test fun failedRevisionCheckedInsertAndReorderDoNotPublishMemoryOnlyCandidates() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val first = server("https://first.example/", "first-token")
        val second = server("https://second.example/", "second-token")
        registry.insert(first)
        registry.insert(second)
        val beforeOrder = registry.capture()
        val observations = mutableListOf<Long>()
        val registration = registry.observe { observations += it.registryRevision }

        preferences.failNextCommit = true
        assertThrows(IllegalStateException::class.java) {
            registry.reorder(beforeOrder.registryRevision, listOf(second.id, first.id))
        }
        assertEquals(beforeOrder, registry.capture())
        assertDurableCaptureEquals(beforeOrder, store(preferences.restart()).capture())
        assertEquals(listOf(beforeOrder.registryRevision), observations)

        val beforeInsert = registry.capture()
        val third = server("https://third.example/", "third-token").copy(sortOrder = 2)
        preferences.failNextCommit = true
        assertThrows(IllegalStateException::class.java) {
            registry.insertAtRevision(beforeInsert.registryRevision, third)
        }
        assertEquals(beforeInsert, registry.capture())
        assertDurableCaptureEquals(beforeInsert, store(preferences.restart()).capture())
        assertEquals(listOf(beforeOrder.registryRevision), observations)
        registration.close()
    }

    @Test fun ordinaryInsertAfterFailedImportOverwritesTheUncommittedMigrationMarker() {
        val legacy = legacyStore(FaultPreferences())
        val original = Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token")
        legacy.save(original)
        val preferences = FaultPreferences()
        val registry = store(preferences)
        preferences.failNextCommit = true
        assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }
        assertTrue(preferences.getBoolean(EncryptedServerRegistryStore.MIGRATION_MARKER, false))

        val saved = server("https://explicit.example/", "explicit-token")
        assertTrue(registry.insert(saved) is RegistryMutationResult.Committed)

        assertFalse(preferences.getBoolean(EncryptedServerRegistryStore.MIGRATION_MARKER, true))
        assertSame(original, legacy.captureCommitted().connection)
        val restarted = store(preferences.restart())
        assertEquals(saved.id, restarted.capture().records.single().serverId)
        assertEquals("explicit-token", restarted.find(saved.id)!!.connection!!.token)
        assertThrows(RegistryRecoveryException::class.java) { restarted.importLegacyIfNeeded(legacy) }
        assertSame(original, legacy.captureCommitted().connection)
    }

    @Test fun throwingCommitAfterMemoryUpdateCannotPublishCandidate() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved)
        val before = registry.find(saved.id)!!
        preferences.throwNextCommit = true

        assertThrows(IllegalStateException::class.java) { registry.remove(witness(before)) }

        assertSame(before.connection, store(preferences).find(saved.id)!!.connection)
        assertEquals("original-token", store(preferences.restart()).find(saved.id)!!.connection!!.token)
    }

    @Test fun existingRegistryEncryptionFailureLeavesDurableAndObservedStateUntouched() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved)
        val before = registry.capture()
        val encodedBefore = preferences.getString(EncryptedServerRegistryStore.RECORD, null)
        cipher.failEncrypt = true

        assertThrows(IllegalStateException::class.java) {
            registry.updateMetadata(saved.id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Changed")))
        }

        assertSame(saved.connection, registry.find(saved.id)!!.connection)
        assertEquals(before.registryRevision, registry.capture().registryRevision)
        assertEquals(encodedBefore, preferences.getString(EncryptedServerRegistryStore.RECORD, null))
        cipher.failEncrypt = false
        assertEquals("Saved", store(preferences.restart()).find(saved.id)!!.savedServer.friendlyName)
    }

    @Test fun successfulImportCommitWithFailedReadBackFencesEveryHandleAndPreservesLegacy() {
        val legacy = legacyStore(FaultPreferences())
        legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token"))
        val original = legacy.captureCommitted()
        val preferences = FaultPreferences()
        val registry = store(preferences)
        preferences.afterSuccessfulCommit = { cipher.failDecrypt = true }

        assertThrows(RegistryRecoveryException::class.java) { registry.importLegacyIfNeeded(legacy) }

        assertTrue(preferences.durableContains(EncryptedServerRegistryStore.RECORD))
        assertSame(original, legacy.captureCommitted())
        cipher.failDecrypt = false
        assertThrows(RegistryRecoveryException::class.java) { registry.capture() }
        assertThrows(RegistryRecoveryException::class.java) { store(preferences) }
        // Only a new process validates the durable envelope again; it never reimports the source.
        val restarted = store(preferences.restart())
        val importedId = restarted.capture().records.single().serverId
        assertEquals(importedId, restarted.importLegacyIfNeeded(legacy).records.single().serverId)
        assertNull(legacy.captureCommitted().connection)
    }

    @Test fun successfulMutationWithReadBackMismatchEntersRecoveryInsteadOfGuessingAuthority() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved)
        preferences.afterSuccessfulCommit = {
            cipher.rewriteDecrypted = { bytes -> bytes.decodeToString().replace("replacement-token", "different-token").encodeToByteArray() }
        }

        assertThrows(RegistryRecoveryException::class.java) {
            registry.replaceCredential(witness(registry.find(saved.id)!!), Connection(saved.normalizedBaseUrl, "phone", "replacement-token"))
        }

        cipher.rewriteDecrypted = null
        assertThrows(RegistryRecoveryException::class.java) { registry.find(saved.id) }
        assertThrows(RegistryRecoveryException::class.java) { store(preferences) }
        assertEquals("replacement-token", store(preferences.restart()).find(saved.id)!!.connection!!.token)
    }

    @Test fun cleanupFailureCanRetryWithoutAllocatingAnotherServer() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token"))
        val registryPreferences = FaultPreferences()
        val registry = store(registryPreferences)
        legacyPreferences.failNextCommit = true

        assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }

        val id = registry.capture().records.single().serverId
        assertNotNull(legacy.captureCommitted().connection)
        assertEquals(id, registry.importLegacyIfNeeded(legacy).records.single().serverId)
        assertNull(legacy.captureCommitted().connection)
        assertEquals(id, store(registryPreferences.restart()).capture().records.single().serverId)
        assertNull(legacyStore(legacyPreferences.restart()).captureCommitted().connection)
    }

    @Test fun falseOrThrowingCleanupAndRollbackRequireFreshAckBeforePublishingAbsence() {
        for (throwCleanup in listOf(false, true)) for (throwRollback in listOf(false, true)) {
            val legacyPreferences = FaultPreferences()
            val legacy = legacyStore(legacyPreferences)
            legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token"))
            val original = legacy.captureCommitted()
            val originalRaw = legacyPreferences.getString(EncryptedConnectionStore.RECORD, null)
            val registryPreferences = FaultPreferences()
            val registry = store(registryPreferences)
            legacyPreferences.afterFailedCommit = {
                legacyPreferences.afterFailedCommit = {}
                if (throwRollback) legacyPreferences.throwNextCommit = true else legacyPreferences.failNextCommit = true
            }
            if (throwCleanup) legacyPreferences.throwNextCommit = true else legacyPreferences.failNextCommit = true

            assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }

            val id = registry.capture().records.single().serverId
            assertSame(original, legacy.captureCommitted())
            assertEquals(originalRaw, legacyPreferences.getString(EncryptedConnectionStore.RECORD, null))
            assertEquals("legacy-token", legacyStore(legacyPreferences.restart()).captureCommitted().connection!!.token)
            // Neither failed ACK is authority. Same-handle retry must make a new successful disk
            // commit before publishing null; it reuses the already committed registry identity.
            assertEquals(id, registry.importLegacyIfNeeded(legacy).records.single().serverId)
            assertNull(legacy.captureCommitted().connection)
            assertNull(legacyStore(legacyPreferences.restart()).captureCommitted().connection)
            assertEquals(id, store(registryPreferences.restart()).capture().records.single().serverId)
        }
    }

    @Test fun staleHandleSaveAndClearCannotRollbackAnAlreadyCommittedSuccessor() {
        for (throwCommit in listOf(false, true)) for (clear in listOf(false, true)) {
            val preferences = FaultPreferences()
            val stale = legacyStore(preferences)
            stale.save(Connection(validator.requireValid("https://legacy.example/"), "A", "token-a"))
            val prior = stale.captureCommitted()
            val current = legacyStore(preferences)
            current.save(Connection(validator.requireValid("https://successor.example/"), "B", "token-b"))
            val successor = current.captureCommitted()
            val successorRaw = preferences.getString(EncryptedConnectionStore.RECORD, null)
            if (throwCommit) preferences.throwNextCommit = true else preferences.failNextCommit = true

            assertThrows(IllegalStateException::class.java) {
                if (clear) stale.clear() else stale.save(Connection(validator.requireValid("https://candidate.example/"), "C", "token-c"))
            }

            assertSame(prior, stale.captureCommitted())
            assertSame(successor, current.captureCommitted())
            assertEquals(successorRaw, preferences.getString(EncryptedConnectionStore.RECORD, null))
            assertEquals("token-b", legacyStore(preferences.restart()).captureCommitted().connection!!.token)
            assertThrows(IllegalStateException::class.java) { stale.captureForMigration() }
            // The stale handle fails before entering either ambiguous candidate write.
            assertTrue(if (throwCommit) preferences.throwNextCommit else preferences.failNextCommit)
        }
    }

    @Test fun failedCleanupDoesNotRollbackAnIndependentlyPublishedRawSuccessor() {
        for (throwCleanup in listOf(false, true)) {
            val legacyPreferences = FaultPreferences()
            val legacy = legacyStore(legacyPreferences)
            legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token"))
            val original = legacy.captureCommitted()
            val registryPreferences = FaultPreferences()
            val registry = store(registryPreferences)
            var successorRaw: String? = null
            legacyPreferences.afterFailedCommit = {
                legacyPreferences.afterFailedCommit = {}
                legacyStore(legacyPreferences).save(Connection(validator.requireValid("https://successor.example/"), "successor", "successor-token"))
                successorRaw = legacyPreferences.getString(EncryptedConnectionStore.RECORD, null)
            }
            if (throwCleanup) legacyPreferences.throwNextCommit = true else legacyPreferences.failNextCommit = true

            assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }

            val id = registry.capture().records.single().serverId
            assertSame(original, legacy.captureCommitted())
            assertEquals(successorRaw, legacyPreferences.getString(EncryptedConnectionStore.RECORD, null))
            assertThrows(IllegalStateException::class.java) { legacy.captureForMigration() }
            assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }
            val coldSource = legacyStore(legacyPreferences.restart())
            assertEquals("successor-token", coldSource.captureCommitted().connection!!.token)
            val coldRegistry = store(registryPreferences.restart())
            assertEquals(id, coldRegistry.importLegacyIfNeeded(coldSource).records.single().serverId)
            assertEquals("successor-token", coldSource.captureCommitted().connection!!.token)
            assertEquals(successorRaw, legacyPreferences.getString(EncryptedConnectionStore.RECORD, null))
        }
    }

    @Test fun concurrentLegacySuccessorSurvivesOriginalCleanupAndLaterImportAttempts() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "original-token"))
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val successor = Connection(validator.requireValid("https://successor.example/"), "new phone", "successor-token")
        registry.beforeLegacyCleanupForTesting = { legacy.save(successor) }

        val imported = registry.importLegacyIfNeeded(legacy)

        assertEquals("original-token", imported.records.single().connection!!.token)
        assertSame(successor, legacy.captureCommitted().connection)
        val restarted = store(preferences.restart())
        assertEquals(imported.records.single().serverId, restarted.importLegacyIfNeeded(legacy).records.single().serverId)
        assertSame(successor, legacy.captureCommitted().connection)
        assertEquals("successor-token", legacyStore(legacyPreferences.restart()).captureCommitted().connection!!.token)
    }

    @Test fun cleanupCrashAndObserverCallbacksOccurOutsideRegistryLock() {
        val legacy = legacyStore(FaultPreferences())
        legacy.save(Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token"))
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val checked = AtomicInteger()
        val observation = registry.observe {
            val completed = CountDownLatch(1)
            Thread { registry.capture(); completed.countDown() }.start()
            if (completed.await(2, TimeUnit.SECONDS)) checked.incrementAndGet()
        }
        registry.beforeLegacyCleanupForTesting = {
            val completed = CountDownLatch(1)
            Thread { registry.capture(); completed.countDown() }.start()
            check(completed.await(2, TimeUnit.SECONDS))
            throw SimulatedCrash()
        }

        assertThrows(SimulatedCrash::class.java) { registry.importLegacyIfNeeded(legacy) }

        assertEquals(2, checked.get())
        assertNotNull(legacy.captureCommitted().connection)
        val id = registry.capture().records.single().serverId
        assertEquals(id, store(preferences.restart()).importLegacyIfNeeded(legacy).records.single().serverId)
        assertNull(legacy.captureCommitted().connection)
        observation.close()
    }

    @Test fun emptyImportMarkerPreventsLaterLegacyResurrection() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        val preferences = FaultPreferences()
        assertTrue(store(preferences).importLegacyIfNeeded(legacy).records.isEmpty())
        legacy.save(Connection(validator.requireValid("https://old-app.example/"), "old app", "obsolete-token"))

        val restarted = store(preferences.restart())

        assertTrue(restarted.importLegacyIfNeeded(legacy).records.isEmpty())
        assertEquals("obsolete-token", legacy.captureCommitted().connection!!.token)
    }

    @Test fun removedImportedOwnerCannotReturnThroughLegacyResidueAfterRestart() {
        val legacyPreferences = FaultPreferences()
        val legacy = legacyStore(legacyPreferences)
        val connection = Connection(validator.requireValid("https://legacy.example/"), "phone", "legacy-token")
        legacy.save(connection)
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val imported = registry.importLegacyIfNeeded(legacy).records.single()
        registry.remove(witness(imported))
        legacy.save(connection) // A downgraded app writes its own old-format credential again.

        val restarted = store(preferences.restart())

        assertTrue(restarted.importLegacyIfNeeded(legacy).records.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { restarted.insert(imported.savedServer) }
        val replacement = imported.savedServer.copy(id = ServerId.random())
        assertTrue(restarted.insert(replacement) is RegistryMutationResult.Committed)
        assertTrue(restarted.replaceCredential(witness(imported), null) is RegistryMutationResult.Conflict)
        assertEquals(replacement.id, restarted.capture().records.single().serverId)
    }

    @Test fun explicitSameObjectSaveEstablishesMissingCustodyButPassiveReadsDoNot() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved, credentialIncarnationId = null)

        val missing = store(preferences).find(saved.id)!!
        assertNull(missing.credentialIncarnationId)
        assertTrue(registry.replaceCredential(witness(missing), saved.connection) is RegistryMutationResult.Committed)
        val committed = registry.find(saved.id)!!
        assertNotNull(committed.credentialIncarnationId)
        assertSame(saved.connection, committed.connection)
        assertEquals(missing.credentialRevision + 1, committed.credentialRevision)
        assertTrue(registry.replaceCredential(witness(missing), null) is RegistryMutationResult.Conflict)
        assertTrue(registry.replaceCredential(witness(committed), saved.connection) is RegistryMutationResult.Committed)
        assertEquals(committed.credentialIncarnationId, registry.find(saved.id)!!.credentialIncarnationId)
    }

    @Test fun duplicateCanonicalOriginIsRejectedButDistinctMountsRemainIndependent() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val one = server("https://EXAMPLE.com:443/one", "one-token")
        registry.insert(one)
        val duplicate = server("https://example.com/one/", "other-token")
        val before = registry.capture().registryRevision

        assertTrue(registry.insert(duplicate) is RegistryMutationResult.DuplicateOrigin)
        assertEquals(before, registry.capture().registryRevision)
        val two = server("https://example.com/two/", "two-token")
        assertTrue(registry.insert(two) is RegistryMutationResult.Committed)
        assertSame(one.connection, registry.find(one.id)!!.connection)
        assertSame(two.connection, registry.find(two.id)!!.connection)
    }

    @Test fun recordAndTombstoneCapacityBoundariesPreserveTheLastCommittedState() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        repeat(EncryptedServerRegistryStore.MAX_SERVERS) { index -> registry.insert(server("https://server-$index.example/", "token")) }
        val before = registry.capture()
        assertThrows(IllegalArgumentException::class.java) { registry.insert(server("https://extra.example/", "token")) }
        assertEquals(before.registryRevision, registry.capture().registryRevision)
        assertEquals(EncryptedServerRegistryStore.MAX_SERVERS, store(preferences.restart()).capture().records.size)

        val fullTombstones = FaultPreferences()
        seedRegistry(fullTombstones, payload(removedIds = List(EncryptedServerRegistryStore.MAX_TOMBSTONES) { ServerId.random().value }))
        val bounded = store(fullTombstones)
        val saved = server("https://one.example/", "token")
        bounded.insert(saved)
        val record = bounded.find(saved.id)!!
        assertThrows(IllegalArgumentException::class.java) { bounded.remove(witness(record)) }
        assertSame(saved.connection, bounded.find(saved.id)!!.connection)
    }

    @Test fun malformedVersionsMarkersAndRecordShapesFailClosedWithoutRemovingBytes() {
        val id = ServerId.random()
        val cases = listOf(
            "schema" to payload(schemaVersion = 999),
            "negative revision" to payload(revision = -1),
            "invalid ID" to payload(records = listOf(record(id = "not-an-id"))),
            "invalid incarnation" to payload(records = listOf(record(incarnationId = "not-an-incarnation"))),
            "invalid tombstone" to payload(removedIds = listOf("not-an-id")),
            "duplicate tombstone" to payload(removedIds = listOf(id.value, id.value)),
            "duplicate record" to payload(records = listOf(record(id = id.value), record(id = id.value))),
            "duplicate origin" to payload(records = listOf(record(), record())),
            "tombstoned record" to payload(records = listOf(record(id = id.value)), removedIds = listOf(id.value)),
            "blank pairing label" to payload(records = listOf(record(label = ""))),
            "inactive bearer" to payload(records = listOf(record(active = false))),
            "record overflow" to payload(records = List(EncryptedServerRegistryStore.MAX_SERVERS + 1) { record(origin = "https://server-$it.example/") }),
            "tombstone overflow" to payload(removedIds = List(EncryptedServerRegistryStore.MAX_TOMBSTONES + 1) { ServerId.random().value }),
        )
        cases.forEach { (name, clear) ->
            val preferences = FaultPreferences()
            seedRegistry(preferences, clear)
            val encodedBefore = preferences.getString(EncryptedServerRegistryStore.RECORD, null)
            assertThrows(name, RegistryRecoveryException::class.java) { store(preferences) }
            assertEquals(encodedBefore, preferences.getString(EncryptedServerRegistryStore.RECORD, null))
        }
        val unsupportedEnvelope = FaultPreferences()
        seedRegistry(unsupportedEnvelope, payload(), envelopeVersion = 999)
        assertThrows(RegistryRecoveryException::class.java) { store(unsupportedEnvelope) }
        val absentEnvelope = FaultPreferences()
        absentEnvelope.edit().putBoolean(EncryptedServerRegistryStore.MIGRATION_MARKER, true).commit()
        assertThrows(RegistryRecoveryException::class.java) { store(absentEnvelope) }
        for ((inside, outside) in listOf(true to false, false to true)) {
            val mismatch = FaultPreferences()
            seedRegistry(mismatch, payload(migrationComplete = inside), marker = outside)
            assertThrows(RegistryRecoveryException::class.java) { store(mismatch) }
        }
    }

    @Test fun malformedBase64AndOversizedEnvelopeOrCiphertextFailBeforeDecrypt() {
        val malformed = FaultPreferences()
        malformed.edit().putString(EncryptedServerRegistryStore.RECORD, """{"version":1,"iv":"***","ciphertext":"***"}""").commit()
        assertThrows(RegistryRecoveryException::class.java) { store(malformed) }
        val oversized = FaultPreferences()
        oversized.edit().putString(EncryptedServerRegistryStore.RECORD, "x".repeat(EncryptedServerRegistryStore.MAX_ENVELOPE_CHARS + 1)).commit()
        assertThrows(RegistryRecoveryException::class.java) { store(oversized) }
        val ciphertext = FaultPreferences()
        ciphertext.edit().putString(EncryptedServerRegistryStore.RECORD,
            envelope(CipherEnvelope(byteArrayOf(7), ByteArray(EncryptedServerRegistryStore.MAX_ENCRYPTED_PAYLOAD_BYTES + 1)))).commit()
        assertThrows(RegistryRecoveryException::class.java) { store(ciphertext) }
        assertEquals(0, cipher.decryptCalls)
    }

    @Test fun oversizedPlaintextAndWriteAreRejectedWithoutChangingCommittedOwner() {
        val encodedSmall = FaultPreferences()
        seedRegistry(encodedSmall, payload())
        cipher.rewriteDecrypted = { ByteArray(EncryptedServerRegistryStore.MAX_PLAINTEXT_BYTES + 1) }
        assertThrows(RegistryRecoveryException::class.java) { store(encodedSmall) }
        cipher.rewriteDecrypted = null
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved)
        val before = registry.find(saved.id)!!
        val rawBefore = preferences.getString(EncryptedServerRegistryStore.RECORD, null)

        assertThrows(IllegalArgumentException::class.java) {
            registry.replaceCredential(witness(before), Connection(saved.normalizedBaseUrl, "phone", "x".repeat(EncryptedServerRegistryStore.MAX_PLAINTEXT_BYTES)))
        }
        assertSame(saved.connection, registry.find(saved.id)!!.connection)
        assertEquals(rawBefore, preferences.getString(EncryptedServerRegistryStore.RECORD, null))
        cipher.oversizeCiphertext = true
        assertThrows(IllegalArgumentException::class.java) {
            registry.replaceCredential(witness(before), Connection(saved.normalizedBaseUrl, "phone", "replacement-token"))
        }
        assertSame(saved.connection, registry.find(saved.id)!!.connection)
        assertEquals(rawBefore, preferences.getString(EncryptedServerRegistryStore.RECORD, null))
    }

    @Test fun maximumPlaintextBoundaryIsAcceptedAndTheNextByteIsRefused() {
        // JSON trailing whitespace produces exact byte sizes without duplicating registry logic.
        val atLimit = FaultPreferences()
        seedRegistry(atLimit, payload().padEnd(EncryptedServerRegistryStore.MAX_PLAINTEXT_BYTES, ' '))
        assertTrue(store(atLimit).capture().records.isEmpty())

        val overLimit = FaultPreferences()
        seedRegistry(overLimit, payload().padEnd(EncryptedServerRegistryStore.MAX_PLAINTEXT_BYTES + 1, ' '))
        assertThrows(RegistryRecoveryException::class.java) { store(overLimit) }
    }

    @Test fun independentHandlesShareObjectsCasAndObserversWithoutCrossServerLoss() {
        val preferences = FaultPreferences()
        val one = store(preferences)
        val two = store(preferences)
        val a = server("https://a.example/", "a-token")
        val b = server("https://b.example/", "b-token")
        one.insert(a)
        one.insert(b)
        val originalA = one.find(a.id)!!
        val originalB = two.find(b.id)!!
        val observed = mutableListOf<Long>()
        val handle = two.observe { observed += it.registryRevision }
        one.updateMetadata(b.id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("B renamed")))
        assertTrue(two.replaceCredential(witness(originalA), null) is RegistryMutationResult.Committed)
        assertNull(one.find(a.id)!!.connection)
        assertSame(originalB.connection, one.find(b.id)!!.connection)
        assertEquals(originalB.credentialIncarnationId, one.find(b.id)!!.credentialIncarnationId)
        assertEquals("B renamed", one.find(b.id)!!.savedServer.friendlyName)
        assertEquals(listOf(2L, 3L, 4L), observed)
        handle.close()
    }

    @Test fun sameHandleExternalEditCreatesStickyRecoveryEvenIfTheBytesAreRestored() {
        val preferences = FaultPreferences()
        val registry = store(preferences)
        val saved = server("https://one.example/", "original-token")
        registry.insert(saved)
        val encoded = preferences.getString(EncryptedServerRegistryStore.RECORD, null)
        preferences.edit().putString(EncryptedServerRegistryStore.RECORD, "external-corruption").commit()

        assertThrows(RegistryRecoveryException::class.java) { registry.capture() }

        preferences.edit().putString(EncryptedServerRegistryStore.RECORD, encoded).commit()
        assertThrows(RegistryRecoveryException::class.java) { registry.find(saved.id) }
        assertThrows(RegistryRecoveryException::class.java) { store(preferences) }
        assertEquals("original-token", store(preferences.restart()).find(saved.id)!!.connection!!.token)
    }

    @Test fun independentPreferenceBackendsIsolateFailedCommitsAndRecovery() {
        val aPreferences = FaultPreferences()
        val bPreferences = FaultPreferences()
        val a = store(aPreferences)
        val b = store(bPreferences)
        val savedA = server("https://a.example/", "a-token")
        val savedB = server("https://b.example/", "b-token")
        a.insert(savedA)
        b.insert(savedB)
        aPreferences.failNextCommit = true
        assertThrows(IllegalStateException::class.java) { a.remove(witness(a.find(savedA.id)!!)) }

        b.updateMetadata(savedB.id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("B renamed")))

        assertSame(savedA.connection, a.find(savedA.id)!!.connection)
        assertSame(savedB.connection, b.find(savedB.id)!!.connection)
        assertEquals("B renamed", store(bPreferences).find(savedB.id)!!.savedServer.friendlyName)
        assertEquals(2L, b.capture().registryRevision)
        aPreferences.edit().putString(EncryptedServerRegistryStore.RECORD, "external-corruption").commit()
        assertThrows(RegistryRecoveryException::class.java) { a.capture() }
        assertSame(savedB.connection, b.find(savedB.id)!!.connection)
        assertEquals("b-token", store(bPreferences.restart()).find(savedB.id)!!.connection!!.token)
    }

    private fun store(preferences: SharedPreferences) = EncryptedServerRegistryStore(context, cipher, json, validator, preferences)
    private fun legacyStore(preferences: SharedPreferences) = EncryptedConnectionStore(context, cipher, json, validator, preferences)
    private fun server(origin: String, token: String?) = SavedServer(ServerId.random(), "Saved", Connection(validator.requireValid(origin), "phone", token))
    private fun witness(record: ServerRegistryRecord) = ServerConnectionWitness(record.serverId, record.credentialRevision, record.credentialIncarnationId, record.connection)

    /** Restart decoding creates new Connection objects; compare durable values, never identity. */
    private fun assertDurableCaptureEquals(expected: ServerRegistryCapture, actual: ServerRegistryCapture) {
        assertEquals(expected.registryRevision, actual.registryRevision)
        assertEquals(expected.records.size, actual.records.size)
        expected.records.zip(actual.records).forEach { (before, after) ->
            assertEquals(before.serverId, after.serverId)
            assertEquals(before.savedServer.friendlyName, after.savedServer.friendlyName)
            assertEquals(before.savedServer.colorKey, after.savedServer.colorKey)
            assertEquals(before.savedServer.monitoringEnabled, after.savedServer.monitoringEnabled)
            assertEquals(before.savedServer.sortOrder, after.savedServer.sortOrder)
            assertEquals(before.metadataRevision, after.metadataRevision)
            assertEquals(before.credentialRevision, after.credentialRevision)
            assertEquals(before.credentialIncarnationId, after.credentialIncarnationId)
            assertEquals(before.savedServer.connection.origin, after.savedServer.connection.origin)
            assertEquals(before.savedServer.connection.label, after.savedServer.connection.label)
            assertTrue(before.savedServer.connection.token == after.savedServer.connection.token)
            assertEquals(before.activeConnection == null, after.activeConnection == null)
            if (before.activeConnection != null && after.activeConnection != null) {
                assertEquals(before.activeConnection.origin, after.activeConnection.origin)
                assertEquals(before.activeConnection.label, after.activeConnection.label)
                assertTrue(before.activeConnection.token == after.activeConnection.token)
            }
        }
    }

    private fun record(
        id: String = ServerId.random().value,
        origin: String = "https://one.example/",
        label: String = "phone",
        incarnationId: String? = incarnation,
        active: Boolean = true,
    ): JsonObject = buildJsonObject {
        put("serverId", id)
        put("friendlyName", "Saved")
        put("normalizedBaseUrl", origin)
        put("pairingLabel", label)
        put("token", "fixture-token")
        put("active", active)
        put("colorKey", JsonNull)
        put("monitoringEnabled", true)
        put("sortOrder", 0)
        put("metadataRevision", 0)
        put("credentialRevision", 0)
        put("credentialIncarnationId", incarnationId?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun payload(
        records: List<JsonObject> = emptyList(),
        removedIds: List<String> = emptyList(),
        schemaVersion: Int = 1,
        revision: Long = 1,
        migrationComplete: Boolean = false,
    ): String = buildJsonObject {
        put("schemaVersion", schemaVersion)
        put("registryRevision", revision)
        put("migrationComplete", migrationComplete)
        put("removedIds", JsonArray(removedIds.map(::JsonPrimitive)))
        put("records", JsonArray(records))
    }.toString()

    private fun seedRegistry(preferences: SharedPreferences, clear: String, marker: Boolean = false, envelopeVersion: Int = 1) {
        preferences.edit().putString(EncryptedServerRegistryStore.RECORD, envelope(cipher.encrypt(clear.encodeToByteArray()), envelopeVersion))
            .putBoolean(EncryptedServerRegistryStore.MIGRATION_MARKER, marker).commit()
    }

    private fun envelope(sealed: CipherEnvelope, version: Int = 1): String = buildJsonObject {
        put("version", version)
        put("iv", Base64.encodeToString(sealed.iv, Base64.NO_WRAP))
        put("ciphertext", Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP))
    }.toString()

    private class FaultCipher : SecretCipher {
        var failEncrypt = false
        var failDecrypt = false
        var oversizeCiphertext = false
        var decryptCalls = 0
        var rewriteDecrypted: ((ByteArray) -> ByteArray)? = null
        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            check(!failEncrypt) { "Fixture encryption failure" }
            return CipherEnvelope(byteArrayOf(7), if (oversizeCiphertext) ByteArray(EncryptedServerRegistryStore.MAX_ENCRYPTED_PAYLOAD_BYTES + 1)
                else plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray {
            decryptCalls += 1
            check(!failDecrypt) { "Fixture decryption failure" }
            val clear = envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
            return rewriteDecrypted?.invoke(clear) ?: clear
        }
    }

    /** commit(false) deliberately publishes memory but not disk, matching Android's ordering. */
    private class FaultPreferences(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private var memory = initial.toMutableMap()
        private var durable = initial.toMap()
        var failNextCommit = false
        var throwNextCommit = false
        var afterSuccessfulCommit: () -> Unit = {}
        var afterFailedCommit: () -> Unit = {}
        fun durableContains(key: String) = synchronized(this) { durable.containsKey(key) }
        fun restart() = synchronized(this) { FaultPreferences(durable) }
        override fun getAll(): MutableMap<String, *> = synchronized(this) { memory.toMutableMap() }
        override fun getString(key: String, defValue: String?): String? = synchronized(this) { memory[key] as String? ?: defValue }
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(this) {
            (memory[key] as Set<*>?)?.map { it as String }?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String, defValue: Int): Int = synchronized(this) { memory[key] as Int? ?: defValue }
        override fun getLong(key: String, defValue: Long): Long = synchronized(this) { memory[key] as Long? ?: defValue }
        override fun getFloat(key: String, defValue: Float): Float = synchronized(this) { memory[key] as Float? ?: defValue }
        override fun getBoolean(key: String, defValue: Boolean): Boolean = synchronized(this) { memory[key] as Boolean? ?: defValue }
        override fun contains(key: String): Boolean = synchronized(this) { memory.containsKey(key) }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun edit(): SharedPreferences.Editor = Editor()
        private inner class Editor : SharedPreferences.Editor {
            private val changes = mutableMapOf<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?) = apply { changes[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?) = apply { changes[key] = values?.toSet() }
            override fun putInt(key: String, value: Int) = apply { changes[key] = value }
            override fun putLong(key: String, value: Long) = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float) = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { changes[key] = value }
            override fun remove(key: String) = apply { changes[key] = null }
            override fun clear() = apply { clear = true }
            override fun apply() { commit() }
            override fun commit(): Boolean = synchronized(this@FaultPreferences) {
                if (clear) memory.clear()
                changes.forEach { (key, value) -> if (value == null) memory.remove(key) else memory[key] = value }
                if (throwNextCommit) {
                    throwNextCommit = false
                    afterFailedCommit()
                    throw IllegalStateException("Fixture disk failure after memory publication")
                }
                if (failNextCommit) {
                    failNextCommit = false
                    afterFailedCommit()
                    false
                } else {
                    durable = memory.toMap()
                    afterSuccessfulCommit()
                    true
                }
            }
        }
    }

    private class SimulatedCrash : RuntimeException()
}
