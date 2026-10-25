package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EncryptedServerRegistryStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = false }
    private val validator = OriginValidator()
    private val cipher = FixtureCipher()

    @Before fun reset() {
        context.getSharedPreferences(EncryptedConnectionStore.PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
        val registryPreferences = context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
        registryPreferences.edit().clear().commit()
        EncryptedServerRegistryStore.forgetBackendForTesting(registryPreferences)
    }

    @Test fun explicitImportPreservesLegacyConnectionAndClearsOnlyAfterReadBack() {
        val incarnation = "12345678-1234-4234-8234-123456789abc"
        seedLegacy("https://legacy.example/mount/", "pair-label", "legacy-bearer", incarnation)
        val legacy = legacyStore()
        val store = registryStore()

        val capture = store.importLegacyIfNeeded(legacy)

        assertEquals(1, capture.records.size)
        val record = capture.records.single()
        assertEquals("https://legacy.example/mount/", record.normalizedBaseUrl.value)
        assertEquals("pair-label", record.savedServer.connection.label)
        assertEquals("legacy-bearer", record.connection?.token)
        assertEquals(incarnation, record.credentialIncarnationId)
        assertNull(legacy.captureCommitted().connection)
        assertTrue(context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .getBoolean(EncryptedServerRegistryStore.MIGRATION_MARKER, false))
        val raw = context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .getString(EncryptedServerRegistryStore.RECORD, "").orEmpty()
        assertFalse(raw.contains("legacy-bearer"))
        assertFalse(raw.contains("legacy.example"))
    }

    @Test fun tokenlessLegacyConnectionRetainsItsExistingIncarnation() {
        val incarnation = "12345678-1234-4234-8234-123456789abc"
        seedLegacy("https://legacy.example/", "read-only legacy", null, incarnation)

        val imported = registryStore().importLegacyIfNeeded(legacyStore()).records.single()

        assertNotNull(imported.connection)
        assertNull(imported.connection!!.token)
        assertEquals(incarnation, imported.credentialIncarnationId)
    }

    @Test fun missingLegacyIncarnationStaysMissingAndCrashAfterCommitCannotDuplicateOrResurrect() {
        seedLegacy("https://legacy.example/", "old phone", "old-token", null)
        val legacy = legacyStore()
        val first = registryStore().apply {
            beforeLegacyCleanupForTesting = { throw SimulatedImportCrash() }
        }
        assertThrows(SimulatedImportCrash::class.java) { first.importLegacyIfNeeded(legacy) }
        assertNotNull(legacy.captureCommitted().connection)

        EncryptedServerRegistryStore.forgetBackendForTesting(
            context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE),
        )
        val restarted = registryStore()
        val capture = restarted.importLegacyIfNeeded(legacy)
        assertEquals(1, capture.records.size)
        assertNull(capture.records.single().credentialIncarnationId)
        assertNull(legacy.captureCommitted().connection)
        assertEquals(1, restarted.capture().records.size)
    }

    @Test fun encryptionFailureLeavesLegacySourceAndDoesNotWriteMigrationMarker() {
        seedLegacy("https://legacy.example/", "pair-label", "legacy-bearer", null)
        val legacy = legacyStore()
        val failing = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope = error("fixture encrypt failure")
            override fun decrypt(envelope: CipherEnvelope): ByteArray = cipher.decrypt(envelope)
        }
        val registry = EncryptedServerRegistryStore(context, failing, json, validator)

        assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }
        assertNotNull(legacy.captureCommitted().connection)
        assertFalse(context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .contains(EncryptedServerRegistryStore.MIGRATION_MARKER))
        assertFalse(context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .contains(EncryptedServerRegistryStore.RECORD))
    }

    @Test fun failedAtomicPreferencesCommitLeavesLegacySourceAvailable() {
        seedLegacy("https://legacy.example/", "pair-label", "legacy-bearer", null)
        val legacy = legacyStore()
        val registryPrefs = context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
        val registry = EncryptedServerRegistryStore(
            context, cipher, json, validator, failCommits(registryPrefs),
        )

        assertThrows(IllegalStateException::class.java) { registry.importLegacyIfNeeded(legacy) }
        assertNotNull(legacy.captureCommitted().connection)
        assertFalse(registryPrefs.contains(EncryptedServerRegistryStore.RECORD))
        assertFalse(registryPrefs.contains(EncryptedServerRegistryStore.MIGRATION_MARKER))
    }

    @Test fun corruptMarkedRegistryFailsClosedAndNeverImportsLegacyResidue() {
        seedLegacy("https://legacy.example/", "pair-label", "legacy-bearer", null)
        val legacy = legacyStore()
        registryStore().importLegacyIfNeeded(legacy)
        seedLegacy("https://downgrade.example/", "rewritten by old app", "downgrade-token", null)
        context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(EncryptedServerRegistryStore.RECORD, "not-a-valid-envelope").commit()

        assertThrows(RegistryRecoveryException::class.java) { registryStore() }
        assertNotNull(legacyStore().captureCommitted().connection)
        assertThrows(RegistryRecoveryException::class.java) { registryStore().importLegacyIfNeeded(legacyStore()) }
        assertEquals("downgrade-token", legacyStore().captureCommitted().connection?.token)
    }

    @Test fun metadataEditPreservesConnectionIdentityAndCompetingCredentialCasHasOneWinner() {
        val origin = validator.requireValid("https://one.example/")
        val initial = Connection(origin, "phone", "initial-token")
        val store = registryStore()
        val id = ServerId.random()
        assertTrue(store.insert(SavedServer(id, "One", initial)).let { it is RegistryMutationResult.Committed })
        val witness = store.find(id)!!.let { ServerConnectionWitness(id, it.credentialRevision, it.credentialIncarnationId, it.connection) }
        store.updateMetadata(id, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("Renamed")))
        assertSame(initial, store.find(id)!!.connection)
        assertTrue(store.replaceCredential(witness, initial) is RegistryMutationResult.Committed)
        val sameObjectSave = store.find(id)!!
        assertSame(initial, sameObjectSave.connection)
        assertEquals(witness.credentialIncarnationId, sameObjectSave.credentialIncarnationId)
        assertEquals(witness.credentialRevision + 1, sameObjectSave.credentialRevision)
        val raceWitness = ServerConnectionWitness(id, sameObjectSave.credentialRevision, sameObjectSave.credentialIncarnationId, sameObjectSave.connection)

        val ready = CountDownLatch(2)
        val startSignal = CountDownLatch(1)
        val committed = AtomicInteger()
        val workers = listOf("token-a", "token-b").map { token -> Thread {
            ready.countDown()
            check(startSignal.await(2, TimeUnit.SECONDS))
            val replacement = Connection(origin, "phone", token)
            if (store.replaceCredential(raceWitness, replacement) is RegistryMutationResult.Committed) committed.incrementAndGet()
        }.apply { start() } }
        assertTrue(ready.await(2, TimeUnit.SECONDS))
        startSignal.countDown()
        workers.forEach { it.join(2_000) }
        assertEquals(1, committed.get())
        val winner = store.find(id)!!.connection?.token
        assertTrue(winner == "token-a" || winner == "token-b")
    }

    @Test fun reorderIsOneDenseMetadataCommitAndPreservesCredentialWitnesses() {
        val store = registryStore()
        val first = SavedServer(ServerId.random(), "First", Connection(validator.requireValid("https://first.example/"), "phone", "first-token"))
        val second = SavedServer(ServerId.random(), "Second", Connection(validator.requireValid("https://second.example/"), "phone", "second-token"), sortOrder = 1)
        val third = SavedServer(ServerId.random(), "Third", Connection(validator.requireValid("https://third.example/"), "phone", "third-token"))
        store.insert(first)
        store.insert(second)
        store.insert(third)
        val before = store.capture()
        val witnesses = before.records.associate { it.serverId to ServerConnectionWitness(it.serverId, it.credentialRevision, it.credentialIncarnationId, it.connection) }
        val observed = mutableListOf<Long>()
        val registration = store.observe { observed += it.registryRevision }
        val committed = store.reorder(before.registryRevision, listOf(third.id, first.id, second.id)) as RegistryOrderResult.Committed

        assertEquals(before.registryRevision + 1, committed.capture.registryRevision)
        assertEquals(listOf(third.id, first.id, second.id), committed.capture.records.sortedBy { it.savedServer.sortOrder }.map { it.serverId })
        assertEquals(listOf(0, 1, 2), committed.capture.records.map { it.savedServer.sortOrder }.sorted())
        before.records.forEach { old ->
            val updated = committed.capture.find(old.serverId)!!
            assertEquals(witnesses[old.serverId], ServerConnectionWitness(updated.serverId, updated.credentialRevision, updated.credentialIncarnationId, updated.connection))
            assertSame(old.connection, updated.connection)
            assertEquals(old.metadataRevision + if (old.savedServer.sortOrder == committed.capture.find(old.serverId)!!.savedServer.sortOrder) 0 else 1,
                updated.metadataRevision)
        }
        assertEquals(1, observed.count { it == committed.capture.registryRevision }) // One committed publication.
        registration.close()
    }

    @Test fun reorderRejectsStaleOrPartialPermutationWithoutPublishingOrChangingRows() {
        val store = registryStore()
        val first = SavedServer(ServerId.random(), "First", Connection(validator.requireValid("https://first.example/"), "phone", "first-token"))
        val second = SavedServer(ServerId.random(), "Second", Connection(validator.requireValid("https://second.example/"), "phone", "second-token"))
        store.insert(first)
        store.insert(second)
        val before = store.capture()
        val observed = mutableListOf<Long>()
        val registration = store.observe { observed += it.registryRevision }

        assertTrue(store.reorder(before.registryRevision - 1, listOf(second.id, first.id)) is RegistryOrderResult.Conflict)
        assertTrue(store.reorder(before.registryRevision, listOf(second.id)) is RegistryOrderResult.Conflict)
        assertTrue(store.reorder(before.registryRevision, listOf(second.id, second.id)) is RegistryOrderResult.Conflict)

        assertEquals(before.registryRevision, store.capture().registryRevision)
        assertEquals(before.records, store.capture().records)
        assertEquals(listOf(before.registryRevision), observed)
        registration.close()
    }

    @Test fun insertAtRevisionCommitsOnlyAgainstExactPreInsertCapture() {
        val store = registryStore()
        val first = SavedServer(ServerId.random(), "First", Connection(validator.requireValid("https://first.example/"), "phone", "first-token"))
        assertTrue(store.insert(first) is RegistryMutationResult.Committed)
        val preInsert = store.capture()
        val second = SavedServer(ServerId.random(), "Second", Connection(validator.requireValid("https://second.example/"), "phone", "second-token"), sortOrder = 1)
        val revisions = mutableListOf<Long>()
        val registration = store.observe { revisions += it.registryRevision }

        assertTrue(store.updateMetadata(first.id, patch = ServerMetadataPatch(colorKey = FieldUpdate.Set("blue"))) is RegistryMutationResult.Committed)
        val afterMetadata = store.capture()
        val stale = store.insertAtRevision(preInsert.registryRevision, second)
        assertTrue(stale is RegistryMutationResult.Conflict)
        assertEquals(afterMetadata.registryRevision, store.capture().registryRevision)
        assertEquals(1, store.capture().records.size)

        val beforeInsert = store.capture()
        val committed = store.insertAtRevision(beforeInsert.registryRevision, second) as RegistryMutationResult.Committed
        assertEquals(beforeInsert.registryRevision + 1, committed.capture.registryRevision)
        assertEquals(second.id, committed.capture.records.last().serverId)
        assertEquals(2, committed.capture.records.size)
        assertEquals(listOf(1L, 2L, 3L), revisions)
        registration.close()
    }

    @Test fun revisionCheckedAdditionAppendsAfterDisplayedOrderAndNormalizesDenseOrderAtomically() {
        val store = registryStore()
        val first = SavedServer(ServerId.random(), "First", Connection(validator.requireValid("https://first.example/"), "phone", "first-token"))
        store.insert(first)
        store.updateMetadata(first.id, patch = ServerMetadataPatch(sortOrder = FieldUpdate.Set(5)))
        val before = store.capture()
        val second = SavedServer(ServerId.random(), "Second", Connection(validator.requireValid("https://second.example/"), "phone", "second-token"), sortOrder = 1)

        val result = store.insertAtRevision(before.registryRevision, second) as RegistryMutationResult.Committed

        assertEquals(listOf(0, 1), result.capture.records.map { it.savedServer.sortOrder })
        assertEquals(2, result.capture.find(first.id)!!.metadataRevision)
        assertSame(first.connection, result.capture.find(first.id)!!.connection)
        assertEquals(second.id, result.capture.records.last().serverId)
        assertEquals(before.registryRevision + 1, result.capture.registryRevision)
    }

    @Test fun invalidPairingLabelCannotCommitAndReopenAsCorruption() {
        val origin = validator.requireValid("https://one.example/")
        val store = registryStore()
        val id = ServerId.random()
        val initial = Connection(origin, "valid label", "initial-token")
        assertTrue(store.insert(SavedServer(id, "One", initial)) is RegistryMutationResult.Committed)
        val committedBefore = store.capture()
        val witness = store.find(id)!!.let { ServerConnectionWitness(id, it.credentialRevision, it.credentialIncarnationId, it.connection) }
        val rawBefore = context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .getString(EncryptedServerRegistryStore.RECORD, null)

        assertThrows(IllegalArgumentException::class.java) {
            store.replaceCredential(witness, Connection(origin, "x".repeat(81), "replacement-token"))
        }

        assertEquals(committedBefore.registryRevision, store.capture().registryRevision)
        assertSame(initial, store.find(id)!!.connection)
        val rawAfter = context.getSharedPreferences(EncryptedServerRegistryStore.PREFERENCES, Context.MODE_PRIVATE)
            .getString(EncryptedServerRegistryStore.RECORD, null)
        assertEquals(rawBefore, rawAfter)
        val reopened = registryStore().capture()
        assertEquals(committedBefore.registryRevision, reopened.registryRevision)
        assertEquals("valid label", reopened.records.single().savedServer.connection.label)
        assertEquals("initial-token", reopened.records.single().connection?.token)
    }

    private fun registryStore() = EncryptedServerRegistryStore(context, cipher, json, validator)
    private fun legacyStore() = EncryptedConnectionStore(context, cipher, json, validator)

    private fun seedLegacy(origin: String, label: String, token: String?, incarnation: String?) {
        val clear = """{"origin":"$origin","label":"$label","token":${token?.let { "\"$it\"" } ?: "null"},"incarnationId":${incarnation?.let { "\"$it\"" } ?: "null"}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val envelope = cipher.encrypt(clear)
        // Match the existing private legacy envelope wire shape without invoking migration code.
        val raw = """{"version":1,"iv":"${android.util.Base64.encodeToString(envelope.iv, android.util.Base64.NO_WRAP)}","ciphertext":"${android.util.Base64.encodeToString(envelope.ciphertext, android.util.Base64.NO_WRAP)}"}"""
        context.getSharedPreferences(EncryptedConnectionStore.PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString(EncryptedConnectionStore.RECORD, raw).commit()
    }

    private fun failCommits(delegate: android.content.SharedPreferences): android.content.SharedPreferences =
        java.lang.reflect.Proxy.newProxyInstance(
            android.content.SharedPreferences::class.java.classLoader,
            arrayOf(android.content.SharedPreferences::class.java),
        ) { _, method, args ->
            if (method.name == "edit") {
                val editor = delegate.edit()
                lateinit var wrappedEditor: Any
                wrappedEditor = java.lang.reflect.Proxy.newProxyInstance(
                    android.content.SharedPreferences.Editor::class.java.classLoader,
                    arrayOf(android.content.SharedPreferences.Editor::class.java),
                ) { _, editorMethod, editorArgs ->
                    if (editorMethod.name == "commit") false
                    else editorMethod.invoke(editor, *(editorArgs ?: emptyArray())).let { returned ->
                        if (returned === editor) wrappedEditor else returned
                    }
                }
                wrappedEditor
            } else {
                method.invoke(delegate, *(args ?: emptyArray()))
            }
        } as android.content.SharedPreferences

    private class FixtureCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = CipherEnvelope(byteArrayOf(7), plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())
        override fun decrypt(envelope: CipherEnvelope): ByteArray = envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private class SimulatedImportCrash : RuntimeException()
}
