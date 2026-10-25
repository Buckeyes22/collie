package com.lateapex.collie.notifications

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.domain.ServerId
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class NativePushRegistryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cipher = XorCipher()
    private val keyA = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val keyB = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private lateinit var registry: NativePushRegistry
    private lateinit var ownerA: NativePushOwner
    private lateinit var ownerB: NativePushOwner

    @Before fun setUp() {
        FileAccess.clear(context)
        registry = NativePushRegistry(context, cipher)
        ownerA = owner("10000000-0000-4000-8000-000000000001", "a")
        ownerB = owner("20000000-0000-4000-8000-000000000002", "b")
    }

    @Test fun sameSlotWatermarksBelongToIndependentOwnersAndSurviveRestart() {
        registry.write(ownerA, enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA))
        registry.write(ownerB, enrollment(ownerB, "instance_b", "registration_bbbbbbbb", keyB))
        val receiverA = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
        val receiverB = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerB), { true }, { 1000 })

        assertNotNull(receiverA.accept(signed(keyA, payload("registration_aaaaaaaa", 7)), true, "instance_a"))
        assertNotNull(receiverB.accept(signed(keyB, payload("registration_bbbbbbbb", 2)), true, "instance_b"))
        assertNull(receiverA.accept(signed(keyA, payload("registration_aaaaaaaa", 6)), true, "instance_a"))

        val restarted = NativePushRegistry(context, cipher)
        assertEquals(7L, restarted.read(ownerA)!!.sequences["same-slot"])
        assertEquals(2L, restarted.read(ownerB)!!.sequences["same-slot"])
        assertNull(NativePushReceiverCustody(OwnerBoundNativePushStore(restarted, ownerA), { true }, { 1000 })
            .accept(signed(keyA, payload("registration_aaaaaaaa", 7)), true, "instance_a"))
    }

    @Test fun retiringALeavesBAndAStaleAdapterCannotAcceptSuccessorCallbacks() {
        val oldA = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, oldA)
        registry.write(ownerB, enrollment(ownerB, "instance_b", "registration_bbbbbbbb", keyB))
        assertNotNull(NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
            .accept(signed(keyA, payload("registration_aaaaaaaa", 1)), true, oldA.instance))

        val retired = registry.retire(ownerA)!!
        assertTrue(retired.retired)
        assertEquals("instance_b", registry.read(ownerB)!!.instance)
        assertThrows(IllegalStateException::class.java) { registry.write(ownerA, oldA) }
        val successor = enrollment(ownerA, "instance_a2", "registration_cccccccc", keyA)
        registry.write(ownerA, successor)

        val staleReceiver = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
        assertNull(staleReceiver.accept(signed(keyA, payload("registration_aaaaaaaa", 2)), true, "instance_a"))
        assertEquals(0, registry.read(ownerB)!!.sequences.size)
        assertEquals("instance_a2", registry.read(ownerA)!!.instance)
    }

    @Test fun corruptPresentRegistryFailsClosedAndAbsentIsDistinct() {
        assertNull(registry.read(ownerA))
        context.noBackupFilesDir.resolve("native-push-owner-registry-v1").writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(PushRegistryRecoveryException::class.java) { registry.read(ownerA) }
        assertThrows(PushRegistryRecoveryException::class.java) {
            registry.write(ownerA, enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA))
        }
    }

    @Test fun failedCommitKeepsPreviousRecordAndBoundsRefuseWithoutEviction() {
        val state = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, state)
        registry.beforeCommitForTesting = { error("simulated AtomicFile write failure") }
        assertThrows(IllegalStateException::class.java) {
            registry.compareAndSet(ownerA, state, state.copy(bindingId = "abcdefghijklmnop"))
        }
        registry.beforeCommitForTesting = {}
        assertEquals(state, NativePushRegistry(context, cipher).read(ownerA))
        assertThrows(IllegalArgumentException::class.java) {
            registry.write(ownerB, enrollment(ownerB, "instance_b", "registration_bbbbbbbb", keyB)
                .copy(sequences = (0..128).associate { "slot$it" to it.toLong() }))
        }
        assertEquals(state, registry.read(ownerA))
        assertNull(registry.read(ownerB))
    }

    @Test fun competingHandlesCannotCommitAStaleSequenceOrRetirement() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, initial)
        val otherHandle = NativePushRegistry(context, cipher)
        val higher = initial.copy(sequences = mapOf("same-slot" to 10L))
        assertTrue(otherHandle.compareAndSet(ownerA, initial, higher))
        val stale = initial.copy(sequences = mapOf("same-slot" to 5L))
        assertFalse(registry.compareAndSet(ownerA, initial, stale))
        assertFalse(registry.compareAndSet(ownerA, initial, initial.copy(retired = true)))
        assertEquals(10L, registry.read(ownerA)!!.sequences["same-slot"])
    }

    @Test fun delayedRegistrationCallbackCannotRollBackBindingOrSequenceLedger() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
            .copy(sequences = mapOf("same-slot" to 5L))
        registry.write(ownerA, initial)
        val newer = initial.copy(
            registrationId = "registration_bbbbbbbb",
            endpoint = "https://push.example/newer",
        )
        assertTrue(registry.compareAndSet(ownerA, initial, newer))

        assertThrows(IllegalStateException::class.java) { registry.write(ownerA, initial) }
        assertFalse(registry.compareAndSet(ownerA, newer, newer.copy(sequences = emptyMap())))
        assertEquals(newer, registry.read(ownerA))
    }

    @Test fun dormantLegacyMappingRequiresExactPresentIncarnationOriginAndHash() {
        val legacy = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        assertTrue(registry.importLegacyExact(legacy, ownerA))
        assertFalse(registry.importLegacyExact(legacy, ownerA))
        val wrongOwner = ownerA.copy(credentialHash = "f".repeat(64))
        assertFalse(registry.importLegacyExact(legacy.copy(instance = "instance_c"), wrongOwner))
        assertThrows(IllegalArgumentException::class.java) {
            NativePushOwner(ownerA.serverId, "", ownerA.origin, ownerA.credentialHash)
        }
    }

    @Test fun exactLegacyProofCannotMapToSecondSavedServerId() {
        registry.write(ownerA, enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA))
        val alias = ownerA.copy(serverId = ServerId.random())
        val legacy = enrollment(alias, "instance_legacy", "registration_bbbbbbbb", keyA)
        assertFalse(registry.importLegacyExact(legacy, alias))
        assertEquals("instance_a", registry.read(ownerA)!!.instance)
        assertNull(registry.read(alias))
    }

    @Test fun retiredRegistrationCannotRestartWithAnEmptyReplayLedger() {
        val old = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, old)
        val oldReceiver = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
        assertNotNull(oldReceiver.accept(signed(keyA, payload("registration_aaaaaaaa", 7)), true, old.instance))
        assertEquals(7L, registry.retire(ownerA)!!.sequences["same-slot"])

        val attemptedReuse = enrollment(ownerA, "instance_a2", "registration_aaaaaaaa", keyA)
        assertThrows(IllegalArgumentException::class.java) { registry.write(ownerA, attemptedReuse) }

        val restarted = NativePushRegistry(context, cipher)
        assertEquals(7L, restarted.read(ownerA)!!.sequences["same-slot"])
        assertNull(NativePushReceiverCustody(OwnerBoundNativePushStore(restarted, ownerA), { true }, { 1000 })
            .accept(signed(keyA, payload("registration_aaaaaaaa", 7)), true, old.instance))
    }

    @Test fun rotatedRegistrationHistorySurvivesRestartAndCannotMoveToAFreshInstance() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, initial)
        val originalMessage = signed(keyA, payload("registration_aaaaaaaa", 7))
        val receiver = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
        assertNotNull(receiver.accept(originalMessage, true, initial.instance))
        val accepted = registry.read(ownerA)!!
        val rotated = accepted.copy(registrationId = "registration_bbbbbbbb")
        assertTrue(registry.compareAndSet(ownerA, accepted, rotated))

        val restarted = NativePushRegistry(context, cipher)
        // Rotation back within the same instance is legitimate, with its replay ledger intact.
        assertTrue(restarted.compareAndSet(ownerA, rotated, accepted))
        assertNull(receiver.accept(originalMessage, true, initial.instance))
        assertTrue(restarted.compareAndSet(ownerA, accepted, rotated))
        assertEquals(7L, restarted.retire(ownerA)!!.sequences["same-slot"])

        val afterRetirement = NativePushRegistry(context, cipher)
        val attemptedReuse = enrollment(ownerA, "instance_a2", "registration_aaaaaaaa", keyA)
        assertThrows(IllegalArgumentException::class.java) { afterRetirement.write(ownerA, attemptedReuse) }
        // Beginning without a registration ID cannot bypass reservations in a later callback CAS.
        val fresh = attemptedReuse.copy(registrationId = null)
        afterRetirement.write(ownerA, fresh)
        assertFalse(afterRetirement.compareAndSet(ownerA, fresh, attemptedReuse))
        assertNull(NativePushReceiverCustody(OwnerBoundNativePushStore(afterRetirement, ownerA), { true }, { 1000 })
            .accept(originalMessage, true, fresh.instance))
        val legitimate = fresh.copy(registrationId = "registration_cccccccc")
        assertTrue(afterRetirement.compareAndSet(ownerA, fresh, legitimate))
        assertNotNull(NativePushReceiverCustody(OwnerBoundNativePushStore(afterRetirement, ownerA), { true }, { 1000 })
            .accept(signed(keyA, payload("registration_cccccccc", 1)), true, fresh.instance))
        assertEquals(7L, afterRetirement.readInstance(ownerA, initial.instance)!!.sequences["same-slot"])
    }

    @Test fun retiredRowsCannotEraseRegistrationReservationsAfterRestart() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, initial)
        val originalMessage = signed(keyA, payload("registration_aaaaaaaa", 7))
        assertNotNull(NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
            .accept(originalMessage, true, initial.instance))
        val retired = registry.retire(ownerA)!!

        val restarted = NativePushRegistry(context, cipher)
        assertFalse(restarted.compareAndSet(ownerA, retired, retired.copy(registrationId = null)))
        assertFalse(restarted.compareAndSet(ownerA, retired, retired.copy(registrationId = "registration_bbbbbbbb")))
        assertFalse(restarted.compareAndSet(ownerA, retired, retired.copy(sequences = emptyMap())))
        assertTrue(restarted.compareAndSet(ownerA, retired, retired))
        val afterMutation = NativePushRegistry(context, cipher)
        assertEquals(retired, afterMutation.read(ownerA))
        assertThrows(IllegalArgumentException::class.java) {
            afterMutation.write(ownerA, initial.copy(instance = "instance_a2", sequences = emptyMap()))
        }
        assertNull(NativePushReceiverCustody(OwnerBoundNativePushStore(afterMutation, ownerA), { true }, { 1000 })
            .accept(originalMessage, true, initial.instance))
    }

    @Test fun failedRotationDoesNotReserveAnUncommittedRegistration() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
            .copy(sequences = mapOf("same-slot" to 7L))
        registry.write(ownerA, initial)
        registry.beforeCommitForTesting = { error("simulated registration history commit failure") }
        assertThrows(IllegalStateException::class.java) {
            registry.compareAndSet(ownerA, initial, initial.copy(registrationId = "registration_bbbbbbbb", sequences = emptyMap()))
        }
        registry.beforeCommitForTesting = {}

        val restarted = NativePushRegistry(context, cipher)
        assertEquals(initial, restarted.read(ownerA))
        assertEquals(initial.sequences, restarted.registrationWatermarks(ownerA, initial.instance, "registration_aaaaaaaa"))
        assertNull(restarted.registrationWatermarks(ownerA, initial.instance, "registration_bbbbbbbb"))
        restarted.retire(ownerA)
        val replacement = initial.copy(instance = "instance_a2", registrationId = "registration_bbbbbbbb")
        restarted.write(ownerA, replacement)
        assertEquals(replacement, NativePushRegistry(context, cipher).read(ownerA))
    }

    @Test fun actualServerRegistrationRotationStartsAtOneAndRestoresPriorReplayHistory() {
        val initial = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        val sibling = enrollment(ownerB, "instance_b", "registration_sibling1", keyB)
        registry.write(ownerA, initial)
        registry.write(ownerB, sibling)
        val receiver = NativePushReceiverCustody(OwnerBoundNativePushStore(registry, ownerA), { true }, { 1000 })
        val originalMessage = signed(keyA, payload("registration_aaaaaaaa", 7))
        assertNotNull(receiver.accept(originalMessage, true, initial.instance))
        val accepted = registry.read(ownerA)!!
        // bridge/native-push.ts creates a fresh sequence:0 row for the same installation.
        val rotated = accepted.copy(registrationId = "registration_bbbbbbbb", sequences = emptyMap())
        assertTrue(registry.compareAndSet(ownerA, accepted, rotated))
        assertNotNull(receiver.accept(signed(keyA, payload("registration_bbbbbbbb", 1)), true, initial.instance))
        assertNull(receiver.accept(originalMessage, true, initial.instance))

        val restarted = NativePushRegistry(context, cipher)
        val current = restarted.read(ownerA)!!
        assertEquals(1L, current.sequences["same-slot"])
        assertFalse(restarted.compareAndSet(ownerA, current, current.copy(registrationId = "registration_aaaaaaaa")))
        val history = restarted.registrationWatermarks(ownerA, initial.instance, "registration_aaaaaaaa")!!
        assertEquals(mapOf("same-slot" to 7L), history)
        assertNull(restarted.registrationWatermarks(ownerB, initial.instance, "registration_aaaaaaaa"))
        assertNull(restarted.registrationWatermarks(ownerA, sibling.instance, "registration_aaaaaaaa"))
        val restored = current.copy(registrationId = "registration_aaaaaaaa", sequences = history)
        assertTrue(restarted.compareAndSet(ownerA, current, restored))
        val restoredReceiver = NativePushReceiverCustody(OwnerBoundNativePushStore(NativePushRegistry(context, cipher), ownerA), { true }, { 1000 })
        assertNull(restoredReceiver.accept(originalMessage, true, initial.instance))
        assertNotNull(restoredReceiver.accept(signed(keyA, payload("registration_aaaaaaaa", 8)), true, initial.instance))
        assertEquals(sibling, restarted.read(ownerB))
        assertEquals(mapOf("same-slot" to 1L), restarted.registrationWatermarks(ownerA, initial.instance, "registration_bbbbbbbb"))
    }

    @Test fun archivedReplayBudgetRefusesOverflowWithoutLosingCurrentOrPriorLedgers() {
        val sibling = enrollment(ownerB, "instance_b", "registration_sibling1", keyB)
        registry.write(ownerB, sibling)
        val ledger = (0 until 128).associate { "slot$it" to 7L }
        var current = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA).copy(sequences = ledger)
        registry.write(ownerA, current)
        for (index in 1 until 64) {
            val replacement = current.copy(registrationId = "registration_${index.toString().padStart(8, '0')}")
            assertTrue(registry.compareAndSet(ownerA, current, replacement))
            current = replacement
        }
        val full = current
        assertThrows(IllegalArgumentException::class.java) {
            registry.compareAndSet(ownerA, full, full.copy(registrationId = "registration_overflow"))
        }
        val restarted = NativePushRegistry(context, cipher)
        assertEquals(full, restarted.read(ownerA))
        assertEquals(sibling, restarted.read(ownerB))
        assertEquals(ledger, restarted.registrationWatermarks(ownerA, full.instance, "registration_aaaaaaaa"))
        assertNull(restarted.registrationWatermarks(ownerA, full.instance, "registration_overflow"))
        // At capacity an existing registration can still advance its own slot watermark.
        assertTrue(restarted.compareAndSet(ownerA, full, full.copy(sequences = ledger + ("slot0" to 8L))))
    }

    @Test fun registrationHistoryRefusesOverflowWithoutEvictingOldReservations() {
        val sibling = enrollment(ownerB, "instance_b", "registration_bbbbbbbb", keyB)
        registry.write(ownerB, sibling)
        var current = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA)
        registry.write(ownerA, current)
        for (index in 1..254) {
            val rotated = current.copy(registrationId = "registration_${index.toString().padStart(8, '0')}")
            assertTrue(registry.compareAndSet(ownerA, current, rotated))
            current = rotated
        }
        val full = current
        assertThrows(IllegalArgumentException::class.java) {
            registry.compareAndSet(ownerA, full, full.copy(registrationId = "registration_overflow"))
        }
        val restarted = NativePushRegistry(context, cipher)
        assertEquals(full, restarted.read(ownerA))
        assertEquals(sibling, restarted.read(ownerB))
        // Existing IDs remain usable by their original instance even at the history bound.
        val originalRegistration = full.copy(registrationId = "registration_aaaaaaaa")
        assertTrue(restarted.compareAndSet(ownerA, full, originalRegistration))
        restarted.retire(ownerA)
        val afterRetirement = NativePushRegistry(context, cipher)
        assertThrows(IllegalArgumentException::class.java) {
            afterRetirement.write(ownerA, originalRegistration.copy(instance = "instance_a2"))
        }
        assertEquals(originalRegistration.copy(retired = true), afterRetirement.read(ownerA))
        assertEquals(sibling, afterRetirement.read(ownerB))
    }

    @Test fun legacyImportCannotReviveAnExactOwnerBindingTombstone() {
        val binding = "binding_identifier"
        val tombstone = PushRetirementOutboxEntry(ownerA.serverId, ownerA.credentialIncarnation, binding, 9)
        assertTrue(registry.enqueueRetirement(tombstone))
        val legacy = enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA).copy(
            bindingId = binding,
            bindingRevision = 9,
        )
        assertFalse(registry.importLegacyExact(legacy, ownerA))
        assertNull(registry.read(ownerA))
    }

    @Test fun ownerQualifiedRetirementOutboxPersistsExactPendingAndAcknowledgesOnlyExactOwnerEvent() {
        val binding = "binding_identifier"
        registry.write(ownerA, enrollment(ownerA, "instance_a", "registration_aaaaaaaa", keyA).copy(
            bindingId = binding, bindingRevision = 4,
        ))
        registry.write(ownerB, enrollment(ownerB, "instance_b", "registration_bbbbbbbb", keyB).copy(
            bindingId = binding, bindingRevision = 4,
        ))
        val eventA = ProxyBindingRetirement(binding, 4, ownerA.serverId.value, ownerA.credentialIncarnation)
        assertTrue(registry.enqueueRetirement(eventA))
        assertTrue(registry.read(ownerA)!!.retired)
        assertFalse(registry.read(ownerB)!!.retired)
        assertFalse(registry.enqueueRetirement(ProxyBindingRetirement(binding, 4)))

        val restarted = NativePushRegistry(context, cipher)
        val pending = restarted.pendingRetirements()
        assertEquals(listOf(PushRetirementOutboxEntry(ownerA.serverId, ownerA.credentialIncarnation, binding, 4)), pending)
        val wrongOwnerAck = pending.single().copy(serverId = ownerB.serverId)
        assertFalse(restarted.acknowledgeRetirement(wrongOwnerAck))
        assertEquals(pending, restarted.pendingRetirements())
        assertTrue(restarted.acknowledgeRetirement(pending.single()))
        assertTrue(restarted.pendingRetirements().isEmpty())
        // Durable tombstones make source redelivery idempotent after ACK.
        assertTrue(restarted.enqueueRetirement(eventA))
        assertTrue(restarted.pendingRetirements().isEmpty())
    }

    @Test fun retirementOutboxRefusesOverflowWithoutDroppingUnacknowledgedEvents() {
        val entries = (1..128).map { revision ->
            PushRetirementOutboxEntry(ownerA.serverId, ownerA.credentialIncarnation, "binding_identifier", revision.toLong())
        }
        entries.forEach { assertTrue(registry.enqueueRetirement(it)) }
        val before = registry.pendingRetirements()
        assertEquals(128, before.size)
        assertFalse(registry.enqueueRetirement(PushRetirementOutboxEntry(
            ownerA.serverId, ownerA.credentialIncarnation, "binding_identifier", 129,
        )))
        assertEquals(before, NativePushRegistry(context, cipher).pendingRetirements())
    }

    private fun owner(incarnation: String, token: String): NativePushOwner {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(("https://collie.example/\u0000$token").encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return NativePushOwner(ServerId.random(), incarnation, "https://collie.example/", hash)
    }

    private fun enrollment(owner: NativePushOwner, instance: String, registration: String, key: java.security.KeyPair) =
        PushEnrollment(instance, owner.origin, owner.credentialIncarnation, owner.credentialHash,
            registrationId = registration, signingPublicKey = encode(key.public.encoded))

    private fun payload(registration: String, sequence: Int) = buildJsonObject {
        put("schemaVersion", 1)
        put("registrationId", registration)
        put("slot", "same-slot")
        put("sequence", sequence)
        put("expiresAt", 3000)
        put("kind", "blocked")
        put("title", "Needs you")
        put("body", "Work")
        putJsonObject("target") { put("screen", "pane"); put("paneId", "p1") }
    }.toString()

    private fun signed(key: java.security.KeyPair, payload: String): ByteArray = buildJsonObject {
        put("payload", payload)
        put("signature", Signature.getInstance("Ed25519").run {
            initSign(key.private); update(payload.encodeToByteArray()); encode(sign())
        })
    }.toString().encodeToByteArray()

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private class XorCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray) = CipherEnvelope(ByteArray(12), xor(plaintext))
        override fun decrypt(envelope: CipherEnvelope) = xor(envelope.ciphertext)
        private fun xor(value: ByteArray) = value.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private object FileAccess {
        fun clear(context: Context) {
            listOf("native-push-owner-registry-v1", "native-push-v1", "native-push-retirements-v1")
                .forEach { context.noBackupFilesDir.resolve(it).delete() }
        }
    }
}
