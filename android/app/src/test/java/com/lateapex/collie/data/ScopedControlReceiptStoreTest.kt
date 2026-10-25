package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import android.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class ScopedControlReceiptStoreTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val cipher = AgentFixtureCipher()
    private fun preferences() = app.getSharedPreferences("control-receipt-${UUID.randomUUID()}", Context.MODE_PRIVATE)
    private fun store(preferences: android.content.SharedPreferences) = ScopedControlReceiptStore(app, cipher, preferencesOverride = preferences)
    private data class Admission(val registry: EncryptedServerRegistryStore, val projection: RegistryServerConnectionStore,
        val repository: CollieRepository, val actor: ScopedReadContext)
    private data class LegacyAdmission(val store: EncryptedConnectionStore, val repository: CollieRepository,
        val actor: ScopedReadContext, val capture: LegacyMigrationCapture)
    private val admissions = mutableListOf<Admission>()
    private val api = CollieApi::class.java.cast(Proxy.newProxyInstance(CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java)) { _, method, _ ->
        when (method.name) { "toString" -> "ReceiptAdmissionFixture"; "hashCode" -> 1; "equals" -> false
            else -> ApiResult.Failure(ApiFailure.Network("No transport in custody admission test")) }
    })
    private fun actor(id: ServerId = ServerId.random(), incarnation: String = UUID.randomUUID().toString(),
        scope: Scope = Scope(), subject: String = "pane"): ScopedReadContext {
        val registry = EncryptedServerRegistryStore(app, cipher, Json, OriginValidator(), preferences())
        registry.insert(SavedServer(id, "phone", Connection(CollieOrigin("https://receipt.fixture/mount/"), "phone", "fixture-bearer")), incarnation)
        return lane(registry, id, scope, subject)
    }
    private fun legacyActor(scope: Scope = Scope(), subject: String = "pane"): LegacyAdmission {
        val connectionStore = EncryptedConnectionStore(app, cipher, Json, OriginValidator(), preferences())
        connectionStore.save(Connection(CollieOrigin("https://receipt.fixture/mount/"), "phone", "fixture-bearer"))
        val repository = CollieRepository(api, connectionStore, OriginValidator())
        repository.selectSubject(scope, subject)
        val actor = requireNotNull(repository.readContext(scope, subject))
        return LegacyAdmission(connectionStore, repository, actor, connectionStore.captureForMigration())
    }
    private fun lane(registry: EncryptedServerRegistryStore, id: ServerId, scope: Scope = Scope(), subject: String = "pane"): ScopedReadContext {
        val projection = RegistryServerConnectionStore(registry, id)
        val repository = CollieRepository(api, projection, OriginValidator())
        repository.selectSubject(scope, subject)
        return requireNotNull(repository.readContext(scope, subject)).also { admissions += Admission(registry, projection, repository, it) }
    }
    private fun admission(actor: ScopedReadContext) = admissions.single { it.actor === actor }
    private fun record(actor: ScopedReadContext, id: String = "request_1", kind: String = ScopedControlReceiptStore.PANE_METADATA) =
        ScopedControlReceipt(requireNotNull(ScopedControlReceiptOwner.from(actor, kind)), actor.custodyVersion, id,
            ScopedControlReceiptStore.bodySha256("actual typed wire body".encodeToByteArray()))
    private fun ScopedControlReceiptStore.reserve(row: ScopedControlReceipt): ScopedControlReceiptReservation {
        val admitted = admissions.single { it.actor.custodyVersion == row.version }
        return reserve(admitted.repository, admitted.actor, row)
    }
    private fun retire(store: ScopedControlReceiptStore, actor: ScopedReadContext) {
        val admitted = admission(actor)
        admitted.repository.onReadContextRetired { assertTrue(store.retire(it, actor.savedServerCustodyRoute())) }
        admitted.repository.dispose()
        assertFalse(admitted.repository.isCurrent(actor))
    }

    @Test fun committedPendingReconstructsAsUnknownWithoutAnyActivitySavedStateAndBlocksFreshRequest() {
        val preferences = preferences(); val original = actor(); val row = record(original)
        assertEquals(ScopedControlReceiptReservation.Reserved, store(preferences).reserve(row))
        val reconstructed = store(preferences)
        val retained = (reconstructed.pending(row.owner) as ScopedControlReceiptRead.Available).rows.single()
        assertEquals("unknown", retained.state); assertEquals(row.requestId, retained.requestId)
        assertTrue(reconstructed.reserve(record(original, "new_request")) is ScopedControlReceiptReservation.Unresolved)
        assertFalse(preferences.all.toString().contains("actual typed wire body")); assertFalse(preferences.all.toString().contains("fixture-bearer"))
    }

    @Test fun sameFingerprintIncarnationRequestAndScopeRemainIsolatedByExactSavedId() {
        val a = actor(); val b = actor(incarnation = a.connectionIncarnation!!)
        val rowA = record(a); val rowB = record(b); val store = store(preferences())
        assertEquals(rowA.owner.owner, rowB.owner.owner)
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(rowA)); assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(rowB))
        retire(store, a)
        assertEquals("unknown", (store.pending(rowA.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        assertEquals(listOf(rowB), (store.pending(rowB.owner) as ScopedControlReceiptRead.Available).rows)
        assertFalse(store.acknowledgeTerminal(admission(a).repository, a, rowA))
        assertFalse(store.acknowledgeTerminal(admission(b).repository, b, rowA))
        assertTrue(store.acknowledgeTerminal(admission(b).repository, b, rowB))
    }

    @Test fun exactReceiptCasRejectsChangedBodyScopeAndSuccessorThenAllowsOriginalAcknowledgment() {
        val original = actor(); val row = record(original); val store = store(preferences()); val repo = admission(original).repository
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(row))
        assertFalse(store.acknowledgeTerminal(repo, original, row.copy(bodySha256 = "b".repeat(64))))
        assertFalse(store.acknowledgeTerminal(repo, original, row.copy(owner = row.owner.copy(session = "other"))))
        val next = actor(id = original.committedServerId!!)
        assertFalse(store.acknowledgeTerminal(admission(next).repository, next, row))
        assertFalse(store.abandonUnknown(repo, original, row)); assertTrue(store.markUnknown(row)); assertTrue(store.abandonUnknown(repo, original, row))
        assertTrue((store.pending(row.owner) as ScopedControlReceiptRead.Available).rows.isEmpty())
    }

    @Test fun failedPredispatchEncryptionRefusesReservationAndEveryLaterWrite() {
        var fail = false; val delegate = cipher
        val failing = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray): CipherEnvelope = if (fail) error("controlled encryption refusal") else delegate.encrypt(plaintext)
            override fun decrypt(envelope: CipherEnvelope): ByteArray = delegate.decrypt(envelope)
        }
        val store = ScopedControlReceiptStore(app, failing, preferencesOverride = preferences()); val row = record(actor())
        fail = true; assertEquals(ScopedControlReceiptReservation.Unavailable, store.reserve(row)); fail = false
        assertEquals(ScopedControlReceiptRead.Unavailable, store.pending(row.owner))
        assertEquals(ScopedControlReceiptReservation.Unavailable, store.reserve(row.copy(requestId = "new")))
    }

    @Test fun zeroRowRetirementRejectsLateOriginalButActualCommittedSuccessorRemainsPositive() {
        val original = actor(); val admitted = admission(original); val store = store(preferences())
        retire(store, original)
        assertEquals(ScopedControlReceiptReservation.Refused, store.reserve(record(original)))
        val current = admitted.registry.find(original.committedServerId!!)!!
        assertTrue(admitted.registry.replaceCredential(ServerConnectionWitness(current.serverId, current.credentialRevision,
            current.credentialIncarnationId, current.activeConnection), Connection(current.normalizedBaseUrl, "successor", "successor-bearer")) is RegistryMutationResult.Committed)
        val next = lane(admitted.registry, current.serverId)
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(record(next)))
    }

    @Test fun hundredsOfIndependentRetiredLanesAndProcessTuplesNeverExhaustOrDropUnknownCustody() {
        val preferences = preferences(); val original = actor(); val admitted = admission(original)
        val row = record(original); val store = store(preferences)
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(row)); retire(store, original)
        repeat(260) { index ->
            val retiring = lane(admitted.registry, original.committedServerId!!, subject = "pane_$index")
            retire(store, retiring)
            assertEquals(ScopedControlReceiptReservation.Refused, store.reserve(record(retiring, "late_$index")))
        }
        assertEquals("unknown", (store.pending(row.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        // A dead-process tuple is inert, even when paired with an actual current actor.
        val fresh = lane(admitted.registry, original.committedServerId!!, subject = "fresh-pane")
        val forged = record(fresh).copy(version = fresh.custodyVersion.copy(processIdentity = UUID.randomUUID().toString()))
        assertEquals(ScopedControlReceiptReservation.Refused, store.reserve(admission(fresh).repository, fresh, forged))
        assertTrue("Request IDs remain globally bound to their original target", store.reserve(record(fresh)) is ScopedControlReceiptReservation.Unresolved)
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(record(fresh, "fresh_request")))
        val reconstructed = store(preferences)
        assertEquals("unknown", (reconstructed.pending(row.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        assertEquals(ScopedControlReceiptReservation.Refused, reconstructed.reserve(record(original, "late_after_reconstruction")))
        val restoredFresh = lane(admitted.registry, original.committedServerId!!, subject = "restored-fresh-pane")
        assertEquals(ScopedControlReceiptReservation.Reserved, reconstructed.reserve(record(restoredFresh, "restored_fresh_request")))
    }

    @Test fun globalAgentViewBarrierRetainsOriginalPaneScopeAndMissingIncarnationCannotReserve() {
        val original = actor(scope = Scope(session = "one")); val admitted = admission(original)
        val other = lane(admitted.registry, original.committedServerId!!, Scope(session = "two"), "other-pane")
        val store = store(preferences()); val row = record(original, kind = ScopedControlReceiptStore.AGENT_VIEW)
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(row))
        assertEquals(listOf(row), (store.pending(record(other, kind = ScopedControlReceiptStore.AGENT_VIEW).owner) as ScopedControlReceiptRead.Available).rows)
        assertFalse(store.acknowledgeTerminal(admission(other).repository, other, row))
        assertNull(ScopedControlReceiptOwner.from(ScopedReadContext(original.key, original.connection, 0), ScopedControlReceiptStore.PANE_METADATA))
    }

    @Test fun unreadableEnvelopeNeverLooksLikeAnEmptyReceiptSet() {
        val preferences = preferences().apply { edit().putString("sealed", "unreadable").commit() }; val store = store(preferences); val row = record(actor())
        assertEquals(ScopedControlReceiptRead.Unavailable, store.pending(row.owner)); assertEquals(ScopedControlReceiptReservation.Unavailable, store.reserve(row))
    }

    @Test fun exactLegacyCredentialMapsAsUnknownAndDifferentCredentialStaysQuarantined() {
        val first = legacyActor(scope = Scope(session = "one")); val second = legacyActor(scope = Scope(session = "one"))
        // The actual paired identity deliberately includes credential incarnation.
        assertNotEquals(first.actor.custodyOwner, second.actor.custodyOwner)
        assertNotEquals(first.actor.connectionIncarnation, second.actor.connectionIncarnation)
        val prefs = preferences(); val store = store(prefs)
        val firstRow = record(first.actor, "original_first")
        val secondRow = record(second.actor, "original_second")
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(first.repository, first.actor, firstRow))
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(second.repository, second.actor, secondRow))
        val serverId = ServerId.random()
        val source = StartupMigrationSource(UUID.randomUUID().toString(), serverId, first.actor.custodyOwner,
            first.actor.connectionIncarnation, first.actor.connection, first.capture.proof, first.actor.requestScope)

        val result = store.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled

        assertEquals("control-receipts", result.receipt.stepId)
        assertEquals(1, result.receipt.mappedCount)
        assertEquals(1, result.receipt.quarantinedCount)
        val mappedOwner = firstRow.owner.copy(route = source.importedRoute)
        val mapped = (store.pending(mappedOwner) as ScopedControlReceiptRead.Available).rows.single()
        assertEquals(firstRow.copy(owner = mappedOwner, state = "unknown"), mapped)
        assertTrue((store.pending(secondRow.owner) as ScopedControlReceiptRead.Available).rows.single().owner.route == null)
        assertEquals("unknown", (store.pending(secondRow.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        val registry = EncryptedServerRegistryStore(app, cipher, Json, OriginValidator(), preferences())
        assertTrue(registry.insert(SavedServer(serverId, "phone", first.actor.connection), first.actor.connectionIncarnation)
            is RegistryMutationResult.Committed)
        val savedActor = lane(registry, serverId, first.actor.requestScope, first.actor.key.subjectIdentity!!)
        assertEquals(ScopedControlReceiptReservation.Unresolved(mapped),
            store.reserve(admission(savedActor).repository, savedActor, record(savedActor, "retry_must_be_blocked")))
        val reconstructed = store(prefs)
        assertEquals(mapped, (reconstructed.pending(mappedOwner) as ScopedControlReceiptRead.Available).rows.single())
    }

    @Test fun mappedTargetReadbackCanResumeBeforeLegacySourceCleanupAndRetryIsIdempotent() {
        val legacy = legacyActor(); val prefs = preferences(); val store = store(prefs)
        val original = record(legacy.actor, "interrupted_receipt")
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(legacy.repository, legacy.actor, original))
        val source = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), legacy.actor.custodyOwner,
            legacy.actor.connectionIncarnation, legacy.actor.connection, legacy.capture.proof, legacy.actor.requestScope)
        store.afterMappingReadbackForTesting = { error("simulated interruption after target read-back") }
        assertThrows(IllegalStateException::class.java) { store.reconcileLegacyExact(source) }

        val resumed = store(prefs)
        val receipt = resumed.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        val mappedOwner = original.owner.copy(route = source.importedRoute)
        val mapped = (resumed.pending(mappedOwner) as ScopedControlReceiptRead.Available).rows.single()
        assertEquals("unknown", mapped.state)
        assertEquals(receipt.receipt, (resumed.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled).receipt)
        assertEquals(mapped, (store(prefs).pending(mappedOwner) as ScopedControlReceiptRead.Available).rows.single())
        assertTrue((resumed.pending(original.owner) as ScopedControlReceiptRead.Available).rows.isEmpty())
    }

    @Test fun missingIncarnationAndChangedSourceProofStayQuarantined() {
        val legacy = legacyActor(); val prefs = preferences(); val store = store(prefs)
        val original = record(legacy.actor, "missing_incarnation_receipt")
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(legacy.repository, legacy.actor, original))
        val serverId = ServerId.random()
        val missingIncarnationProof = legacy.capture.proof.copy(
            credentialDigest = LegacyMigrationSourceProof.credentialDigest(legacy.actor.connection, null), incarnation = null,
        )
        val missingIncarnation = StartupMigrationSource(UUID.randomUUID().toString(), serverId, legacy.actor.custodyOwner,
            null, legacy.actor.connection, missingIncarnationProof, legacy.actor.requestScope)
        val result = store.reconcileLegacyExact(missingIncarnation) as StartupMigrationStepResult.Reconciled
        assertEquals(0, result.receipt.mappedCount)
        assertEquals(1, result.receipt.quarantinedCount)
        assertTrue((store.pending(original.owner) as ScopedControlReceiptRead.Available).rows.single().owner.route == null)

        val changedProof = StartupMigrationSource(missingIncarnation.migrationId, missingIncarnation.importedServerId,
            missingIncarnation.originalOwner, missingIncarnation.originalIncarnation, missingIncarnation.connection,
            missingIncarnationProof.copy(envelopeDigest = migrationDigest("changed-source")), missingIncarnation.dashboardScopeHint)
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(changedProof))
    }

    @Test fun failedTargetCommitDoesNotAdoptMutatedPreferencesMemoryAndCanRetryFromDurableSource() {
        val legacy = legacyActor(); val backing = preferences(); val fault = MemoryCommitFaultPreferences(backing)
        val store = ScopedControlReceiptStore(app, cipher, preferencesOverride = fault)
        val original = record(legacy.actor, "commit_fault_receipt")
        assertEquals(ScopedControlReceiptReservation.Reserved, store.reserve(legacy.repository, legacy.actor, original))
        val source = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), legacy.actor.custodyOwner,
            legacy.actor.connectionIncarnation, legacy.actor.connection, legacy.capture.proof, legacy.actor.requestScope)
        fault.failNextCommit = true

        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(source))
        // The test preference mutates its read cache before returning false, as Android may do.
        val sameHandleReopen = ScopedControlReceiptStore(app, cipher, preferencesOverride = fault)
        assertTrue((sameHandleReopen.pending(original.owner) as ScopedControlReceiptRead.Available).rows.single().owner.route == null)
        val processRestart = ScopedControlReceiptStore(app, cipher, preferencesOverride = MemoryCommitFaultPreferences(backing))
        assertEquals("unknown", (processRestart.pending(original.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        assertTrue(processRestart.reconcileLegacyExact(source) is StartupMigrationStepResult.Reconciled)
        val mappedOwner = original.owner.copy(route = source.importedRoute)
        assertEquals("unknown", (processRestart.pending(mappedOwner) as ScopedControlReceiptRead.Available).rows.single().state)
    }

    @Test fun nearLegacyByteLimitStagesEveryUnknownReceiptAndPreservesSavedSiblingAcrossRestart() {
        val legacy = legacyActor(); val prefs = preferences(); val originalStore = store(prefs)
        val siblingActor = actor(); val sibling = record(siblingActor, "saved_sibling")
        assertEquals(ScopedControlReceiptReservation.Reserved, originalStore.reserve(sibling))
        fun committedBytes(): ByteArray {
            val envelope = Json.parseToJsonElement(requireNotNull(prefs.getString("sealed", null))).jsonObject
            return cipher.decrypt(CipherEnvelope(Base64.decode(envelope.getValue("iv").jsonPrimitive.content, Base64.NO_WRAP),
                Base64.decode(envelope.getValue("ciphertext").jsonPrimitive.content, Base64.NO_WRAP)))
        }
        val originals = mutableListOf<ScopedControlReceipt>()
        val longScope = Scope("h".repeat(256), "s".repeat(256))
        repeat(64) { index ->
            legacy.repository.selectSubject(longScope, "pane_%03d".format(index))
            val current = requireNotNull(legacy.repository.readContext(longScope, "pane_%03d".format(index)))
            val row = record(current, "old_request_%03d".format(index))
            val candidateBytes = Json.encodeToString(ScopedControlReceipt.serializer(), row).encodeToByteArray().size
            if (committedBytes().size + candidateBytes + 2 <= 65_000) {
                assertEquals(ScopedControlReceiptReservation.Reserved, originalStore.reserve(legacy.repository, current, row))
                originals += row
            }
        }
        assertTrue(originals.size in 2..63)
        assertTrue("valid near-limit old source", committedBytes().size in 60_000..65_536)
        val source = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), legacy.actor.custodyOwner,
            legacy.actor.connectionIncarnation, legacy.actor.connection, legacy.capture.proof, longScope)
        originalStore.afterMappingReadbackForTesting = { error("controlled interruption after durable staged read-back") }
        assertThrows(IllegalStateException::class.java) { originalStore.reconcileLegacyExact(source) }
        assertTrue("expanded staging is really exercised", committedBytes().size > 65_536)
        val restored = store(prefs)
        val result = restored.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        assertEquals(originals.size, result.receipt.mappedCount)
        originals.forEach { original ->
            val rows = (restored.pending(original.owner.copy(route = source.importedRoute)) as ScopedControlReceiptRead.Available).rows
            assertEquals(original.requestId, rows.single().requestId); assertEquals("unknown", rows.single().state)
            assertTrue((restored.pending(original.owner) as ScopedControlReceiptRead.Available).rows.isEmpty())
        }
        val savedSibling = (restored.pending(sibling.owner) as ScopedControlReceiptRead.Available).rows.single()
        assertEquals(sibling.requestId, savedSibling.requestId); assertEquals(sibling.owner, savedSibling.owner)
        assertEquals(result.receipt, (store(prefs).reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled).receipt)
    }

    @Test fun authenticatedLegacyRowWithEqualOwnerButWrongOperationIncarnationStaysQuarantined() {
        val legacy = legacyActor(); val prefs = preferences(); val firstStore = store(prefs)
        val original = record(legacy.actor, "original_actual_incarnation")
        assertEquals(ScopedControlReceiptReservation.Reserved, firstStore.reserve(legacy.repository, legacy.actor, original))
        val wrongIncarnation = UUID.randomUUID().toString()
        val incompatible = original.copy(owner = original.owner.copy(incarnation = wrongIncarnation),
            version = original.version.copy(connectionIncarnation = wrongIncarnation), requestId = "quarantined_wrong_incarnation")
        assertEquals(original.owner.owner, incompatible.owner.owner)
        assertEquals(ScopedControlReceiptReservation.Refused, firstStore.reserve(legacy.repository, legacy.actor, incompatible))
        // Model an existing authenticated legacy file, not a live reservation or actor. The
        // migration must independently verify its operation incarnation despite equal owner.
        val envelope = Json.parseToJsonElement(requireNotNull(prefs.getString("sealed", null))).jsonObject
        val clear = cipher.decrypt(CipherEnvelope(Base64.decode(envelope.getValue("iv").jsonPrimitive.content, Base64.NO_WRAP),
            Base64.decode(envelope.getValue("ciphertext").jsonPrimitive.content, Base64.NO_WRAP)))
        val journal = Json.parseToJsonElement(clear.decodeToString()).jsonObject
        val rowList = listOf(original, incompatible).map { Json.encodeToJsonElement(ScopedControlReceipt.serializer(), it) }
        val rewritten = cipher.encrypt(JsonObject(journal + ("rows" to JsonArray(rowList))).toString().encodeToByteArray())
        val sealed = JsonObject(envelope + mapOf("iv" to JsonPrimitive(Base64.encodeToString(rewritten.iv, Base64.NO_WRAP)),
            "ciphertext" to JsonPrimitive(Base64.encodeToString(rewritten.ciphertext, Base64.NO_WRAP))))
        assertTrue(prefs.edit().putString("sealed", sealed.toString()).commit())
        // A distinct handle represents cold-process loading, outside the previous instance's
        // successful-commit memory witness; the same real encrypted backing is read.
        val coldHandle = object : android.content.SharedPreferences by prefs {}
        val restored = store(coldHandle)
        val source = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), legacy.actor.custodyOwner,
            legacy.actor.connectionIncarnation, legacy.actor.connection, legacy.capture.proof, legacy.actor.requestScope)
        val result = restored.reconcileLegacyExact(source) as StartupMigrationStepResult.Reconciled
        assertEquals(1, result.receipt.mappedCount); assertEquals(1, result.receipt.quarantinedCount)
        assertEquals(original.requestId, (restored.pending(original.owner.copy(route = source.importedRoute)) as ScopedControlReceiptRead.Available).rows.single().requestId)
        val held = (restored.pending(incompatible.owner) as ScopedControlReceiptRead.Available).rows.single()
        assertNull(held.owner.route); assertEquals(wrongIncarnation, held.owner.incarnation); assertEquals("unknown", held.state)
    }

    private class MemoryCommitFaultPreferences(private val delegate: android.content.SharedPreferences) :
        android.content.SharedPreferences by delegate {
        private val memory = linkedMapOf<String, Any?>()
        @Volatile var failNextCommit = false
        override fun getString(key: String, defValue: String?): String? =
            if (memory.containsKey(key)) memory[key] as String? ?: defValue else delegate.getString(key, defValue)
        override fun edit(): android.content.SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : android.content.SharedPreferences.Editor by editor {
                override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor {
                    memory[key] = value
                    editor.putString(key, value)
                    return this
                }
                override fun commit(): Boolean {
                    if (failNextCommit) { failNextCommit = false; return false }
                    val committed = editor.commit()
                    if (committed) memory.clear()
                    return committed
                }
            }
        }
    }
}
