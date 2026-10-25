package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
class DurableIntentJournalTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cipher = object : SecretCipher {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope {
            val engine = Cipher.getInstance("AES/GCM/NoPadding"); engine.init(Cipher.ENCRYPT_MODE, key)
            return CipherEnvelope(engine.iv, engine.doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray {
            val engine = Cipher.getInstance("AES/GCM/NoPadding"); engine.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv))
            return engine.doFinal(envelope.ciphertext)
        }
    }
    private val first = "5a19f221-8e1e-45d5-a2b5-6aa7d213f83b"
    private val second = "9c8f9d54-b544-4807-ac61-8b2baf884e40"
    private val connection = Connection(CollieOrigin("https://collie.example/mount/"), "phone", "private-bearer")
    private val address = PaneAddress(Scope("host1", "work"), "pane1")
    private val owner = DurableIntentOwner.from(connection, address)
    @Before fun reset() {
        File(context.noBackupFilesDir, "durable-intents-v1").deleteRecursively()
        File(context.noBackupFilesDir, "durable-intents-adopted-v1").deleteRecursively()
        listOf("", ".bak", ".new").forEach { File(context.noBackupFilesDir, "startup-mutation-durable-chat-v1$it").delete() }
    }
    private fun body(id: String, text: String = "Private draft λ 🐕") = buildJsonObject { put("requestId", id); put("turnId", "turn1"); put("text", text) }.toString()
    private fun migrationSource(): StartupMigrationSource {
        val incarnation = UUID.randomUUID().toString()
        return StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(),
            removalOriginalOwner(connection, incarnation), incarnation, connection,
            LegacyMigrationSourceProof("b".repeat(64), LegacyMigrationSourceProof.credentialDigest(connection, incarnation), incarnation), Scope())
    }
    private fun nativeSibling(): Pair<SavedServerCustodyRoute, DurableIntentOwner> {
        val connectionB = Connection(CollieOrigin("https://native-b.example/mount/"), "B", "native-b-private-token")
        val incarnationB = UUID.randomUUID().toString()
        return SavedServerCustodyRoute(ServerId.random(), incarnationB, removalOriginalOwner(connectionB, incarnationB)) to
            DurableIntentOwner.from(connectionB, address)
    }
    @Test fun secondHandleMappedResolutionCannotPermanentlyBlockOriginalRouteRetirement() {
        val source = migrationSource(); val route = requireNotNull(source.importedRoute)
        val scopeB = owner.copy(paneId = "other-pane")
        val firstHandle = DurableIntentJournal(context, cipher)
        assertTrue(firstHandle.reserve(owner, "send", first, body(first)))
        assertTrue(firstHandle.reserve(scopeB, "send", second, body(second, "B original UNKNOWN body")))
        assertTrue(firstHandle.reconcileStartupMigration(source) is StartupMigrationStepResult.Reconciled)
        val secondHandle = DurableIntentJournal(context, cipher)
        val (nativeB, nativeOwnerB) = nativeSibling()
        val nativeBody = body(first, "Independently routed B UNKNOWN body")
        assertTrue(secondHandle.reserve(nativeB, nativeOwnerB, "send", first, nativeBody))
        val heldB = (secondHandle.read(route, scopeB) as DurableIntentJournal.Lookup.Pending).record
        assertTrue(secondHandle.clear(route, scopeB, heldB))
        assertTrue(firstHandle.retire(route))
        assertEquals(DurableIntentJournal.Lookup.Empty, firstHandle.read(route, owner))
        assertEquals(DurableIntentJournal.Lookup.Empty, secondHandle.read(route, scopeB))
        assertEquals(DurableIntentJournal.Lookup.Empty, DurableIntentJournal(context, cipher).read(route, owner))
        assertEquals(nativeBody, (secondHandle.read(nativeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record.requestJson)
        assertEquals(nativeBody, (firstHandle.read(nativeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record.requestJson)
    }
    @Test fun originalRetirementKeepsExistingSiblingHandleBodyAndExplicitClearReserveFunctional() {
        val source = migrationSource(); val routeA = requireNotNull(source.importedRoute)
        val firstHandle = DurableIntentJournal(context, cipher)
        assertTrue(firstHandle.reserve(owner, "send", first, body(first)))
        assertTrue(firstHandle.reconcileStartupMigration(source) is StartupMigrationStepResult.Reconciled)
        val (routeB, nativeOwnerB) = nativeSibling()
        val secondHandle = DurableIntentJournal(context, cipher)
        val bodyB = body(second, "B exact retained UNKNOWN body")
        assertTrue(secondHandle.reserve(routeB, nativeOwnerB, "send", second, bodyB))
        val pendingB = (secondHandle.read(routeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record
        assertTrue(firstHandle.retire(routeA))
        assertEquals(pendingB, (secondHandle.read(routeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record)
        assertEquals(bodyB, pendingB.requestJson)
        assertFalse(secondHandle.reserve(routeB, nativeOwnerB, "send", UUID.randomUUID().toString(), body(first)))
        assertTrue(secondHandle.clear(routeB, nativeOwnerB, pendingB))
        val next = UUID.randomUUID().toString()
        assertTrue(secondHandle.reserve(routeB, nativeOwnerB, "send", next, body(next)))
        assertEquals(next, (firstHandle.read(routeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record.requestId)
        assertEquals(next, (DurableIntentJournal(context, cipher).read(routeB, nativeOwnerB) as DurableIntentJournal.Lookup.Pending).record.requestId)
        assertEquals(DurableIntentJournal.Lookup.Empty, secondHandle.read(routeA, owner))
    }

    @Test fun exactIntentSurvivesRestartAndDoesNotStoreCredentialsOrDraftInPlaintext() {
        val journal = DurableIntentJournal(context, cipher)
        assertTrue(journal.reserve(owner, "send", first, body(first)))
        val pending = DurableIntentJournal(context, cipher).read(owner) as DurableIntentJournal.Lookup.Pending
        assertEquals(body(first), pending.record.requestJson)
        val bytes = File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.single().readText()
        assertFalse(bytes.contains("private-bearer")); assertFalse(bytes.contains("Private draft")); assertFalse(bytes.contains("collie.example"))
        assertFalse(pending.record.toString().contains("Private draft")); assertFalse(owner.toString().contains("collie.example"))
    }
    @Test fun unresolvedIntentCannotBeReplacedAndLateOriginalReceiptCannotEraseSuccessor() {
        val journal = DurableIntentJournal(context, cipher)
        assertTrue(journal.reserve(owner, "send", first, body(first)))
        assertTrue(journal.reserve(owner, "send", first, body(first)))
        assertFalse(journal.reserve(owner, "send", first, body(first, "changed")))
        assertFalse(journal.reserve(owner, "send", second, body(second)))
        assertFalse(journal.clear(owner, second)); assertTrue(journal.clear(owner, first))
        assertTrue(journal.reserve(owner, "send", second, body(second)))
        assertFalse(journal.clear(owner, first))
        assertEquals(second, (journal.read(owner) as DurableIntentJournal.Lookup.Pending).record.requestId)
    }
    @Test fun exactOwnerSeparatesCredentialHostSessionAndPaneAndCorruptionBlocksReservation() {
        val journal = DurableIntentJournal(context, cipher)
        assertTrue(journal.reserve(owner, "send", first, body(first)))
        for (different in listOf(owner.copy(host = "host2"), owner.copy(session = "other"), owner.copy(paneId = "pane2"),
            DurableIntentOwner.from(Connection(connection.origin, "phone", "different-token"), address))) assertEquals(DurableIntentJournal.Lookup.Empty, journal.read(different))
        val file = File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.single()
        val bytes = file.readBytes(); bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
        assertEquals(DurableIntentJournal.Lookup.Unreadable, journal.read(owner))
        assertFalse(journal.reserve(owner, "send", second, body(second))); assertFalse(journal.clear(owner, first))
    }
    @Test fun explicitCorruptionRecoveryAndRetirementCannotEraseAnotherOwner() {
        val journal = DurableIntentJournal(context, cipher)
        val other = owner.copy(paneId = "pane2")
        assertTrue(journal.reserve(owner, "send", first, body(first)))
        assertTrue(journal.reserve(other, "send", second, body(second)))
        assertFalse(journal.discardUnreadable(owner))
        assertTrue(journal.retire(owner))
        assertEquals(second, (journal.read(other) as DurableIntentJournal.Lookup.Pending).record.requestId)
        File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.single().writeBytes(byteArrayOf(1, 2))
        assertEquals(DurableIntentJournal.Lookup.Unreadable, journal.read(other))
        assertTrue(journal.discardUnreadable(other))
        assertTrue(journal.reserve(other, "send", second, body(second)))
    }
    @Test fun separateJournalInstancesCannotReserveTwoDifferentRequestsConcurrently() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val firstResult = java.util.concurrent.atomic.AtomicBoolean()
        val secondResult = java.util.concurrent.atomic.AtomicBoolean()
        val a = Thread { gate.await(); firstResult.set(DurableIntentJournal(context, cipher).reserve(owner, "send", first, body(first))) }
        val b = Thread { gate.await(); secondResult.set(DurableIntentJournal(context, cipher).reserve(owner, "send", second, body(second))) }
        a.start(); b.start(); gate.countDown(); a.join(5000); b.join(5000)
        assertFalse(a.isAlive); assertFalse(b.isAlive)
        assertTrue(firstResult.get() xor secondResult.get())
    }
    @Test fun malformedAndMismatchedRequestsNeverReserve() {
        val journal = DurableIntentJournal(context, cipher)
        assertFalse(journal.reserve(owner, "answer", first, body(first)))
        assertFalse(journal.reserve(owner, "abort", first, body(first)))
        assertFalse(journal.reserve(owner, "send", first, body(second)))
        assertFalse(journal.reserve(owner, "send", first, body(first, "🐕".repeat(8193))))
        assertEquals(DurableIntentJournal.Lookup.Empty, journal.read(owner))
    }

    @Test fun savedServerRouteKeepsExactUnknownIntentAndRetirementTombstoneAcrossRestart() {
        val scopedOwner = ScopedCustodyOwner(connection.origin.value, connection.origin.value, "paired-device")
        val routeA = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", scopedOwner)
        val routeB = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", scopedOwner)
        val journal = DurableIntentJournal(context, cipher)
        val exactA = body(first)
        val exactB = body(second, "other private request")
        assertTrue(journal.reserve(routeA, owner, "send", first, exactA))
        assertTrue(journal.reserve(routeB, owner, "send", second, exactB))
        assertEquals(DurableIntentJournal.Lookup.Empty, journal.read(owner)) // Route rows never fall back to the untagged file.
        assertEquals(exactA, (journal.read(routeA, owner) as DurableIntentJournal.Lookup.Pending).record.requestJson)
        assertEquals(routeA, (journal.read(routeA, owner) as DurableIntentJournal.Lookup.Pending).record.savedServerRoute)

        assertTrue(journal.retire(routeA))
        val restored = DurableIntentJournal(context, cipher)
        assertEquals(DurableIntentJournal.Lookup.Empty, restored.read(routeA, owner))
        assertFalse(restored.reserve(routeA, owner, "send", first, exactA))
        assertEquals(exactB, (restored.read(routeB, owner) as DurableIntentJournal.Lookup.Pending).record.requestJson)
    }

    @Test fun zeroRowRouteRetirementFsyncsTombstoneAndBlocksLateReserve() {
        val serverId = com.lateapex.collie.domain.ServerId.random()
        val incarnation = "00000000-0000-0000-0000-000000000001"
        val route = SavedServerCustodyRoute(serverId, incarnation,
            ScopedCustodyOwner(connection.origin.value, connection.origin.value, "paired-device"))
        val journal = DurableIntentJournal(context, cipher)
        assertTrue(journal.retire(route))
        assertFalse(DurableIntentJournal(context, cipher).reserve(route, owner, "send", first, body(first)))
        assertEquals(DurableIntentJournal.Lookup.Empty, DurableIntentJournal(context, cipher).read(route, owner))

        // Owner is an independent second predicate: a marker for routeA cannot retire a sibling
        // owner witness sharing only the ServerId/incarnation selector.
        val conflictingOwnerRoute = SavedServerCustodyRoute(serverId, incarnation,
            ScopedCustodyOwner(connection.origin.value, connection.origin.value, "other-paired-device"))
        assertTrue(DurableIntentJournal(context, cipher).reserve(conflictingOwnerRoute, owner, "send", second, body(second)))
        val sibling = DurableIntentJournal(context, cipher)
        assertEquals(body(second), (sibling.read(conflictingOwnerRoute, owner) as DurableIntentJournal.Lookup.Pending).record.requestJson)
        assertEquals(DurableIntentJournal.Lookup.Empty, sibling.read(route, owner))
    }

    @Test fun unresolvedLegacyIntentBlocksRoutedReserveWithoutBeingAdopted() {
        val scopedOwner = ScopedCustodyOwner(connection.origin.value, connection.origin.value, "paired-device")
        val route = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", scopedOwner)
        val journal = DurableIntentJournal(context, cipher)
        assertTrue(journal.reserve(owner, "send", first, body(first)))

        val restored = DurableIntentJournal(context, cipher)
        assertFalse(restored.reserve(route, owner, "send", second, body(second)))
        assertEquals(DurableIntentJournal.Lookup.Empty, restored.read(route, owner))
        assertEquals(body(first), (restored.read(owner) as DurableIntentJournal.Lookup.Pending).record.requestJson)
    }

    @Test fun savedServerRouteRejectsNoncanonicalCredentialIncarnation() {
        assertTrue(runCatching {
            SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
                "1-1-1-1-1", ScopedCustodyOwner(connection.origin.value, connection.origin.value, "paired-device"))
        }.isFailure)
    }

    @Test fun routeRetirementQuotaNeverEvictsAndCountsAtomicFileSidecarsOnce() {
        val journal = DurableIntentJournal(context, cipher)
        val original = ScopedCustodyOwner(connection.origin.value, connection.origin.value, "paired-device")
        fun route() = SavedServerCustodyRoute(
            com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", original,
        )
        val retired = (0 until 128).map { route() }
        retired.forEach { assertTrue("retirement $it", journal.retire(it)) }

        val directory = File(context.noBackupFilesDir, "durable-intents-v1")
        val firstMarker = File(directory, "route-${retired.first().routeHash}-${retired.first().ownerHash}.retired")
        assertTrue(firstMarker.renameTo(File(firstMarker.path + ".bak")))
        File(directory, "route-${retired.last().routeHash}-${retired.last().ownerHash}.retired.new").writeBytes(byteArrayOf(1))

        assertTrue("exact retirement retry remains idempotent at capacity", journal.retire(retired.last()))
        assertFalse("new selector cannot evict prior fences", journal.retire(route()))
        val restarted = DurableIntentJournal(context, cipher)
        assertFalse(restarted.reserve(retired.first(), owner, "send", first, body(first)))
        assertFalse(restarted.reserve(retired.last(), owner, "send", second, body(second)))
    }
}
