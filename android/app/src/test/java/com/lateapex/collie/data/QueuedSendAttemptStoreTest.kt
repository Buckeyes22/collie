package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.Json
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueuedSendAttemptStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val json = Json { ignoreUnknownKeys = true }
    private val cipher = XorCipher()

    @Before
    fun clear() {
        context.getSharedPreferences("queued_send_attempts_v1", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun uncertainAttemptSurvivesStoreRecreationWithoutPlaintextActionData() {
        val first = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val pane = "1".repeat(64)
        val action = "2".repeat(64)
        assertTrue(first.observe(pane, action))
        assertTrue(first.recordBeforeDispatch(pane, action))

        val raw = context.getSharedPreferences("queued_send_attempts_v1", Context.MODE_PRIVATE)
            .getString("encrypted_attempts", "").orEmpty()
        assertFalse(raw.contains("queued text"))
        assertFalse(raw.contains("collie.example"))

        val restored = EncryptedQueuedSendAttemptStore(context, cipher, json)
        assertTrue(restored.wasAttempted(action))
        assertFalse(restored.recordBeforeDispatch(pane, action))
    }

    @Test
    fun changedAuthoritativeActionRetiresOnlyTheOldPaneLatch() {
        val store = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val pane = "1".repeat(64)
        val old = "2".repeat(64)
        val next = "3".repeat(64)
        val otherPaneAction = "4".repeat(64)
        assertTrue(store.observe(pane, old))
        assertTrue(store.recordBeforeDispatch(pane, old))
        assertTrue(store.observe("5".repeat(64), otherPaneAction))
        assertTrue(store.recordBeforeDispatch("5".repeat(64), otherPaneAction))

        assertTrue(store.observe(pane, next))
        assertFalse(store.wasAttempted(old))
        assertTrue(store.wasAttempted(otherPaneAction))
        assertTrue(store.recordBeforeDispatch(pane, next))
    }

    @Test
    fun routedLatchRetainsUnknownOriginalDigestAndLegacyDigestStillBlocksEveryRoute() {
        val owner = ScopedCustodyOwner("https://queue.test/", "https://queue.test/", "paired")
        val routeA = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", owner)
        val routeB = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", owner)
        val store = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val pane = "6".repeat(64)
        val legacyAction = "7".repeat(64)
        assertTrue(store.recordBeforeDispatch(pane, legacyAction))
        assertFalse(store.recordBeforeDispatch(routeA, pane, legacyAction))
        assertTrue(store.wasAttempted(routeA, legacyAction))

        val routedAction = "8".repeat(64)
        assertTrue(store.recordBeforeDispatch(routeA, pane, routedAction))
        assertTrue(store.recordBeforeDispatch(routeB, pane, routedAction)) // Explicit server routes are independent.
        val restored = EncryptedQueuedSendAttemptStore(context, cipher, json)
        assertTrue(restored.wasAttempted(routeA, routedAction))
        assertFalse(restored.recordBeforeDispatch(routeA, pane, routedAction))
    }

    @Test
    fun routedLatchAuthenticatesOriginalOwnerAndLegacyApisCannotMutateItsReceipt() {
        val owner = ScopedCustodyOwner("https://queue.test/", "https://queue.test/", "paired")
        val route = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", owner)
        val conflicting = route.copy(originalScopedCustodyOwner = owner.copy(pairedDeviceIdentity = "different-owner"))
        val pane = "a".repeat(64)
        val action = "b".repeat(64)
        val store = EncryptedQueuedSendAttemptStore(context, cipher, json)
        assertTrue(store.recordBeforeDispatch(route, pane, action))
        val preferences = context.getSharedPreferences("queued_send_attempts_v1", Context.MODE_PRIVATE)
        val original = preferences.getString("encrypted_attempts", null)

        assertTrue(store.wasAttempted(conflicting, action)) // Conflicting provenance fails closed.
        assertFalse(store.recordBeforeDispatch(conflicting, pane, "c".repeat(64)))
        store.recordOutcome(conflicting, action, EncryptedQueuedSendAttemptStore.OUTCOME_ACCEPTED)
        assertEquals(original, preferences.getString("encrypted_attempts", null))

        fun routedDigest(kind: String, value: String) = RetainedReadDatabase.digest(
            com.lateapex.collie.domain.CanonicalOwnedKey.encode(kind, listOf(route.routeHash, route.ownerHash, value)))
        val routedAction = routedDigest("queued-send-action-v1", action)
        val routedPane = routedDigest("queued-send-pane-v1", pane)
        assertFalse(store.wasAttempted(routedAction)) // Legacy readers see only untagged evidence.
        assertTrue(store.observe(routedPane, "d".repeat(64)))
        store.recordOutcome(routedAction, EncryptedQueuedSendAttemptStore.OUTCOME_ACCEPTED)
        assertEquals(original, preferences.getString("encrypted_attempts", null))

        val restored = EncryptedQueuedSendAttemptStore(context, cipher, json)
        assertTrue(restored.wasAttempted(route, action))
        assertFalse(restored.recordBeforeDispatch(route, pane, action))
        restored.recordOutcome(route, action, EncryptedQueuedSendAttemptStore.OUTCOME_ACCEPTED)
        assertFalse(original == preferences.getString("encrypted_attempts", null))
    }

    @Test fun startupDurablyQuarantinesOwnerlessLegacyDigestWithoutClearingItsDuplicateBarrier() {
        val store = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val pane = "c".repeat(64)
        val action = "d".repeat(64)
        assertTrue(store.recordBeforeDispatch(pane, action))
        val owner = ScopedCustodyOwner("https://queue.test/", "https://queue.test/", "e".repeat(64))
        val incarnation = UUID.randomUUID().toString()
        val source = StartupMigrationSource("queue-migration-${UUID.randomUUID()}", ServerId.random(), owner,
            incarnation, null, LegacyMigrationSourceProof("1".repeat(64), "2".repeat(64), incarnation), Scope(null, null, false))
        val first = store.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        assertEquals(1, first.receipt.quarantinedCount)
        assertTrue(store.wasAttempted(action))
        val route = requireNotNull(source.importedRoute)
        assertTrue(store.wasAttempted(route, action))
        val restored = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val repeated = restored.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        assertEquals(first.receipt, repeated.receipt)
        assertTrue(restored.wasAttempted(route, action))
        assertFalse(restored.recordBeforeDispatch(route, pane, action))
    }

    @Test fun falseCommitWithVisibleMemoryMutationCanBeReverifiedByFreshStoreWithoutLosingBarrier() {
        val store = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val pane = "a".repeat(64)
        val action = "b".repeat(64)
        assertTrue(store.recordBeforeDispatch(pane, action))
        val owner = ScopedCustodyOwner("https://queue.test/", "https://queue.test/", "c".repeat(64))
        val incarnation = UUID.randomUUID().toString()
        val source = StartupMigrationSource("queue-false-commit-${UUID.randomUUID()}", ServerId.random(), owner,
            incarnation, null, LegacyMigrationSourceProof("1".repeat(64), "2".repeat(64), incarnation), Scope(null, null, false))

        store.returnFalseAfterNextStoredCommitForTesting = true
        assertTrue(store.reconcileLegacyExact(source) is StartupMigrationStepResult.Unavailable)
        assertTrue("the untagged duplicate barrier remains visible", store.wasAttempted(action))

        // Robolectric returns the same SharedPreferences instance for this name. The fresh
        // store must re-commit and read back the exact envelope before accepting its prior marker.
        val retry = EncryptedQueuedSendAttemptStore(context, cipher, json)
        val result = retry.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        assertEquals(1, result.receipt.quarantinedCount)
        assertTrue(retry.wasAttempted(action))
        assertTrue(retry.wasAttempted(requireNotNull(source.importedRoute), action))
        assertFalse(retry.recordBeforeDispatch(requireNotNull(source.importedRoute), pane, action))
    }

    private class XorCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope =
            CipherEnvelope(byteArrayOf(11), plaintext.map { (it.toInt() xor 0x63).toByte() }.toByteArray())

        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x63).toByte() }.toByteArray()
    }
}
