package com.lateapex.collie.auth

import com.lateapex.collie.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ProxyLanePublicationTest {
    private fun actor(f: ProxyHttpsFixture, lane: LaneId, navigation: Long, incarnation: String = "inc-a") =
        ScopedReadContext(f.actor.key.copy(laneId = lane), f.connection, navigation,
            connectionIncarnation = incarnation, laneId = lane)

    private fun retirement(actor: ScopedReadContext, reason: AuthorityInvalidation) =
        AuthorityRetirement(reason, actor.custodyOwner, true, actor.connection, actor.connectionIncarnation,
            actor.key.connectionGeneration, actor.navigationGeneration, laneId = actor.laneId)

    @Test fun alternatingUnrelatedCountersDoNotAdoptBindingAndLocalCleanupCannotEraseSiblingTransaction() {
        ProxyHttpsFixture().use { f ->
            val a = actor(f, LaneId.create(), 100)
            val b = actor(f, LaneId.create(), 1)
            val binding = ProxyBindingWitness(f.issuer, "operator", f.key.thumbprint, "abcdefghijklmnop", 7)
            val record = f.store.record()!!.copyCustody(custody = a.custodyVersion, binding = binding,
                tokens = ProxyTokens("access", "refresh", "operator", Long.MAX_VALUE, f.key.thumbprint, "nonce"))
            f.store.write(record)
            val leaseA = f.store.captureOwned(a).first
            val leaseB = f.store.captureOwned(b).first
            assertEquals(record.revision, f.store.record()!!.revision)
            assertEquals(a.custodyVersion, f.store.record()!!.custody)
            assertTrue(f.store.current(leaseA)); assertTrue(f.store.current(leaseB))
            // A advances within its own lane. B remains usable with a much smaller counter.
            val nextA = actor(f, a.laneId, 101)
            f.store.captureOwned(nextA)
            assertTrue(f.store.current(leaseB))
            assertEquals(record.revision, f.store.record()!!.revision)
            val stable = f.store.record()!!
            val newBLease = f.store.captureOwned(b).first
            assertEquals(stable.revision, f.store.record()!!.revision)
            assertEquals(binding, f.store.record()!!.binding)
            assertFalse(f.store.current(leaseA))
            val transaction = ProxyTransaction("state-b", "nonce", "verifier", Long.MAX_VALUE,
                b.key.pairedDeviceIdentity, b.key.connectionGeneration, "process", b.custodyVersion)
            assertTrue(f.store.commit(newBLease, stable.copyCustody(transaction = transaction)))
            val callbackB = f.store.captureOwned(b).first
            val before = f.store.record()!!
            assertTrue(f.store.retireOwned(retirement(nextA, AuthorityInvalidation.SCOPE_CHANGED), removeRecord = true))
            assertEquals(before.revision, f.store.record()!!.revision)
            assertEquals("state-b", f.store.record()!!.transaction!!.state)
            assertEquals(binding, f.store.record()!!.binding)
            assertTrue(f.store.current(callbackB))
            assertTrue(f.store.pendingRetirements().isEmpty())
            assertTrue(f.store.retireOwned(retirement(b, AuthorityInvalidation.DISCONNECTED), removeRecord = true))
            assertFalse(f.store.current(callbackB)); assertNull(f.store.record())
            assertEquals(listOf(ProxyBindingRetirement(binding.bindingId, binding.revision)), f.store.pendingRetirements())
        }
    }

    @Test fun stalePresentationAckCannotInvalidateSuccessorLeaseAndRecaptureCannotReviveRetiredLease() {
        ProxyHttpsFixture().use { f ->
            val old = actor(f, LaneId.create(), 1)
            f.store.write(f.store.record()!!.copyCustody(custody = old.custodyVersion))
            val oldLease = f.store.captureOwned(old).first
            f.store.suspendPresentation(old)
            assertFalse(f.store.current(oldLease))
            val recaptured = f.store.captureOwned(old).first
            assertTrue(f.store.current(recaptured)); assertFalse(f.store.current(oldLease))
            val next = actor(f, old.laneId, 2)
            val nextLease = f.store.captureOwned(next).first
            f.store.suspendPresentation(old)
            assertTrue(f.store.current(nextLease))
            val successor = actor(f, old.laneId, 3, incarnation = "inc-b")
            // Replacement owner is admitted externally; install its committed binding independently.
            f.store.write(f.store.record()!!.copyCustody(custody = successor.custodyVersion))
            val successorLease = f.store.captureOwned(successor.copyGeneration(2)).first
            assertFalse(f.store.retireOwned(retirement(old, AuthorityInvalidation.DISCONNECTED), true))
            assertTrue(f.store.current(successorLease))
        }
    }

    @Test fun coordinatorDefaultAdmissionRejectsIdenticalCountersFromAnotherLane() {
        ProxyHttpsFixture().use { f ->
            val a = actor(f, LaneId.create(), 1)
            val b = actor(f, LaneId.create(), 1)
            val coordinator = ProxySignInCoordinator(f.store, f.key, { f.connection }, { b }, f.client)
            assertThrows(IllegalArgumentException::class.java) { coordinator.deviceKeyThumbprint(a) }
            assertEquals(f.key.thumbprint, coordinator.deviceKeyThumbprint(b))
        }
    }

    @Test fun ownerFreezeInvalidatesSiblingPublicationWithDifferentConnectionCounter() {
        ProxyHttpsFixture().use { f ->
            val a = actor(f, LaneId.create(), 10).copyGeneration(1)
            val b = actor(f, LaneId.create(), 999).copyGeneration(99)
            f.store.write(f.store.record()!!.copyCustody(custody = a.custodyVersion))
            val leaseA = f.store.captureOwned(a).first
            val leaseB = f.store.captureOwned(b).first
            assertTrue(f.store.current(leaseA)); assertTrue(f.store.current(leaseB))
            assertTrue(f.store.retireOwned(retirement(a, AuthorityInvalidation.ACCESS_FROZEN)))
            assertFalse(f.store.current(leaseA)); assertFalse(f.store.current(leaseB))
        }
    }

    @Test fun ordinaryNonretiringFailurePreservesOriginalSiblingLeaseAndActualDenialStillFansOut() {
        ProxyHttpsFixture().use { f ->
            val a = actor(f, LaneId.create(), 10)
            val b = actor(f, LaneId.create(), 10)
            f.store.write(f.store.record()!!.copyCustody(custody = a.custodyVersion))
            val leaseA = f.store.captureOwned(a).first
            val originalSiblingLease = f.store.captureOwned(b).first
            val before = f.store.record()!!
            val ordinary = AuthorityRetirement(AuthorityInvalidation.ACCESS_FROZEN, a.custodyOwner, false,
                a.connection, a.connectionIncarnation, a.key.connectionGeneration, a.navigationGeneration, laneId = a.laneId)
            assertFalse(ordinary.ownerWide)
            assertTrue(ordinary.affects(a)); assertTrue(ordinary.affectsCustody(a.custodyVersion))
            assertFalse(ordinary.affects(b)); assertFalse(ordinary.affectsCustody(b.custodyVersion))
            assertTrue(f.store.retireOwned(ordinary))
            assertFalse(f.store.current(leaseA)) // Preserve the existing original-lane cleanup.
            assertTrue(f.store.current(originalSiblingLease))
            assertEquals(before.revision, f.store.record()!!.revision)

            val refusal = retirement(a, AuthorityInvalidation.ACCESS_FROZEN)
            assertTrue(refusal.ownerWide)
            assertTrue(refusal.affects(b)); assertTrue(refusal.affectsCustody(b.custodyVersion))
            assertTrue(f.store.retireOwned(refusal))
            assertFalse(f.store.current(originalSiblingLease))
        }
    }

    @Test fun emptyRecordPublicationLeaseRetiresBeforeDelayedProfileImportCanCommit() {
        ProxyHttpsFixture().use { f ->
            val original = f.store.record()!!
            f.store.clear()
            val a = actor(f, LaneId.create(), 10)
            val lease = f.store.captureOwned(a).first
            assertTrue(f.store.current(lease))
            assertTrue(f.store.retireOwned(retirement(a, AuthorityInvalidation.SCOPE_CHANGED)))
            assertFalse(f.store.current(lease))
            assertFalse(f.store.commit(lease, original))
            val recaptured = f.store.captureOwned(a).first
            f.store.suspendPresentation(a)
            assertFalse(f.store.current(recaptured))
            assertFalse(f.store.commit(recaptured, original))
            assertNull(f.store.record())
        }
    }

    @Test fun browserHandoffSuspendsOnlyPresentationAndPreservesPendingCallbackTransaction() {
        ProxyHttpsFixture().use { f ->
            val a = actor(f, LaneId.create(), 10)
            val b = actor(f, LaneId.create(), 10)
            val transaction = ProxyTransaction("browser-state", "nonce", "verifier", 2000,
                a.key.pairedDeviceIdentity, a.key.connectionGeneration, "callback-process", a.custodyVersion)
            val original = f.store.record()!!.copyCustody(custody = a.custodyVersion, transaction = transaction)
            f.store.write(original)
            val leaseA = f.store.captureOwned(a).first
            val leaseB = f.store.captureOwned(b).first
            f.store.suspendPresentation(a)
            assertFalse(f.store.current(leaseA)); assertTrue(f.store.current(leaseB))
            assertEquals(original.revision, f.store.record()!!.revision)
            assertEquals("browser-state", f.store.record()!!.transaction!!.state)
            // Browser completion obtains a fresh live lease while preserving durable one-shot state.
            val resumed = f.store.captureOwned(a).first
            assertTrue(f.store.current(resumed)); assertFalse(f.store.current(leaseA))
            assertNotNull(f.store.consume("browser-state", a.key.pairedDeviceIdentity,
                a.key.connectionGeneration, "callback-process", 1000, a.custodyVersion))
            assertNull(f.store.consume("browser-state", a.key.pairedDeviceIdentity,
                a.key.connectionGeneration, "callback-process", 1000, a.custodyVersion))
        }
    }

    @Test fun unstampedLegacyBindingNeverBorrowsRetirementProcessOrIncarnationAuthority() {
        ProxyHttpsFixture().use { f ->
            // Remove the fixture's legitimate original default-lane publication. The matrix
            // exercises a durable legacy record with no surviving live-process evidence.
            f.store.suspendPresentation(f.actor)
            val original = f.store.record()!!.copyCustody(custody = null,
                binding = ProxyBindingWitness(f.issuer, "operator", f.key.thumbprint, "abcdefghijklmnop", 7),
                transaction = ProxyTransaction("legacy-state", "nonce", "verifier", Long.MAX_VALUE,
                    f.actor.key.pairedDeviceIdentity, f.actor.key.connectionGeneration, "legacy-process"))
            f.store.write(original)
            val lane = LaneId.create()
            // Neither a claimed old process nor a claimed nonnull incarnation proves the
            // missing copied record provenance. Null remains missing, never a wildcard.
            for (incarnation in listOf(null, "inc-a")) {
                for (process in listOf(null, "old-process", currentReadCustodyProcessIdentity)) {
                    for (reason in listOf(AuthorityInvalidation.ACCESS_FROZEN, AuthorityInvalidation.LEAD_CHANGED,
                        AuthorityInvalidation.DISCONNECTED, AuthorityInvalidation.PAIRING_RETIRED)) {
                        val event = AuthorityRetirement(reason, f.actor.custodyOwner, true,
                            f.connection, incarnation, f.actor.key.connectionGeneration, f.actor.navigationGeneration,
                            processIdentity = process, laneId = lane)
                        assertFalse(f.store.retireOwned(event, removeRecord = true))
                        assertEquals(original.revision, f.store.record()!!.revision)
                        assertEquals("legacy-state", f.store.record()!!.transaction!!.state)
                        assertTrue(f.store.pendingRetirements().isEmpty())
                    }
                }
            }
            f.store.suspendPresentation(actor(f, lane, f.navigation))
            assertEquals(original.revision, f.store.record()!!.revision)
            assertEquals("legacy-state", f.store.record()!!.transaction!!.state)

            // Only outside-lock admission of an original current actor permits adopting the
            // old record's owner-matching provenance. A subsequent exact owner event works.
            val admitted = actor(f, lane, f.navigation)
            val lease = f.store.captureOwned(admitted).first
            assertEquals(admitted.custodyVersion, f.store.record()!!.custody)
            assertTrue(f.store.current(lease))
            val adopted = f.store.record()!!
            // A stamped binding does not supply missing lane provenance for a legacy transaction.
            assertTrue(f.store.retireOwned(retirement(admitted, AuthorityInvalidation.SCOPE_CHANGED)))
            assertEquals(adopted.revision, f.store.record()!!.revision)
            assertEquals("legacy-state", f.store.record()!!.transaction!!.state)
            f.store.suspendPresentation(admitted)
            assertEquals(adopted.revision, f.store.record()!!.revision)
            assertEquals("legacy-state", f.store.record()!!.transaction!!.state)
            assertTrue(f.store.retireOwned(retirement(admitted, AuthorityInvalidation.DISCONNECTED), true))
            assertFalse(f.store.current(lease)); assertNull(f.store.record())
        }
    }

    private fun ScopedReadContext.copyGeneration(generation: Long) = ScopedReadContext(
        key.copy(connectionGeneration = generation), connection, navigationGeneration,
        connectionIncarnation = connectionIncarnation, laneId = laneId)
}
