package com.lateapex.collie.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual encrypted registry transactions, including dirty SharedPreferences memory failures. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SavedServerRemovalJournalTest {
    @Test fun removalAndExactOperationReceiptCommitTogetherBeforeDeferredObservers() {
        Fixture().use { f ->
            var notifications = 0
            val observer = f.store.observe { notifications++ }
            val original = f.store.capture().find(f.id)!!
            val before = notifications
            val deferred = f.store.removeForRetirement(f.witness(original), f.operation, listOf("original-admission"))
            assertTrue(deferred.committed)
            assertNull(f.store.find(f.id))
            assertEquals(before, notifications)
            assertEquals(f.operation, f.store.removalReceipts().single().operationId)
            assertSame(f.sibling.connection, f.store.find(f.sibling.serverId)?.connection)
            f.store.publishRetirement(requireNotNull(deferred.receipt))
            assertEquals(before + 1, notifications)
            observer.close()
        }
    }

    @Test fun coldReconstructionRetainsExactOwnerReceiptAndEachAcknowledgment() {
        Fixture().use { f ->
            val receipt = requireNotNull(f.store.removeForRetirement(f.witness(), f.operation,
                listOf("original-admission", "retained-content")).receipt)
            assertFalse(receipt.complete)
            val acknowledged = f.store.acknowledgeRemovalStep(receipt, "original-admission")
            val cold = f.cold()
            assertEquals(acknowledged, cold.removalReceipts().single())
            assertNull(cold.find(f.id))
            val done = cold.acknowledgeRemovalStep(acknowledged, "retained-content")
            assertTrue(done.complete)
            assertEquals(done, f.cold().removalReceipts().single())
            assertNull(f.cold().find(f.id))
        }
    }

    @Test fun wrongOriginalWitnessCannotCreateReceiptOrEraseCredentialSuccessor() {
        Fixture().use { f ->
            val original = f.witness()
            val replacement = Connection(original.connection!!.origin, "replacement", "new-token")
            assertTrue(f.store.replaceCredential(original, replacement) is RegistryMutationResult.Committed)
            val result = f.store.removeForRetirement(original, f.operation, listOf("original-admission"))
            assertFalse(result.committed)
            assertTrue(f.store.removalReceipts().isEmpty())
            assertSame(replacement, f.store.find(f.id)?.connection)
        }
    }

    @Test fun falseAppliedMemoryRemovalIsNotAuthorityEvenForAnotherHandleAndExplicitRetryCommits() =
        failedCommitDoesNotBecomeReceipt(throwAfterApply = false)

    @Test fun throwingAppliedMemoryRemovalIsNotAuthorityEvenForAnotherHandleAndExplicitRetryCommits() =
        failedCommitDoesNotBecomeReceipt(throwAfterApply = true)

    private fun failedCommitDoesNotBecomeReceipt(throwAfterApply: Boolean) {
        Fixture().use { f ->
            val original = f.witness()
            f.failNext = if (throwAfterApply) "throw" else "false"
            assertThrows(IllegalStateException::class.java) {
                f.store.removeForRetirement(original, f.operation, listOf("original-admission"))
            }
            val second = EncryptedServerRegistryStore(f.context, f.cipher, Json, OriginValidator(), f.preferences)
            assertSame(original.connection, second.find(f.id)?.connection)
            assertTrue(second.removalReceipts().isEmpty())
            val retry = second.removeForRetirement(original, f.operation, listOf("original-admission"))
            assertTrue(retry.committed)
            assertNull(second.find(f.id))
            assertEquals(requireNotNull(retry.receipt), f.cold().removalReceipts().single())
        }
    }

    @Test fun repairCommitsNewIncarnationAndOriginalRetirementInOneEnvelope() {
        Fixture().use { f ->
            val old = f.witness()
            val replacement = Connection(old.connection!!.origin, "repaired", "new-token")
            val outcome = f.store.replaceForRetirement(old, replacement, f.operation, listOf("original-admission"))
            val receipt = requireNotNull(outcome.receipt)
            assertEquals("repair", receipt.kind)
            assertEquals(old.credentialIncarnationId, receipt.credentialIncarnation)
            assertNotEquals(old.credentialIncarnationId, receipt.replacementIncarnation)
            assertSame(replacement, f.store.find(f.id)?.connection)
            assertEquals(receipt.replacementIncarnation, f.store.find(f.id)?.credentialIncarnationId)
            assertEquals(receipt, f.cold().removalReceipts().single())
        }
    }

    @Test fun laterCredentialClearDoesNotInvalidatePriorRepairRetirementProof() {
        Fixture().use { f ->
            val before = f.witness()
            val replacement = Connection(before.connection!!.origin, "repaired", "new-token")
            val receipt = requireNotNull(f.store.replaceForRetirement(before, replacement, f.operation,
                listOf("original-admission")).receipt)
            assertTrue(f.store.replaceCredential(f.witness(), null) is RegistryMutationResult.Committed)
            assertEquals(receipt, f.cold().removalReceipts().single())
        }
    }

    @Test fun readdingSameOriginGetsNewIdAndNeverRestoresOldReceiptAuthority() {
        Fixture().use { f ->
            val old = f.witness()
            val receipt = requireNotNull(f.store.removeForRetirement(old, f.operation, listOf("original-admission")).receipt)
            val newId = ServerId.random()
            val newConnection = Connection(old.connection!!.origin, "new identity", "fresh-token")
            assertTrue(f.store.insert(SavedServer(newId, "New", newConnection)) is RegistryMutationResult.Committed)
            f.store.acknowledgeRemovalStep(receipt, "original-admission")
            assertNull(f.store.find(f.id))
            assertSame(newConnection, f.store.find(newId)?.connection)
            assertThrows(IllegalArgumentException::class.java) { f.store.insert(SavedServer(f.id, "Old", newConnection)) }
        }
    }

    @Test fun missingHistoricalIncarnationStaysNullAndCannotProduceRoute() {
        Fixture().use { f ->
            val id = ServerId.random()
            val connection = Connection(OriginValidator().requireValid("https://legacy-removal.fixture/"), "legacy", "legacy-token")
            f.store.insert(SavedServer(id, "Legacy", connection), credentialIncarnationId = null)
            val row = f.store.find(id)!!
            val receipt = requireNotNull(f.store.removeForRetirement(f.witness(row), f.operation,
                listOf("original-admission")).receipt)
            assertNull(receipt.credentialIncarnation)
            assertNull(receipt.route)
            assertNotNull(receipt.originalOwner)
            assertEquals(receipt, f.cold().removalReceipts().single())
        }
    }

    private class Fixture : AutoCloseable {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val name = "removal-${UUID.randomUUID()}"
        val context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir() = File(app.noBackupFilesDir, name).apply { mkdirs() }
        }
        val cipher = AgentFixtureCipher()
        val delegate = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        var failNext: String? = null
        val preferences = object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val actual = delegate.edit()
                return object : SharedPreferences.Editor by actual {
                    override fun putString(key: String, value: String?): SharedPreferences.Editor { actual.putString(key, value); return this }
                    override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { actual.putBoolean(key, value); return this }
                    override fun commit(): Boolean {
                        val failure = failNext; failNext = null
                        val acknowledged = actual.commit()
                        if (failure == "throw") error("Controlled mutation after apply")
                        return failure != "false" && acknowledged
                    }
                }
            }
        }
        val store = EncryptedServerRegistryStore(context, cipher, Json, OriginValidator(), preferences)
        val id = ServerId.random()
        val operation = UUID.randomUUID().toString()
        val sibling: ServerRegistryRecord
        init {
            store.insert(SavedServer(id, "Original", Connection(OriginValidator().requireValid("https://removal.fixture/"), "phone", "original-token")))
            val siblingId = ServerId.random()
            store.insert(SavedServer(siblingId, "Sibling", Connection(OriginValidator().requireValid("https://sibling-removal.fixture/"), "sibling", "sibling-token")))
            sibling = store.find(siblingId)!!
        }
        fun witness(row: ServerRegistryRecord = store.find(id)!!) = ServerConnectionWitness(row.serverId,
            row.credentialRevision, row.credentialIncarnationId, row.connection)
        fun cold(): EncryptedServerRegistryStore {
            EncryptedServerRegistryStore.forgetBackendForTesting(preferences)
            return EncryptedServerRegistryStore(context, cipher, Json, OriginValidator(), preferences)
        }
        override fun close() { context.noBackupFilesDir.deleteRecursively() }
    }
}
