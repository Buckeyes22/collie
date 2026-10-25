package com.lateapex.collie.data

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.domain.SavedServer
import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Real encrypted files, independent reconstruction, and exact original-owner fixture records. */
@RunWith(RobolectricTestRunner::class)
class StartupMutationMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val cipher = object : SecretCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, key); CipherEnvelope(iv, doFinal(plaintext))
        }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv)); doFinal(envelope.ciphertext)
        }
    }
    private val incarnation = "00000000-0000-4000-8000-000000000001"
    private val connection = Connection(CollieOrigin("https://startup-mutation.fixture/"), "fixture", "fixture-private-token")
    private val owner = ScopedCustodyOwner(connection.origin.value, connection.origin.value, "a".repeat(64))
    private val scope = Scope("host", "session")
    private fun source(inc: String? = incarnation) = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), owner,
        inc, connection, LegacyMigrationSourceProof("b".repeat(64), LegacyMigrationSourceProof.credentialDigest(connection, inc), inc), scope)
    private val steps = listOf("launch-intents", "layout-intents", "machine-rules", "agent-custody", "durable-chat", "fixture")
    private val preferences = listOf("collie_launch_intents", "collie_layout_intents", "machine_rule_attempts_v1", "agent-actions-v1")
    @Before @After fun cleanup() {
        steps.forEach { name -> listOf("", ".bak", ".new").forEach { File(context.noBackupFilesDir, "startup-mutation-$name-v1$it").delete() } }
        preferences.forEach { context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
        File(context.noBackupFilesDir, "durable-intents-v1").deleteRecursively()
        File(context.noBackupFilesDir, "durable-intents-adopted-v1").deleteRecursively()
    }
    private fun launch(identity: String = owner.pairedDeviceIdentity, request: String = UUID.randomUUID().toString()) = FrozenLaunchIntent(
        request, owner.origin, owner.mount, 19L, identity, 23L, scope.host, scope.session, "pane", "launch",
        confirmedNoPrompts = true, canonicalBody = "{\"command\":\"opaque-fixture\"}", receiptMode = LaunchIntentReceiptMode.legacyInitialOnly)

    @Test fun launchMapsExactOwnerPreservesEveryOperationFieldAndRestoresFromAdoptedFile() {
        val migrationSource = source(); val route = migrationSource.importedRoute!!
        val store = LaunchIntentStore(context, cipher, json); val original = launch(); val other = launch("c".repeat(64))
        assertTrue(store.reserve(original) is ReserveIntentResult.Reserved)
        assertTrue(store.reserve(other) is ReserveIntentResult.Reserved)
        val restored = LaunchIntentStore(context, cipher, json)
        val receipt = (restored.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount); assertEquals(1, receipt.quarantinedCount)
        val mapped = restored.get(route, original.requestId)!!
        assertEquals(original, mapped.intent.copy(savedServerRoute = null, startupRouting = null))
        assertNull(mapped.intent.credentialIncarnation); assertEquals(LaunchIntentState.unknown, mapped.state)
        assertTrue(restored.reserve(launch(request = UUID.randomUUID().toString())) is ReserveIntentResult.Unresolved)
        // Stale preferences cannot resurrect untagged custody once the durable marker exists.
        val next = LaunchIntentStore(context, cipher, json)
        assertEquals(mapped, next.get(route, original.requestId)); assertNull(next.get(original.requestId))
        assertEquals(receipt, (next.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt)
        assertEquals(StartupMigrationStepResult.Unavailable, next.reconcileStartupMigration(source()))
    }

    @Test fun launchMissingHistoricalIncarnationGetsOnlyInertRoutingProof() {
        val migrationSource = source(null); val store = LaunchIntentStore(context, cipher, json); val original = launch()
        store.reserve(original)
        val receipt = (store.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount)
        val mapped = LaunchIntentStore(context, cipher, json).get(original.requestId)!!.intent
        assertNull(mapped.credentialIncarnation); assertNull(mapped.savedServerRoute)
        assertEquals(migrationSource.importedServerId!!.value, mapped.startupRouting!!.serverId)
        assertNull(mapped.startupRouting.historicalCredentialIncarnation)
        assertTrue(LaunchIntentStore(context, cipher, json).reserve(launch()) is ReserveIntentResult.Unresolved)
    }

    @Test fun launchKnownResolutionPersistsToAdoptedAuthorityWithoutRevivingOriginalPreferenceRow() {
        val migrationSource = source(); val store = LaunchIntentStore(context, cipher, json); val original = launch()
        store.reserve(original); store.reconcileStartupMigration(migrationSource)
        assertNotNull(store.transition(migrationSource.importedRoute!!, original.requestId, original.bodySha256, LaunchIntentState.succeeded))
        assertEquals(LaunchIntentState.succeeded, LaunchIntentStore(context, cipher, json).get(migrationSource.importedRoute!!, original.requestId)!!.state)
    }

    @Test fun layoutMapsExactOwnerAndKeepsAbsentRouteAndNewRouteReservationsBehindUnknown() {
        val migrationSource = source(); val route = migrationSource.importedRoute!!
        val originalOwner = PaneLayoutIntentOwner(owner.origin, owner.pairedDeviceIdentity, scope.host, scope.session, null, "pane")
        val original = PaneLayoutIntent(originalOwner, 19, 23, "request", "plan", "{}")
        val store = PaneLayoutIntentStore(context, cipher, json)
        assertEquals(PaneLayoutReservation.Reserved, store.reserve(original))
        val restored = PaneLayoutIntentStore(context, cipher, json)
        val receipt = (restored.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount)
        val mappedOwner = originalOwner.copy(savedServerRoute = route, startupRouting = StartupMutationRouting.from(migrationSource))
        val mapped = PaneLayoutIntentStore(context, cipher, json).unresolved(mappedOwner)!!
        assertEquals(original.copy(state = "unknown"), mapped.copy(owner = originalOwner))
        assertNull(mapped.owner.credentialIncarnation)
        assertEquals(PaneLayoutReservation.UnresolvedIntent, restored.reserve(original.copy(requestId = "new-legacy")))
        assertEquals(PaneLayoutReservation.UnresolvedIntent, restored.reserve(original.copy(owner = originalOwner.copy(savedServerRoute = route,
            credentialIncarnation = incarnation), requestId = "new-route")))
    }

    @Test fun machineRulesMapOnlyActualExactExistingIncarnationAndPreserveUnknownBarrier() {
        val migrationSource = source(); val route = migrationSource.importedRoute!!
        val store = EncryptedMachineRuleAttemptStore(context, cipher, json)
        val original = MachineRuleAttempt("1".repeat(32), owner.storageIdentity, incarnation, "local", "d".repeat(64), "3")
        val other = original.copy(attemptId = "2".repeat(32), connectionIncarnation = "00000000-0000-4000-8000-000000000002")
        assertEquals(MachineRuleAttemptReservation.Reserved, store.reserve(original) { it() })
        assertEquals(MachineRuleAttemptReservation.Reserved, store.reserve(other) { it() })
        val restored = EncryptedMachineRuleAttemptStore(context, cipher, json)
        val receipt = (restored.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount); assertEquals(1, receipt.quarantinedCount)
        val mapped = original.copy(savedServerRoute = route, state = MachineRuleAttemptState.unknown)
        assertEquals(listOf(mapped), EncryptedMachineRuleAttemptStore(context, cipher, json).unresolved(route))
        assertEquals(MachineRuleAttemptReservation.Unresolved, restored.reserve(original.copy(attemptId = "3".repeat(32))) { it() })
        assertEquals(MachineRuleAttemptReservation.Unresolved, restored.reserve(route, original.copy(attemptId = "4".repeat(32))) { it() })
    }

    @Test fun agentCustodyMapsOnlyExactOwnerAndActualIncarnationWithoutRewritingCaptureFences() {
        val migrationSource = source(); val route = migrationSource.importedRoute!!
        val version = ScopedCustodyVersion(owner, incarnation, 19, 23, "original-process")
        val original = StoredAgentAction("action", version, scope.host, scope.session, "pane", "terminal", "runtime",
            "d".repeat(64), "e".repeat(64), "prompt", "pending")
        val ownerless = original.copy(id = "ownerless", owner = version.copy(connectionIncarnation = null))
        val clear = buildJsonObject {
            put("schema", 1); put("rows", JsonArray(listOf(original, ownerless).map { json.encodeToJsonElement(StoredAgentAction.serializer(), it) }))
            put("retired", JsonArray(emptyList()))
        }.toString()
        val sealed = cipher.encrypt(clear.encodeToByteArray())
        val envelope = buildJsonObject { put("schema", 1); put("iv", Base64.encodeToString(sealed.iv, Base64.NO_WRAP)); put("ciphertext", Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP)) }
        context.getSharedPreferences("agent-actions-v1", Context.MODE_PRIVATE).edit().putString("sealed", envelope.toString()).commit()
        val store = AgentAutomationCustody(context, cipher, json)
        val receipt = (store.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount); assertEquals(1, receipt.quarantinedCount)
        val restarted = AgentAutomationCustody(context, cipher, json)
        assertEquals(original.copy(savedServerRoute = route, state = "unknown"), restarted.get("action", route))
        assertEquals(ownerless.copy(state = "unknown"), restarted.get("ownerless"))
    }

    private fun chatBody(id: String) = "{\"requestId\":\"$id\",\"turnId\":\"turn\",\"text\":\"private fixture\"}"
    @Test fun chatAuthenticatedOwnerFilenameProofMapsExactCredentialAndPreservesOriginalBarrierAndBody() {
        val migrationSource = source(); val route = migrationSource.importedRoute!!; val id = UUID.randomUUID().toString()
        val journal = DurableIntentJournal(context, cipher)
        val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        val wrong = DurableIntentOwner.from(Connection(connection.origin, connection.label, "other-fixture"), PaneAddress(scope, "other"))
        assertTrue(journal.reserve(exact, "send", id, chatBody(id)))
        assertTrue(journal.reserve(wrong, "send", id, chatBody(id)))
        val receipt = (journal.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount); assertEquals(1, receipt.quarantinedCount)
        val restarted = DurableIntentJournal(context, cipher)
        val mapped = (restarted.read(route, exact) as DurableIntentJournal.Lookup.Pending).record
        assertEquals(chatBody(id), mapped.requestJson); assertEquals(exact, mapped.owner)
        assertTrue(restarted.read(exact) is DurableIntentJournal.Lookup.Pending)
        assertFalse(restarted.reserve(route, exact, "send", UUID.randomUUID().toString(), chatBody(UUID.randomUUID().toString())))
        assertTrue(restarted.clear(route, exact, id)); assertEquals(DurableIntentJournal.Lookup.Empty, restarted.read(exact))
        assertTrue(restarted.read(wrong) is DurableIntentJournal.Lookup.Pending)
        val nextId = UUID.randomUUID().toString()
        assertTrue(restarted.reserve(route, exact, "send", nextId, chatBody(nextId)))
        assertEquals(nextId, (DurableIntentJournal(context, cipher).read(route, exact) as DurableIntentJournal.Lookup.Pending).record.requestId)
        val repeatId = UUID.randomUUID().toString()
        assertFalse(restarted.reserve(route, exact, "send", repeatId, chatBody(repeatId)))
        assertTrue(restarted.clear(route, exact, nextId))
        assertEquals(DurableIntentJournal.Lookup.Empty, DurableIntentJournal(context, cipher).read(route, exact))
    }

    @Test fun chatValidPlaintextAtWrongDigestFilenameIsQuarantinedWithoutOwnerAdoption() {
        val migrationSource = source(); val journal = DurableIntentJournal(context, cipher); val id = UUID.randomUUID().toString()
        val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        journal.reserve(exact, "send", id, chatBody(id))
        val directory = File(context.noBackupFilesDir, "durable-intents-v1")
        assertTrue(directory.listFiles()!!.single().renameTo(File(directory, "f".repeat(64))))
        val receipt = (journal.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(0, receipt.mappedCount); assertEquals(1, receipt.quarantinedCount)
        assertTrue(File(directory, "f".repeat(64)).exists())
    }

    @Test fun atomicMigrationInterruptionBeforeCommitLeavesLegacyAndAfterReadbackRestartRestoresExactReceipt() {
        val migrationSource = source(); val state = StartupMutationState(context, "fixture", cipher)
        state.beforeCommitForTesting = { error("fixture before durable commit") }
        assertThrows(IllegalStateException::class.java) {
            state.reconcile(migrationSource, 1, 1) { state.write(mapOf("sealed" to "original target")) { false } }
        }
        assertNull(StartupMutationState(context, "fixture", cipher).existing(migrationSource))
        state.beforeCommitForTesting = {}; state.afterCommitForTesting = { error("fixture after readback before coordinator receipt") }
        assertThrows(IllegalStateException::class.java) {
            state.reconcile(migrationSource, 1, 1) { state.write(mapOf("sealed" to "original target")) { false } }
        }
        val restarted = StartupMutationState(context, "fixture", cipher)
        val receipt = restarted.existing(migrationSource)!!
        assertEquals("original target", restarted.read("sealed") { "stale legacy" })
        assertNull(restarted.read("absent") { "must not fallback" })
        assertEquals(receipt, restarted.reconcile(migrationSource, 9, 9) { error("must not rerun mapping") })
        assertThrows(IllegalStateException::class.java) { restarted.existing(source()) }
    }

    @Test fun launchLostAcknowledgementAfterReadbackFreezesMemoryAndRestoresCommittedMappedTarget() {
        val migrationSource = source(); val store = LaunchIntentStore(context, cipher, json); val original = launch()
        store.reserve(original)
        store.startupMigrationStateForTesting.afterCommitForTesting = { error("lost target commit acknowledgement") }
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileStartupMigration(migrationSource))
        assertThrows(IllegalStateException::class.java) { store.reserve(launch()) }
        val restarted = LaunchIntentStore(context, cipher, json)
        val receipt = (restarted.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount)
        assertEquals(LaunchIntentState.unknown, restarted.get(migrationSource.importedRoute!!, original.requestId)!!.state)
        assertNull(restarted.get(original.requestId))
    }

    @Test fun layoutFailureBeforeTargetCommitFreezesMemoryAndRestartRetainsOriginalUnknownThenMapsOnce() {
        val migrationSource = source(); val originalOwner = PaneLayoutIntentOwner(owner.origin, owner.pairedDeviceIdentity, scope.host, scope.session, null, "pane")
        val original = PaneLayoutIntent(originalOwner, 19, 23, "request", "plan", "{}")
        val store = PaneLayoutIntentStore(context, cipher, json); assertEquals(PaneLayoutReservation.Reserved, store.reserve(original))
        store.startupMigrationStateForTesting.beforeCommitForTesting = { error("target write unavailable") }
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileStartupMigration(migrationSource))
        assertEquals(PaneLayoutReservation.Unavailable, store.reserve(original.copy(requestId = "must-freeze")))
        val restarted = PaneLayoutIntentStore(context, cipher, json)
        assertEquals("unknown", restarted.unresolved(originalOwner)!!.state)
        val receipt = (restarted.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(1, receipt.mappedCount)
        val currentOwner = originalOwner.copy(savedServerRoute = migrationSource.importedRoute, credentialIncarnation = incarnation)
        assertEquals("request", restarted.unresolved(currentOwner)!!.requestId)
        assertNull(restarted.unresolved(currentOwner)!!.owner.credentialIncarnation)
        assertTrue(restarted.resolve(currentOwner, "request"))
        assertNull(PaneLayoutIntentStore(context, cipher, json).unresolved(currentOwner))
    }

    @Test fun migratedFileCorruptionNeverFallsBackToLegacyPreferencesOrCreatesAnEmptySlot() {
        val migrationSource = source(); val store = LaunchIntentStore(context, cipher, json); val original = launch()
        store.reserve(original); store.reconcileStartupMigration(migrationSource)
        File(context.noBackupFilesDir, "startup-mutation-launch-intents-v1").writeBytes(byteArrayOf(1, 2, 3))
        val restarted = LaunchIntentStore(context, cipher, json)
        assertThrows(IllegalStateException::class.java) { restarted.reserve(launch()) }
        assertEquals(StartupMigrationStepResult.Unavailable, restarted.reconcileStartupMigration(migrationSource))
    }
    @Test fun chatAggregateBeyondTwoMiBAdoptsIndependentBoundedBodiesWithoutDuplicatingRequestInIndex() {
        val migrationSource = source(); val journal = DurableIntentJournal(context, cipher)
        val ids = (0 until 70).map { UUID.randomUUID().toString() }
        val owners = ids.indices.map { DurableIntentOwner.from(connection, PaneAddress(scope, "pane-$it")) }
        val largeText = "x".repeat(32768)
        ids.forEachIndexed { index, id ->
            val body = buildJsonObject { put("requestId", id); put("turnId", "turn"); put("text", largeText) }.toString()
            assertTrue(journal.reserve(owners[index], "send", id, body))
        }
        assertTrue(File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.sumOf { it.length() } > 2L * 1024 * 1024)
        val receipt = (journal.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt
        assertEquals(70, receipt.mappedCount)
        val adopted = File(context.noBackupFilesDir, "durable-intents-adopted-v1").listFiles()!!
        assertEquals(70, adopted.size)
        assertTrue(adopted.all { it.length() <= 128L * 1024 })
        val indexFile = File(context.noBackupFilesDir, "startup-mutation-durable-chat-v1")
        val bytes = indexFile.readBytes()
        val indexText = cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size))).decodeToString()
        assertFalse(indexText.contains(largeText)); assertFalse(indexText.contains("requestJson")); assertTrue(indexFile.length() < 256 * 1024)
        val restarted = DurableIntentJournal(context, cipher)
        ids.forEachIndexed { index, id -> assertEquals(id, (restarted.read(migrationSource.importedRoute!!, owners[index]) as DurableIntentJournal.Lookup.Pending).record.requestId) }
    }

    @Test fun chatAdoptedUnknownSurvivesDeletedOrCorruptOriginalSourceAcrossRestart() {
        val migrationSource = source(); val journal = DurableIntentJournal(context, cipher); val id = UUID.randomUUID().toString()
        val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        assertTrue(journal.reserve(exact, "send", id, chatBody(id)))
        val original = File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.single()
        journal.reconcileStartupMigration(migrationSource)
        original.delete()
        var restarted = DurableIntentJournal(context, cipher)
        assertEquals(id, (restarted.read(migrationSource.importedRoute!!, exact) as DurableIntentJournal.Lookup.Pending).record.requestId)
        val next = UUID.randomUUID().toString()
        assertFalse(restarted.reserve(migrationSource.importedRoute!!, exact, "send", next, chatBody(next)))
        original.writeBytes(byteArrayOf(1, 2, 3))
        restarted = DurableIntentJournal(context, cipher)
        assertEquals(id, (restarted.read(migrationSource.importedRoute!!, exact) as DurableIntentJournal.Lookup.Pending).record.requestId)
        assertTrue(restarted.clear(migrationSource.importedRoute!!, exact, id))
        assertTrue(original.exists()) // Changed source evidence is never mistaken for the adopted original.
    }

    @Test fun chatClearResolutionSurvivesInterruptionAndRedactsEveryAdoptedBodyWhileSiblingRemains() {
        val migrationSource = source(); val journal = DurableIntentJournal(context, cipher)
        val first = DurableIntentOwner.from(connection, PaneAddress(scope, "pane-A"))
        val second = DurableIntentOwner.from(connection, PaneAddress(scope, "pane-B"))
        val firstId = UUID.randomUUID().toString(); val secondId = UUID.randomUUID().toString()
        fun privateBody(id: String, marker: String) = buildJsonObject { put("requestId", id); put("turnId", "turn"); put("text", marker) }.toString()
        journal.reserve(first, "send", firstId, privateBody(firstId, "private-body-A"))
        journal.reserve(second, "send", secondId, privateBody(secondId, "private-body-B"))
        journal.reconcileStartupMigration(migrationSource)
        journal.afterResolutionCommitForTesting = { error("interrupted after exact resolution marker") }
        assertFalse(journal.clear(migrationSource.importedRoute!!, first, firstId))
        val restarted = DurableIntentJournal(context, cipher)
        assertEquals(DurableIntentJournal.Lookup.Empty, restarted.read(migrationSource.importedRoute!!, first))
        assertEquals(secondId, (restarted.read(migrationSource.importedRoute!!, second) as DurableIntentJournal.Lookup.Pending).record.requestId)
        assertFalse(decryptedPrivateCopies().any { it.contains("private-body-A") })
        assertTrue(decryptedPrivateCopies().any { it.contains("private-body-B") })
        assertTrue(restarted.retire(migrationSource.importedRoute!!))
        assertFalse(decryptedPrivateCopies().any { it.contains("private-body-B") })
    }

    @Test fun chatCopyBeforeIndexInterruptionRetriesWithoutDuplicateQuotaOrLostOwnerEvidence() {
        val migrationSource = source(); val journal = DurableIntentJournal(context, cipher); val id = UUID.randomUUID().toString()
        val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        journal.reserve(exact, "send", id, chatBody(id))
        journal.afterAdoptedCopyForTesting = { error("copy committed before compact index") }
        assertEquals(StartupMigrationStepResult.Unavailable, journal.reconcileStartupMigration(migrationSource))
        val restarted = DurableIntentJournal(context, cipher)
        assertEquals(1, (restarted.reconcileStartupMigration(migrationSource) as StartupMigrationStepResult.Reconciled).receipt.mappedCount)
        assertEquals(id, (restarted.read(migrationSource.importedRoute!!, exact) as DurableIntentJournal.Lookup.Pending).record.requestId)
    }

    @Test fun launchAndLayoutMappedSourceBodiesAreRemovedAfterAdoptedReadbackAndExplicitClearPreservesQuarantine() {
        val migrationSource = source(); val original = launch().copy(canonicalBody = "{\"private\":\"mapped-launch-secret\"}", bodySha256 = LaunchIntentStore.sha256("{\"private\":\"mapped-launch-secret\"}"))
        val other = launch("c".repeat(64)).copy(canonicalBody = "{\"private\":\"quarantine-launch-secret\"}", bodySha256 = LaunchIntentStore.sha256("{\"private\":\"quarantine-launch-secret\"}"))
        val launches = LaunchIntentStore(context, cipher, Json)
        launches.reserve(original); launches.reserve(other); launches.reconcileStartupMigration(migrationSource)
        assertTrue(launches.abandonUnknown(migrationSource.importedRoute!!, original.requestId, original.bodySha256))
        val layoutOwner = PaneLayoutIntentOwner(owner.origin, owner.pairedDeviceIdentity, scope.host, scope.session, null, "pane")
        val layout = PaneLayoutIntent(layoutOwner, 1, 2, "request", "plan", "{\"private\":\"mapped-layout-secret\"}")
        val layouts = PaneLayoutIntentStore(context, cipher, Json)
        layouts.reserve(layout); layouts.reconcileStartupMigration(migrationSource)
        val mappedOwner = layoutOwner.copy(savedServerRoute = migrationSource.importedRoute, credentialIncarnation = incarnation)
        assertTrue(layouts.resolve(mappedOwner, "request"))
        assertFalse(decryptedPrivateCopies().any { it.contains("mapped-launch-secret") || it.contains("mapped-layout-secret") })
        assertTrue(decryptedPrivateCopies().any { it.contains("quarantine-launch-secret") })
    }

    private fun decryptedPrivateCopies(): List<String> {
        val result = mutableListOf<String>()
        fun envelope(text: String) {
            val item = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            val iv = item["iv"]?.jsonPrimitive?.content ?: return
            val body = item["ciphertext"]?.jsonPrimitive?.content ?: return
            val clear = cipher.decrypt(CipherEnvelope(Base64.decode(iv, Base64.NO_WRAP), Base64.decode(body, Base64.NO_WRAP))).decodeToString()
            result += clear
        }
        preferences.forEach { name -> context.getSharedPreferences(name, Context.MODE_PRIVATE).all.values.filterIsInstance<String>().forEach(::envelope) }
        context.noBackupFilesDir.walkTopDown().filter { it.isFile && (it.name.startsWith("startup-mutation-") || it.parentFile.name in setOf("durable-intents-v1", "durable-intents-adopted-v1")) }.forEach { file ->
            val bytes = file.readBytes()
            if (bytes.size >= 29) {
                val clear = runCatching { cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size))).decodeToString() }.getOrNull()
                if (clear != null) {
                    result += clear
                    runCatching { json.parseToJsonElement(clear).jsonObject["values"]?.jsonObject?.values?.forEach { envelope(it.jsonPrimitive.content) } }
                }
            }
        }
        return result
    }

    @Test fun actualImportedSavedRepositoryListsUnknownAndDeliberateRetryResolvesExactOriginalRoutedRecord() = kotlinx.coroutines.runBlocking {
        var posts = 0; var sent: String? = null
        val fallback = com.lateapex.collie.network.CollieApi::class.java.cast(java.lang.reflect.Proxy.newProxyInstance(
            com.lateapex.collie.network.CollieApi::class.java.classLoader, arrayOf(com.lateapex.collie.network.CollieApi::class.java),
        ) { _, method, _ -> error("Unexpected fixture transport: ${method.name}") })
        val api = object : com.lateapex.collie.network.CollieApi by fallback {
            override suspend fun snapshot(connection: Connection, scope: Scope) = com.lateapex.collie.network.ApiResult.Success(
                com.lateapex.collie.network.SnapshotResponse("fixture", device = com.lateapex.collie.network.DeviceAuthorization(true, "fixture", true),
                    agents = emptyList(), shellPanes = emptyList(), workspaces = emptyList(), tabs = emptyList(), ts = 1), 200)
            override suspend fun config(connection: Connection, scope: Scope) = com.lateapex.collie.network.ApiResult.Success(
                com.lateapex.collie.network.BridgeConfigResponse(receiptContextBound = true), 200)
            override suspend fun startLaunchFrozen(connection: Connection, scope: Scope, canonicalBody: String): com.lateapex.collie.network.ApiResult<com.lateapex.collie.network.CreateResponse> {
                posts++; sent = canonicalBody
                return com.lateapex.collie.network.ApiResult.Success(com.lateapex.collie.network.CreateResponse(ok = true), 200)
            }
        }
        fun preferences() = context.getSharedPreferences("startup-repository-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val legacy = EncryptedConnectionStore(context, cipher, Json, com.lateapex.collie.network.OriginValidator(), preferences())
        legacy.save(connection)
        val legacyRepository = CollieRepository(api, legacy, com.lateapex.collie.network.OriginValidator())
        legacyRepository.selectSubject(scope, null)
        val originalActor = legacyRepository.readContext(scope)!!
        val capture = legacy.captureForMigration(); val savedId = ServerId.random()
        val migrationSource = StartupMigrationSource(UUID.randomUUID().toString(), savedId, originalActor.custodyOwner,
            originalActor.connectionIncarnation, connection, capture.proof, scope)
        val id = UUID.randomUUID().toString()
        val body = "{\"requestId\":\"$id\",\"command\":\"fixture-command\"}"
        val original = FrozenLaunchIntent(id, originalActor.key.origin, originalActor.key.origin, 19,
            originalActor.key.pairedDeviceIdentity, 23, scope.host, scope.session, null, "launch",
            confirmedNoPrompts = false, canonicalBody = body)
        val store = LaunchIntentStore(context, cipher, Json)
        assertTrue(store.reserve(original) is ReserveIntentResult.Reserved)
        assertTrue(store.reconcileStartupMigration(migrationSource) is StartupMigrationStepResult.Reconciled)
        val registry = EncryptedServerRegistryStore(context, cipher, Json, com.lateapex.collie.network.OriginValidator(), preferences())
        assertTrue(registry.insert(SavedServer(savedId, "fixture", connection), originalActor.connectionIncarnation) is RegistryMutationResult.Committed)
        val projection = RegistryServerConnectionStore(registry, savedId)
        val saved = CollieRepository(api, projection, com.lateapex.collie.network.OriginValidator(), launchIntentStore = store)
        try {
            saved.selectSubject(scope, null)
            val actor = saved.readContext(scope)!!
            val listed = saved.unresolvedLaunchIntents(scope, actor).single()
            assertEquals(original, listed.intent.copy(savedServerRoute = null, startupRouting = null))
            assertNull(listed.intent.credentialIncarnation); assertEquals(0, posts)
            assertTrue(saved.retryLaunchIntent(scope, id, actor) is com.lateapex.collie.network.ApiResult.Success)
            assertEquals(1, posts); assertEquals(body, sent)
            assertEquals(LaunchIntentState.succeeded, store.get(migrationSource.importedRoute!!, id)!!.state)
            assertTrue(saved.unresolvedLaunchIntents(scope, actor).isEmpty()); assertNull(store.get(id))
        } finally { saved.dispose(); projection.close(); legacyRepository.dispose() }
    }

    @Test fun mappedPreferenceCleanupFailureKeepsTargetBarrierAndRetryRemovesOnlyExactCopiedSource() {
        val migrationSource = source(); val backing = context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE)
        var fail = false
        val fault = object : android.content.SharedPreferences by backing {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = backing.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor {
                        editor.putString(key, value); return this
                    }
                    override fun commit(): Boolean {
                        if (fail) { fail = false; return false }
                        return editor.commit()
                    }
                }
            }
        }
        val store = LaunchIntentStore(context, cipher, Json, fault); val original = launch()
        store.reserve(original); fail = true
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileStartupMigration(migrationSource))
        val restarted = LaunchIntentStore(context, cipher, Json)
        assertNotNull(restarted.get(migrationSource.importedRoute!!, original.requestId))
        assertTrue(restarted.reconcileStartupMigration(migrationSource) is StartupMigrationStepResult.Reconciled)
        assertTrue(restarted.abandonUnknown(migrationSource.importedRoute!!, original.requestId, original.bodySha256))
        assertFalse(decryptedPrivateCopies().any { it.contains("opaque-fixture") })
    }

    @Test fun mappedSourceCleanupPreservesChangedSuccessorAfterLostTargetAcknowledgement() {
        val migrationSource = source(); val store = LaunchIntentStore(context, cipher, Json)
        val original = launch().let { it.copy(canonicalBody = "{\"private\":\"original-body-before-source-successor\"}",
            bodySha256 = LaunchIntentStore.sha256("{\"private\":\"original-body-before-source-successor\"}")) }
        store.reserve(original)
        store.startupMigrationStateForTesting.afterCommitForTesting = { error("target durable before source cleanup") }
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileStartupMigration(migrationSource))
        val successorBody = "{\"private\":\"changed-source-successor-body\"}"
        val successor = StoredLaunchIntent(original.copy(canonicalBody = successorBody, bodySha256 = LaunchIntentStore.sha256(successorBody)), LaunchIntentState.unknown)
        val payload = buildJsonObject { put("records", JsonArray(listOf(Json.encodeToJsonElement(StoredLaunchIntent.serializer(), successor)))) }
        val sealed = cipher.encrypt(payload.toString().encodeToByteArray())
        val envelope = buildJsonObject { put("version", 1); put("iv", Base64.encodeToString(sealed.iv, Base64.NO_WRAP)); put("ciphertext", Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP)) }
        context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE).edit().putString("encrypted_records", envelope.toString()).commit()
        val restarted = LaunchIntentStore(context, cipher, Json)
        assertTrue(restarted.reconcileStartupMigration(migrationSource) is StartupMigrationStepResult.Reconciled)
        assertTrue(restarted.abandonUnknown(migrationSource.importedRoute!!, original.requestId, original.bodySha256))
        assertNull(LaunchIntentStore(context, cipher, Json).get(original.requestId))
        assertFalse(decryptedPrivateCopies().any { it.contains("original-body-before-source-successor") })
        assertTrue(decryptedPrivateCopies().any { it.contains("changed-source-successor-body") })
    }

    @Test fun cleanupRequiresFreshDurableAcknowledgementAfterMemoryOrDelegateCommitFailureAndFailedRollback() {
        for (firstFailure in listOf("memory-false", "commit-false", "commit-throw")) {
            cleanup()
            val migrationSource = source(); val backing = context.getSharedPreferences("collie_launch_intents", Context.MODE_PRIVATE)
            val fault = CleanupAckPreferences(backing)
            val store = LaunchIntentStore(context, cipher, Json, fault); val original = launch()
            store.reserve(original)
            fault.actions.addAll(listOf(firstFailure, "refuse"))
            assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileStartupMigration(migrationSource))
            // Same cache handle appears redacted, but no fresh ACK may be inferred from equality.
            val cachedReopen = LaunchIntentStore(context, cipher, Json, fault)
            fault.actions.add("refuse")
            assertEquals(StartupMigrationStepResult.Unavailable, cachedReopen.reconcileStartupMigration(migrationSource))
            val before = fault.commits
            assertTrue(before >= 4)
            // A recreated process must also recover when disk still contains the original body.
            val recoveredHandle = CleanupAckPreferences(backing)
            val recovered = LaunchIntentStore(context, cipher, Json, recoveredHandle)
            assertTrue(recovered.reconcileStartupMigration(migrationSource) is StartupMigrationStepResult.Reconciled)
            assertTrue(recoveredHandle.commits > 0)
            assertTrue(recovered.abandonUnknown(migrationSource.importedRoute!!, original.requestId, original.bodySha256))
            assertFalse(decryptedPrivateCopies().any { it.contains("opaque-fixture") })
        }
    }

    private class CleanupAckPreferences(private val backing: android.content.SharedPreferences) : android.content.SharedPreferences by backing {
        val actions = java.util.ArrayDeque<String>()
        var commits = 0
        private val memory = linkedMapOf<String, String?>()
        override fun getString(key: String, defValue: String?): String? = if (memory.containsKey(key)) memory[key] ?: defValue else backing.getString(key, defValue)
        override fun edit(): android.content.SharedPreferences.Editor {
            val delegate = backing.edit(); val staged = linkedMapOf<String, String?>()
            return object : android.content.SharedPreferences.Editor by delegate {
                override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor { staged[key] = value; delegate.putString(key, value); return this }
                override fun remove(key: String): android.content.SharedPreferences.Editor { staged[key] = null; delegate.remove(key); return this }
                override fun commit(): Boolean {
                    commits++
                    return when (actions.pollFirst()) {
                        "memory-false" -> { memory.putAll(staged); false }
                        "commit-false" -> { check(delegate.commit()); memory.putAll(staged); false }
                        "commit-throw" -> { check(delegate.commit()); memory.putAll(staged); error("fixture lost commit acknowledgement") }
                        "refuse" -> false // failed rollback intentionally leaves the cleaned read cache
                        else -> delegate.commit().also { if (it) memory.clear() }
                    }
                }
            }
        }
    }

    @Test fun fullRecordChatClearRejectsSameIdChangedBodyForLegacyAndSavedSlots() {
        val journal = DurableIntentJournal(context, cipher); val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        val id = UUID.randomUUID().toString(); val route = source().importedRoute!!
        for (saved in listOf(false, true)) {
            val firstBody = chatBody(id)
            if (saved) assertTrue(journal.reserve(route, exact, "send", id, firstBody)) else assertTrue(journal.reserve(exact, "send", id, firstBody))
            val first = (if (saved) journal.read(route, exact) else journal.read(exact)) as DurableIntentJournal.Lookup.Pending
            if (saved) assertTrue(journal.clear(route, exact, first.record)) else assertTrue(journal.clear(exact, first.record))
            val successorBody = firstBody.replace("private fixture", "newer same-id body")
            if (saved) assertTrue(journal.reserve(route, exact, "send", id, successorBody)) else assertTrue(journal.reserve(exact, "send", id, successorBody))
            assertFalse(if (saved) journal.clear(route, exact, first.record) else journal.clear(exact, first.record))
            val successor = (if (saved) journal.read(route, exact) else journal.read(exact)) as DurableIntentJournal.Lookup.Pending
            assertEquals(successorBody, successor.record.requestJson)
            assertTrue(if (saved) journal.clear(route, exact, successor.record) else journal.clear(exact, successor.record))
        }
    }

    @Test fun unreadableWitnessRejectsChangedCorruptSuccessorForLegacyAndSavedSlots() {
        val journal = DurableIntentJournal(context, cipher); val exact = DurableIntentOwner.from(connection, PaneAddress(scope, "pane"))
        val id = UUID.randomUUID().toString(); val route = source().importedRoute!!
        for (saved in listOf(false, true)) {
            assertTrue(if (saved) journal.reserve(route, exact, "send", id, chatBody(id)) else journal.reserve(exact, "send", id, chatBody(id)))
            val file = File(context.noBackupFilesDir, "durable-intents-v1").listFiles()!!.single()
            file.writeBytes(byteArrayOf(1, 2, 3))
            val witness = (if (saved) journal.unreadableWitness(route, exact) else journal.unreadableWitness(exact))!!
            file.writeBytes(byteArrayOf(3, 2, 1))
            assertFalse(if (saved) journal.discardUnreadable(route, exact, witness) else journal.discardUnreadable(exact, witness))
            assertTrue(file.exists())
            val successor = (if (saved) journal.unreadableWitness(route, exact) else journal.unreadableWitness(exact))!!
            assertNotEquals(witness, successor)
            assertTrue(if (saved) journal.discardUnreadable(route, exact, successor) else journal.discardUnreadable(exact, successor))
        }
    }

    @Test fun onlyActuallyMappedAgentUnknownBlocksLegacyAfterRestartAndSettledRowsReleaseBarrier() {
        val fallback = com.lateapex.collie.network.CollieApi::class.java.cast(java.lang.reflect.Proxy.newProxyInstance(
            com.lateapex.collie.network.CollieApi::class.java.classLoader, arrayOf(com.lateapex.collie.network.CollieApi::class.java),
        ) { _, method, _ -> error("Unexpected agent-custody fixture transport: ${method.name}") })
        val preferences = context.getSharedPreferences("startup-agent-admission-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val legacy = EncryptedConnectionStore(context, cipher, Json, com.lateapex.collie.network.OriginValidator(), preferences)
        legacy.save(connection)
        val repository = CollieRepository(fallback, legacy, com.lateapex.collie.network.OriginValidator())
        repository.selectSubject(scope, "pane")
        val actor = repository.readContext(scope, "pane")!!
        val original = StoredAgentAction("mapped-request", actor.custodyVersion, scope.host, scope.session, "pane", "terminal", "runtime",
            "d".repeat(64), "e".repeat(64), "prompt", "pending")
        val store = AgentAutomationCustody(context, cipher, Json)
        assertTrue(store.reserve(repository, actor, original))
        val capture = legacy.captureForMigration(); val serverId = ServerId.random()
        val migrationSource = StartupMigrationSource(UUID.randomUUID().toString(), serverId, actor.custodyOwner,
            actor.connectionIncarnation, connection, capture.proof, scope)
        val mapped = AgentAutomationCustody(context, cipher, Json)
        mapped.startupMigrationStateForTesting.afterCommitForTesting = { error("mapped target and provenance committed before acknowledgement") }
        assertEquals(StartupMigrationStepResult.Unavailable, mapped.reconcileStartupMigration(migrationSource))
        val restored = AgentAutomationCustody(context, cipher, Json)
        assertTrue(restored.reconcileStartupMigration(migrationSource) is StartupMigrationStepResult.Reconciled)
        assertFalse(restored.reserve(repository, actor, original.copy(id = "legacy-repeat")))
        val registry = EncryptedServerRegistryStore(context, cipher, Json, com.lateapex.collie.network.OriginValidator(),
            context.getSharedPreferences("startup-agent-registry-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        assertTrue(registry.insert(SavedServer(serverId, "fixture", connection), actor.connectionIncarnation) is RegistryMutationResult.Committed)
        val projection = RegistryServerConnectionStore(registry, serverId)
        val saved = CollieRepository(fallback, projection, com.lateapex.collie.network.OriginValidator())
        try {
            saved.selectSubject(scope, "pane")
            val savedActor = saved.readContext(scope, "pane")!!
            val held = restored.get(original.id, migrationSource.importedRoute)!!
            assertEquals("unknown", held.state)
            assertTrue(restored.finish(saved, savedActor, held, "succeeded"))
            // Settled imported rows no longer leave a historical cross-namespace fence.
            val settled = AgentAutomationCustody(context, cipher, Json)
            assertNull(settled.startupMigrationStateForTesting.read("mapped-legacy-barriers") { null })
            val native = original.copy(id = "native-saved", owner = savedActor.custodyVersion,
                savedServerRoute = migrationSource.importedRoute)
            assertTrue(settled.reserve(saved, savedActor, native))
            assertTrue(settled.reserve(repository, actor, original.copy(id = "new-legacy")))
            assertEquals("pending", settled.get(native.id, native.savedServerRoute)!!.state)
            assertEquals("pending", settled.get("new-legacy")!!.state)
        } finally { saved.dispose(); projection.close(); repository.dispose() }
    }

}
