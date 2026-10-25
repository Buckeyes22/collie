package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.*
import com.lateapex.collie.network.*
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Actual adopted encrypted stores recover in place, retaining a second handle's newer B write. */
@RunWith(RobolectricTestRunner::class)
class SavedServerRemovalRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val cipher = FaultCipher()
    private val admissions = mutableListOf<Pair<CollieRepository, RegistryServerConnectionStore>>()
    private val api = Proxy.newProxyInstance(CollieApi::class.java.classLoader, arrayOf(CollieApi::class.java)) { _, method, _ ->
        when (method.name) { "toString" -> "RemovalRecoveryFixture"; "hashCode" -> 1; "equals" -> false
            else -> ApiResult.Failure(ApiFailure.Network("No fixture transport")) }
    } as CollieApi
    private data class Original(val repository: CollieRepository, val actor: ScopedReadContext) {
        val route get() = requireNotNull(actor.savedServerCustodyRoute())
    }
    private fun original(subject: String): Original {
        val preferences = context.getSharedPreferences("removal-recovery-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val registry = EncryptedServerRegistryStore(context, cipher, json, OriginValidator(), preferences)
        val id = ServerId.random()
        registry.insert(SavedServer(id, "fixture", Connection(CollieOrigin("https://removal-recovery.fixture/"), "phone", "fixture-private-token")))
        val projection = RegistryServerConnectionStore(registry, id)
        val repository = CollieRepository(api, projection, OriginValidator())
        repository.selectSubject(Scope(), subject)
        admissions += repository to projection
        return Original(repository, requireNotNull(repository.readContext(Scope(), subject)))
    }
    private fun source(original: Original) = StartupMigrationSource(UUID.randomUUID().toString(), original.route.serverId,
        original.actor.custodyOwner, original.actor.connectionIncarnation, original.actor.connection,
        LegacyMigrationSourceProof("a".repeat(64), LegacyMigrationSourceProof.credentialDigest(original.actor.connection,
            original.actor.connectionIncarnation), original.actor.connectionIncarnation), Scope())
    @Before @After fun cleanup() {
        cipher.fail = false
        admissions.forEach { (repository, projection) -> repository.dispose(); projection.close() }; admissions.clear()
        listOf("launch-intents", "layout-intents", "agent-custody", "machine-rules").forEach { name ->
            listOf("", ".bak", ".new").forEach { suffix -> File(context.noBackupFilesDir, "startup-mutation-$name-v1$suffix").delete() }
        }
        listOf("collie_launch_intents", "collie_layout_intents", "agent-actions-v1", "machine_rule_attempts_v1").forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
    private fun launch(original: Original, id: String = UUID.randomUUID().toString()) = FrozenLaunchIntent(id,
        original.actor.custodyOwner.origin, original.actor.custodyOwner.mount, 1, original.actor.custodyOwner.pairedDeviceIdentity,
        1, null, null, "pane", "launch", confirmedNoPrompts = true, canonicalBody = "{}")

    @Test fun launchCryptoFailureAndLostReadbackAckRecoverSameHandleWithoutErasingNewSibling() {
        for (lostAck in listOf(false, true)) {
            cleanup()
            val a = original("a"); val b = original("b")
            val first = LaunchIntentStore(context, cipher, json)
            val rowA = launch(a)
            assertTrue(first.reserve(a.route, rowA) is ReserveIntentResult.Reserved)
            assertTrue(first.reconcileStartupMigration(source(a)) is StartupMigrationStepResult.Reconciled)
            if (lostAck) first.startupMigrationStateForTesting.afterCommitForTesting = { error("Lost exact readback ACK") }
            else cipher.fail = true
            assertThrows(IllegalStateException::class.java) { first.retireSavedServer(a.route) }
            cipher.fail = false; first.startupMigrationStateForTesting.afterCommitForTesting = {}
            val second = LaunchIntentStore(context, cipher, json)
            val rowB = launch(b)
            assertTrue(second.reserve(b.route, rowB) is ReserveIntentResult.Reserved)
            val currentB = second.get(b.route, rowB.requestId)
            first.retireSavedServer(a.route)
            assertNull(first.get(a.route, rowA.requestId))
            assertEquals(currentB, first.get(b.route, rowB.requestId))
            assertEquals(LaunchIntentState.unknown, LaunchIntentStore(context, cipher, json).get(b.route, rowB.requestId)!!.state)
        }
    }

    @Test fun layoutFailedCleanupRecoversCurrentPayloadAndPreservesSecondHandlePendingB() {
        val a = original("a"); val b = original("b")
        fun row(owner: Original, id: String) = PaneLayoutIntent(PaneLayoutIntentOwner.from(owner.actor, id, owner.route), 1, 1, id, "plan", "{}")
        val first = PaneLayoutIntentStore(context, cipher, json); val rowA = row(a, "a")
        assertEquals(PaneLayoutReservation.Reserved, first.reserve(rowA))
        assertTrue(first.reconcileStartupMigration(source(a)) is StartupMigrationStepResult.Reconciled)
        cipher.fail = true; assertFalse(first.retireSavedServer(a.route)); cipher.fail = false
        val second = PaneLayoutIntentStore(context, cipher, json); val rowB = row(b, "b")
        assertEquals(PaneLayoutReservation.Reserved, second.reserve(rowB))
        assertTrue(first.retireSavedServer(a.route))
        assertNull(first.unresolved(rowA.owner))
        assertEquals(rowB, first.unresolved(rowB.owner))
        assertEquals("unknown", PaneLayoutIntentStore(context, cipher, json).unresolved(rowB.owner)!!.state)
    }

    private fun action(original: Original, id: String) = StoredAgentAction(id, original.actor.custodyVersion,
        null, null, original.actor.key.subjectIdentity!!, "terminal", "runtime", "b".repeat(64), "c".repeat(64), "prompt", "pending", original.route)

    @Test fun agentFailedCleanupRecoversInPlaceWithoutDroppingNewSiblingActionOrUnknown() {
        val a = original("a"); val b = original("b")
        val first = AgentAutomationCustody(context, cipher, json); val rowA = action(a, "a")
        assertTrue(first.reserve(a.repository, a.actor, rowA))
        assertTrue(first.reconcileStartupMigration(source(a)) is StartupMigrationStepResult.Reconciled)
        cipher.fail = true; assertFalse(first.retireSavedServer(a.route)); cipher.fail = false
        val second = AgentAutomationCustody(context, cipher, json); val rowB = action(b, "b")
        assertTrue(second.reserve(b.repository, b.actor, rowB))
        assertTrue(first.retireSavedServer(a.route)); assertNull(first.get(rowA.id, a.route))
        assertEquals(rowB, first.get(rowB.id, b.route))
        assertEquals("unknown", AgentAutomationCustody(context, cipher, json).get(rowB.id, b.route)!!.state)
    }

    @Test fun machineFailedCleanupRecoversOriginalUnknownWhilePreservingNewPendingSibling() {
        val a = original("a"); val b = original("b")
        fun row(owner: Original, id: String) = MachineRuleAttempt(id, owner.route.ownerHash, owner.route.credentialIncarnation,
            "local", "d".repeat(64), "1")
        val seeded = EncryptedMachineRuleAttemptStore(context, cipher, json); val rowA = row(a, "1".repeat(32))
        assertEquals(MachineRuleAttemptReservation.Reserved, seeded.reserve(a.route, rowA) { it() })
        val first = EncryptedMachineRuleAttemptStore(context, cipher, json)
        assertTrue(first.reconcileStartupMigration(source(a)) is StartupMigrationStepResult.Reconciled)
        cipher.fail = true; assertFalse(first.quarantineSavedServer(a.route)); cipher.fail = false
        val second = EncryptedMachineRuleAttemptStore(context, cipher, json); val rowB = row(b, "2".repeat(32))
        assertEquals(MachineRuleAttemptReservation.Reserved, second.reserve(b.route, rowB) { it() })
        assertTrue(first.quarantineSavedServer(a.route))
        assertEquals(MachineRuleAttemptState.unknown, first.unresolved(a.route)!!.single().state)
        val cold = EncryptedMachineRuleAttemptStore(context, cipher, json)
        assertEquals(rowB.attemptId, cold.unresolved(b.route)!!.single().attemptId)
        assertEquals(MachineRuleAttemptState.unknown, cold.unresolved(b.route)!!.single().state)
    }

    @Test fun controlFalseAndThrowAfterAppliedMemoryRequireNewAckAndPreserveSecondHandleCommit() {
        for (throwAfter in listOf(false, true)) {
            val a = original("a"); val b = original("b")
            val backing = context.getSharedPreferences("removal-controls-${UUID.randomUUID()}", Context.MODE_PRIVATE)
            val preferences = AppliedMemoryFailure(backing)
            fun store() = ScopedControlReceiptStore(context, cipher, json, preferences)
            fun row(owner: Original, id: String) = ScopedControlReceipt(
                requireNotNull(ScopedControlReceiptOwner.from(owner.actor, ScopedControlReceiptStore.PANE_METADATA)),
                owner.actor.custodyVersion, id, "e".repeat(64))
            val first = store(); val rowA = row(a, "a")
            assertEquals(ScopedControlReceiptReservation.Reserved, first.reserve(a.repository, a.actor, rowA))
            preferences.failure = if (throwAfter) 2 else 1
            assertFalse(first.quarantineSavedServer(a.route))
            assertTrue(first.pending(rowA.owner) is ScopedControlReceiptRead.Available)
            val second = store(); val rowB = row(b, "b")
            assertEquals(ScopedControlReceiptReservation.Reserved, second.reserve(b.repository, b.actor, rowB))
            assertTrue(first.quarantineSavedServer(a.route))
            assertEquals("unknown", (first.pending(rowA.owner) as ScopedControlReceiptRead.Available).rows.single().state)
            assertEquals(listOf(rowB), (first.pending(rowB.owner) as ScopedControlReceiptRead.Available).rows)
            val cold = ScopedControlReceiptStore(context, cipher, json, AppliedMemoryFailure(backing))
            assertEquals("unknown", (cold.pending(rowB.owner) as ScopedControlReceiptRead.Available).rows.single().state)
        }
    }

    @Test fun staleOrdinaryLaunchHandleCannotOverwriteSecondHandlesCommittedSibling() {
        val a = original("a"); val b = original("b")
        val first = LaunchIntentStore(context, cipher, json); val rowA = launch(a)
        assertTrue(first.reserve(a.route, rowA) is ReserveIntentResult.Reserved)
        assertTrue(first.reconcileStartupMigration(source(a)) is StartupMigrationStepResult.Reconciled)
        val stale = LaunchIntentStore(context, cipher, json)
        val second = LaunchIntentStore(context, cipher, json); val rowB = launch(b)
        assertTrue(second.reserve(b.route, rowB) is ReserveIntentResult.Reserved)
        assertThrows(IllegalStateException::class.java) { stale.abandonUnknown(a.route, rowA.requestId, rowA.bodySha256) }
        val current = LaunchIntentStore(context, cipher, json)
        assertNotNull(current.get(a.route, rowA.requestId)); assertNotNull(current.get(b.route, rowB.requestId))
        stale.retireSavedServer(a.route)
        assertNotNull(stale.get(b.route, rowB.requestId)); assertNull(stale.get(a.route, rowA.requestId))
    }

    @Test fun proxyFailedRetirementAckRecoversExactSlotAndKeepsSecondHandleSiblingTransaction() {
        for (throwAfter in listOf(false, true)) {
            val a = original("proxy-a"); val b = original("proxy-b")
            val backing = context.getSharedPreferences("removal-proxy-${UUID.randomUUID()}", Context.MODE_PRIVATE)
            val preferences = AppliedMemoryFailure(backing)
            fun store() = ProxyIdentityStore(context, cipher, json, preferences)
            val profile = """{"schema":1,"issuer":"https://issuer.fixture/","clientId":"native","audience":"gateway","redirectUri":"com.lateapex.collie:/oauth2redirect","authorizationEndpoint":"https://issuer.fixture/authorize","tokenEndpoint":"https://issuer.fixture/token","jwksEndpoint":"https://issuer.fixture/jwks","gatewayOrigin":"https://removal-recovery.fixture/","algorithms":["ES256"],"jwks":[{"kty":"EC","crv":"P-256","x":"${com.lateapex.collie.auth.ProxyJose.encode(ByteArray(32) { 1 })}","y":"${com.lateapex.collie.auth.ProxyJose.encode(ByteArray(32) { 2 })}","kid":"issuer"}]}"""
            fun row(owner: Original, state: String) = ProxyRecord(origin = owner.actor.key.origin,
                connectionIdentity = owner.actor.custodyOwner.pairedDeviceIdentity, profile = profile,
                transaction = ProxyTransaction(state, "nonce", "verifier", 60_001,
                    owner.actor.custodyOwner.pairedDeviceIdentity, owner.actor.key.connectionGeneration, "process", owner.actor.custodyVersion),
                custody = owner.actor.custodyVersion)
            val first = store()
            assertTrue(first.commit(first.captureOwned(a.actor).first, row(a, "a")))
            preferences.failure = if (throwAfter) 2 else 1
            assertFalse(first.retireSavedServer(a.route))
            val second = store()
            assertTrue(second.commit(second.captureOwned(b.actor).first, row(b, "b-new")))
            assertTrue(first.retireSavedServer(a.route))
            assertNull(first.record(a.actor))
            assertEquals("b-new", first.record(b.actor)!!.transaction!!.state)
            val cold = ProxyIdentityStore(context, cipher, json, AppliedMemoryFailure(backing))
            assertNull(cold.record(a.actor)); assertEquals("b-new", cold.record(b.actor)!!.transaction!!.state)
        }
    }

    private class FaultCipher : SecretCipher {
        private val actual = AgentFixtureCipher()
        var fail = false
        override fun encrypt(plaintext: ByteArray): CipherEnvelope { check(!fail) { "Controlled encryption failure" }; return actual.encrypt(plaintext) }
        override fun decrypt(envelope: CipherEnvelope): ByteArray = actual.decrypt(envelope)
    }
    /** Applies the candidate to the delegate cache and disk, then loses the commit ACK. */
    private class AppliedMemoryFailure(private val actual: SharedPreferences) : SharedPreferences by actual {
        var failure = 0
        override fun edit(): SharedPreferences.Editor {
            val delegate = actual.edit()
            return object : SharedPreferences.Editor by delegate {
                override fun putString(key: String, value: String?): SharedPreferences.Editor { delegate.putString(key, value); return this }
                override fun remove(key: String): SharedPreferences.Editor { delegate.remove(key); return this }
                override fun commit(): Boolean {
                    val kind = failure; failure = 0
                    check(delegate.commit())
                    if (kind == 2) error("Lost commit ACK after applied memory")
                    return kind == 0
                }
            }
        }
    }
}
