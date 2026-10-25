package com.lateapex.collie.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import android.util.Base64
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Standalone store contracts construct their own cipher and journals; no app startup graph.
@org.robolectric.annotation.Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class LaunchIntentStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cipher = TestCipher()

    @Before
    fun reset() {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun persistsEncryptedFrozenIdentityAndRejectsChangedBodyOrScopeForSameId() {
        val store = LaunchIntentStore(context, cipher, Json)
        val intent = intent()
        assertTrue(store.reserve(intent) is ReserveIntentResult.Reserved)

        val raw = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .getString(RECORD, null).orEmpty()
        assertFalse(raw.contains(intent.canonicalBody))
        assertFalse(raw.contains(intent.origin))

        val restored = LaunchIntentStore(context, cipher, Json)
        assertEquals(intent, restored.get(intent.requestId)?.intent)
        assertTrue(restored.reserve(intent) is ReserveIntentResult.Existing)
        assertEquals(ReserveIntentResult.Mismatch, restored.reserve(intent(canonicalBody = "{\"run\":\"other\"}")))
        assertEquals(ReserveIntentResult.Mismatch, restored.reserve(intent(host = "other-host")))
        assertEquals(ReserveIntentResult.Mismatch, restored.reserve(intent.copy(targetIdentity = "workspace-other")))
    }

    @Test
    fun savedServerLaunchRecordsPartitionSameRequestIdAndRetireOnlyTheirRoute() {
        val store = LaunchIntentStore(context, cipher, Json)
        val original = intent()
        val owner = ScopedCustodyOwner(original.origin, original.mount, original.pairedDeviceIdentity)
        val incarnation = "00000000-0000-0000-0000-000000000001"
        val routeA = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(), incarnation, owner)
        val routeB = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(), incarnation, owner)
        val bodyA = "{\"command\":\"A\"}"
        val bodyB = "{\"command\":\"B\"}"
        val exactA = original.copy(canonicalBody = bodyA, bodySha256 = LaunchIntentStore.sha256(bodyA))
        val exactB = original.copy(canonicalBody = bodyB, bodySha256 = LaunchIntentStore.sha256(bodyB))

        assertTrue(store.reserve(routeA, exactA) is ReserveIntentResult.Reserved)
        assertTrue(store.reserve(routeB, exactB) is ReserveIntentResult.Reserved)
        assertNull(store.get(original.requestId)) // Legacy APIs never adopt routed recovery.
        assertEquals(exactA, store.get(routeA, original.requestId)?.intent?.copy(credentialIncarnation = null, savedServerRoute = null))
        assertEquals(exactB, store.get(routeB, original.requestId)?.intent?.copy(credentialIncarnation = null, savedServerRoute = null))
        assertNotNull(store.transition(routeA, original.requestId, exactA.bodySha256, LaunchIntentState.unknown))
        assertEquals(LaunchIntentState.pending, store.get(routeB, original.requestId)?.state)
        assertEquals(1, store.retireSavedServer(routeA))
        assertNull(store.get(routeA, original.requestId))
        assertFalse(store.reserve(routeA, exactA) is ReserveIntentResult.Reserved)
        assertEquals(exactB, store.get(routeB, original.requestId)?.intent?.copy(credentialIncarnation = null, savedServerRoute = null))
        val restored = LaunchIntentStore(context, cipher, Json)
        assertFalse(restored.reserve(routeA, exactA) is ReserveIntentResult.Reserved)
        assertEquals(LaunchIntentState.unknown, restored.get(routeB, original.requestId)?.state)
    }

    @Test
    fun sameServerIncarnationWithDifferentOriginalOwnerKeepsIndependentLaunchRecordsAndRetirement() {
        val store = LaunchIntentStore(context, cipher, Json)
        val base = intent()
        val serverId = com.lateapex.collie.domain.ServerId.random()
        val incarnation = "00000000-0000-4000-8000-000000000001"
        val routeA = SavedServerCustodyRoute(serverId, incarnation,
            ScopedCustodyOwner(base.origin, base.mount, base.pairedDeviceIdentity))
        val otherIdentity = "other-phone-identity"
        val routeB = SavedServerCustodyRoute(serverId, incarnation,
            ScopedCustodyOwner(base.origin, base.mount, otherIdentity))
        val a = base.copy(savedServerRoute = routeA, credentialIncarnation = incarnation)
        val b = base.copy(pairedDeviceIdentity = otherIdentity, savedServerRoute = routeB, credentialIncarnation = incarnation)
        assertTrue(store.reserve(routeA, a) is ReserveIntentResult.Reserved)
        assertTrue(store.reserve(routeB, b) is ReserveIntentResult.Reserved)
        assertEquals(1, store.retireSavedServer(routeA))
        val restored = LaunchIntentStore(context, cipher, Json)
        assertNull(restored.get(routeA, a.requestId))
        assertEquals(LaunchIntentState.unknown, restored.get(routeB, b.requestId)?.state)
        assertTrue(restored.reserve(routeA, a) == ReserveIntentResult.Retired)
    }

    @Test
    fun routeTombstonesNeverEvictAndExhaustionRefusesAnotherRoute() {
        val authenticated = AuthenticatedLaunchIntentFixtureCipher()
        val store = LaunchIntentStore(context, authenticated, Json)
        val base = intent()
        val owner = ScopedCustodyOwner(base.origin, base.mount, base.pairedDeviceIdentity)
        val routes = (0 until 128).map { index ->
            SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(), "00000000-0000-4000-8000-000000000001", owner)
        }
        routes.forEach { store.retireSavedServer(it) }
        val reopened = LaunchIntentStore(context, authenticated, Json)
        val blocked = base.copy(savedServerRoute = routes.first(), credentialIncarnation = routes.first().credentialIncarnation)
        assertEquals(ReserveIntentResult.Retired, reopened.reserve(routes.first(), blocked))
        val overflow = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(), routes.first().credentialIncarnation, owner)
        assertTrue(runCatching { reopened.retireSavedServer(overflow) }.isFailure)
        assertEquals(ReserveIntentResult.Retired, LaunchIntentStore(context, authenticated, Json).reserve(routes.first(), blocked))
    }

    @Test
    fun legacyLaunchIntentBlocksRoutedScopeWithoutBeingAdopted() {
        val store = LaunchIntentStore(context, cipher, Json)
        val legacy = intent()
        val owner = ScopedCustodyOwner(legacy.origin, legacy.mount, legacy.pairedDeviceIdentity)
        val route = SavedServerCustodyRoute(com.lateapex.collie.domain.ServerId.random(),
            "00000000-0000-0000-0000-000000000001", owner)
        assertTrue(store.reserve(legacy) is ReserveIntentResult.Reserved)
        val routed = legacy.copy(requestId = "22222222-2222-4222-8222-222222222222")
        assertTrue(store.reserve(route, routed) is ReserveIntentResult.Unresolved)
        assertTrue(store.all(route).isEmpty())
        assertNull(store.get(route, legacy.requestId))
        assertEquals(legacy, store.get(legacy.requestId)?.intent)
    }

    @Test
    fun pendingIntentAfterProcessRestartBecomesUnknownAndDoesNotReplay() {
        val store = LaunchIntentStore(context, cipher, Json)
        val intent = intent()
        store.reserve(intent)

        val afterRestart = LaunchIntentStore(context, cipher, Json)
        assertEquals(LaunchIntentState.unknown, afterRestart.get(intent.requestId)?.state)
        assertNull(afterRestart.transition(intent.requestId, intent.bodySha256, LaunchIntentState.pending))
        assertNotNull(afterRestart.transition(intent.requestId, intent.bodySha256, LaunchIntentState.succeeded, "receipt-1"))
        assertEquals("receipt-1", afterRestart.get(intent.requestId)?.receiptReference)
    }

    @Test
    fun unknownIntentCannotBeResolvedByARefusedReplay() {
        val store = LaunchIntentStore(context, cipher, Json)
        val intent = intent()
        store.reserve(intent)
        assertNotNull(store.transition(intent.requestId, intent.bodySha256, LaunchIntentState.unknown))

        assertNull(store.transition(intent.requestId, intent.bodySha256, LaunchIntentState.refused))
        assertEquals(LaunchIntentState.unknown, store.get(intent.requestId)?.state)
        assertEquals(LaunchIntentState.unknown, LaunchIntentStore(context, cipher, Json).get(intent.requestId)?.state)
    }

    @Test
    fun explicitRetirementPurgesEncryptedIntentRecords() {
        val store = LaunchIntentStore(context, cipher, Json)
        val intent = intent()
        assertTrue(store.reserve(intent) is ReserveIntentResult.Reserved)

        store.clear()

        assertNull(store.get(intent.requestId))
        assertTrue(store.all().isEmpty())
        assertTrue(LaunchIntentStore(context, cipher, Json).all().isEmpty())
    }

    @Test
    fun explicitAbandonRemovesOnlyTheMatchingUnknownRequest() {
        val store = LaunchIntentStore(context, cipher, Json)
        val first = intent()
        val second = intent(requestId = "22222222-2222-4222-8222-222222222222")
        store.reserve(first)
        assertNotNull(store.transition(first.requestId, first.bodySha256, LaunchIntentState.succeeded))
        store.reserve(second)
        assertNotNull(store.transition(second.requestId, second.bodySha256, LaunchIntentState.unknown))

        assertFalse(store.abandonUnknown(first.requestId, first.bodySha256))
        assertFalse(store.abandonUnknown(second.requestId, "0".repeat(64)))
        assertTrue(store.abandonUnknown(second.requestId, second.bodySha256))

        assertEquals(LaunchIntentState.succeeded, store.get(first.requestId)?.state)
        assertNull(store.get(second.requestId))
        assertEquals(listOf(first.requestId), LaunchIntentStore(context, cipher, Json).all().map { it.intent.requestId })
    }

    @Test
    fun pendingOrUnknownIntentAtomicallyBlocksDifferentIdsOnlyForTheSameDurableAuthority() {
        val store = LaunchIntentStore(context, cipher, Json)
        val first = intent()
        val sameScope = intent(requestId = "22222222-2222-4222-8222-222222222222").copy(
            connectionGeneration = 99L,
            leadEpoch = 88L,
            operation = "worktree.createAt",
            confirmedNoPrompts = false,
        )
        val otherHost = sameScope.copy(requestId = "33333333-3333-4333-8333-333333333333", host = "another-host")

        assertTrue(store.reserve(first) is ReserveIntentResult.Reserved)
        assertTrue(store.reserve(sameScope) is ReserveIntentResult.Unresolved)
        assertTrue(store.reserve(otherHost) is ReserveIntentResult.Reserved)
        assertNotNull(store.transition(first.requestId, first.bodySha256, LaunchIntentState.unknown))

        val recovered = LaunchIntentStore(context, cipher, Json)
        assertTrue(recovered.reserve(sameScope) is ReserveIntentResult.Unresolved)
        assertTrue(recovered.reserve(first) is ReserveIntentResult.Existing)
    }

    @Test
    fun explicitPairingRetirementCanRemoveAnUnreadableEnvelope() {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        prefs.edit().putString(RECORD, "unreadable-owner-journal").commit()
        val store = LaunchIntentStore(context, cipher, Json)
        assertTrue(runCatching { store.all() }.isFailure)

        store.clear()

        assertFalse(prefs.contains(RECORD))
        assertTrue(LaunchIntentStore(context, cipher, Json).all().isEmpty())
    }

    @Test
    fun corruptedEnvelopeFailsClosedAndIsNotDeleted() {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        prefs.edit().putString(RECORD, "not-an-envelope").commit()

        val store = LaunchIntentStore(context, cipher, Json)

        assertTrue(runCatching { store.reserve(intent()) }.isFailure)
        assertEquals("not-an-envelope", prefs.getString(RECORD, null))
    }

    @Test
    fun oversizedEnvelopeAndCipherFieldsAreRejectedBeforeDecodeOrDecrypt() {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val countingCipher = CountingCipher()
        val oversizedRaw = "x".repeat(1_000_000)
        prefs.edit().putString(RECORD, oversizedRaw).commit()
        val store = LaunchIntentStore(context, countingCipher, Json)
        assertTrue(runCatching { store.all() }.isFailure)
        assertEquals(0, countingCipher.decryptCalls)
        assertEquals(oversizedRaw, prefs.getString(RECORD, null))

        prefs.edit().putString(RECORD, "{\"version\":1,\"iv\":\"${"A".repeat(100_000)}\",\"ciphertext\":\"${"A".repeat(24)}\"}").commit()
        val second = LaunchIntentStore(context, countingCipher, Json)
        assertTrue(runCatching { second.all() }.isFailure)
        assertEquals(0, countingCipher.decryptCalls)
    }

    @Test
    fun decryptedJournalSizeIsCheckedBeforeRecordParsing() {
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val cipher = OversizedClearCipher()
        prefs.edit().putString(RECORD, "{\"version\":1,\"iv\":\"${Base64.encodeToString(ByteArray(12), Base64.NO_WRAP)}\",\"ciphertext\":\"${"A".repeat(24)}\"}").commit()

        val store = LaunchIntentStore(context, cipher, Json)

        assertTrue(runCatching { store.all() }.isFailure)
        assertEquals(1, cipher.decryptCalls)
    }

    @Test
    fun mixedValidAndInvalidJournalDoesNotPersistOrExposeTheValidPrefix() {
        val valid = StoredLaunchIntent(intent(), LaunchIntentState.pending)
        val json = Json
        val serialized = json.encodeToString(StoredLaunchIntent.serializer(), valid)
        val clear = "{\"records\":[$serialized,{}]}".encodeToByteArray()
        val encrypted = cipher.encrypt(clear)
        val envelope = json.encodeToString(
            Envelope.serializer(),
            Envelope(1, Base64.encodeToString(encrypted.iv, Base64.NO_WRAP), Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP)),
        )
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        prefs.edit().putString(RECORD, envelope).commit()

        val store = LaunchIntentStore(context, cipher, Json)

        assertEquals(envelope, prefs.getString(RECORD, null))
        assertTrue(runCatching { store.all() }.isFailure)
    }

    @Test
    fun failedDurableReservationCannotBeRetriedAsAnExistingIntent() {
        val store = LaunchIntentStore(context, FailingEncryptCipher(), Json)

        assertTrue(runCatching { store.reserve(intent()) }.isFailure)
        assertTrue(runCatching { store.reserve(intent()) }.isFailure)
    }

    @Test
    fun reserveAndRestartUseTheSameAuthorityFieldValidation() {
        val store = LaunchIntentStore(context, cipher, Json)
        assertTrue(runCatching { store.reserve(intent(origin = " ")) }.isFailure)
        assertTrue(runCatching { store.reserve(intent(host = " ")) }.isFailure)
        assertTrue(store.all().isEmpty())
        assertTrue(store.reserve(intent()) is ReserveIntentResult.Reserved)
        assertEquals(LaunchIntentState.unknown, LaunchIntentStore(context, cipher, Json).get(intent().requestId)?.state)
    }

    @Test
    fun journalSizeLimitRetainsEveryEarlierIntentAndRefusesAdditionalIntents() {
        val store = LaunchIntentStore(context, cipher, Json)
        val body = "{\"command\":\"${"a".repeat(7_800)}\"}"
        var refusedAt = -1
        for (number in 1..100) {
            val record = intent(
                requestId = "%08d-0000-4000-8000-%012d".format(number, number),
                canonicalBody = body,
                host = "build-host-$number",
            )
            if (runCatching { store.reserve(record) }.isFailure) {
                refusedAt = number
                break
            }
        }
        assertTrue("a bounded journal must eventually refuse", refusedAt > 1)
        val retained = store.all()
        assertEquals(refusedAt - 1, retained.size)
        retained.forEachIndexed { index, record ->
            val terminal = if (index % 2 == 0) LaunchIntentState.succeeded else LaunchIntentState.refused
            assertNotNull(store.transition(record.intent.requestId, record.intent.bodySha256, terminal, "r".repeat(256)))
        }
        val restarted = LaunchIntentStore(context, cipher, Json).all()
        assertEquals(retained.size, restarted.size)
        assertTrue(restarted.all { it.state == LaunchIntentState.succeeded || it.state == LaunchIntentState.refused })
    }

    @Test fun zeroRowRetirementPersistsOriginalFenceWhileFreshOwnerAndUnknownBodySurviveRecreation() {
        val authenticated = AuthenticatedLaunchIntentFixtureCipher()
        val store = LaunchIntentStore(context, authenticated, Json)
        val old = intent()
        val owner = ScopedCustodyOwner(old.origin, old.mount, old.pairedDeviceIdentity)
        assertEquals(0, store.retireOwned(owner))
        assertEquals(ReserveIntentResult.Retired, store.reserve(old))
        val restored = LaunchIntentStore(context, authenticated, Json)
        assertEquals(ReserveIntentResult.Retired, restored.reserve(old))
        val fresh = old.copy(requestId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc", pairedDeviceIdentity = "fresh-incarnation")
        assertTrue(restored.reserve(fresh) is ReserveIntentResult.Reserved)
        assertNotNull(restored.transition(fresh.requestId, fresh.bodySha256, LaunchIntentState.unknown))
        assertEquals(0, restored.retireOwned(owner))
        assertEquals(LaunchIntentState.unknown, restored.get(fresh.requestId)!!.state)
        assertEquals(LaunchIntentState.unknown, LaunchIntentStore(context, authenticated, Json).get(fresh.requestId)!!.state)
        assertFalse(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString("encrypted_retired_owners", null)!!.contains(old.pairedDeviceIdentity))
    }

    @Test fun failedSerializedRetirementPreservesRawJournalAndCannotAdmitAnotherBody() {
        val authenticated = AuthenticatedLaunchIntentFixtureCipher()
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        var fail = false
        val failing = object : android.content.SharedPreferences by prefs {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = prefs.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor { editor.putString(key, value); return this }
                    override fun remove(key: String?): android.content.SharedPreferences.Editor { editor.remove(key); return this }
                    override fun commit(): Boolean = if (fail) false else editor.commit()
                }
            }
        }
        val store = LaunchIntentStore(context, authenticated, Json, failing)
        val old = intent(); assertTrue(store.reserve(old) is ReserveIntentResult.Reserved)
        val raw = prefs.getString(RECORD, null)
        fail = true
        assertTrue(runCatching { store.retireOwned(ScopedCustodyOwner(old.origin, old.mount, old.pairedDeviceIdentity)) }.isFailure)
        assertEquals(raw, prefs.getString(RECORD, null)); assertFalse(prefs.contains("encrypted_retired_owners"))
        assertTrue(runCatching { store.reserve(old.copy(requestId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd")) }.isFailure)
        assertEquals(raw, prefs.getString(RECORD, null))
        fail = false
        val restored = LaunchIntentStore(context, authenticated, Json)
        assertEquals(LaunchIntentState.unknown, restored.get(old.requestId)!!.state)
        assertEquals(1, restored.retireOwned(ScopedCustodyOwner(old.origin, old.mount, old.pairedDeviceIdentity)))
        assertEquals(ReserveIntentResult.Retired, LaunchIntentStore(context, authenticated, Json).reserve(old))
    }

    @Test fun authenticatedEmptyRetirementRecreatesAndTamperedTagFailsClosedWithoutErasingRawEvidence() {
        val authenticated = AuthenticatedLaunchIntentFixtureCipher()
        val emptyBody = "{\"records\":[]}".encodeToByteArray()
        assertEquals(14, emptyBody.size)
        val exact = authenticated.encrypt(emptyBody)
        assertEquals(30, exact.ciphertext.size)
        assertTrue(authenticated.decrypt(exact).contentEquals(emptyBody))
        val changed = exact.ciphertext.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertTrue(runCatching { authenticated.decrypt(CipherEnvelope(exact.iv, changed)) }.isFailure)

        val store = LaunchIntentStore(context, authenticated, Json)
        val old = intent()
        assertEquals(0, store.retireOwned(ScopedCustodyOwner(old.origin, old.mount, old.pairedDeviceIdentity)))
        assertTrue(LaunchIntentStore(context, AuthenticatedLaunchIntentFixtureCipher(), Json).all().isEmpty())
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val bodyBefore = prefs.getString(RECORD, null)
        val retirementRaw = prefs.getString("encrypted_retired_owners", null)!!
        val envelope = Json.decodeFromString(Envelope.serializer(), retirementRaw)
        val ciphertext = Base64.decode(envelope.ciphertext, Base64.NO_WRAP).apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val forged = Json.encodeToString(Envelope.serializer(), envelope.copy(ciphertext = Base64.encodeToString(ciphertext, Base64.NO_WRAP)))
        assertTrue(prefs.edit().putString("encrypted_retired_owners", forged).commit())
        val refused = LaunchIntentStore(context, AuthenticatedLaunchIntentFixtureCipher(), Json)
        assertTrue(runCatching { refused.reserve(old.copy(pairedDeviceIdentity = "fresh-owner")) }.isFailure)
        assertEquals(forged, prefs.getString("encrypted_retired_owners", null))
        assertEquals(bodyBefore, prefs.getString(RECORD, null))
    }

    private fun intent(
        requestId: String = "11111111-1111-4111-8111-111111111111",
        canonicalBody: String = "{\"command\":\"claude\",\"noPrompts\":true}",
        host: String? = "build-host",
        origin: String = "https://collie.example",
    ) = FrozenLaunchIntent(
        requestId = requestId,
        origin = origin,
        mount = "https://collie.example",
        connectionGeneration = 8L,
        pairedDeviceIdentity = "phone-identity",
        leadEpoch = 3L,
        host = host,
        session = "default",
        subjectIdentity = "workspace:repo",
        operation = "launch",
        confirmedNoPrompts = true,
        canonicalBody = canonicalBody,
    )

    private class TestCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope =
            CipherEnvelope(ByteArray(12) { 3 }, plaintext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())

        override fun decrypt(envelope: CipherEnvelope): ByteArray =
            envelope.ciphertext.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private class FailingEncryptCipher : SecretCipher {
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = error("test encryption failure")
        override fun decrypt(envelope: CipherEnvelope): ByteArray = error("not used")
    }

    private class CountingCipher : SecretCipher {
        var decryptCalls = 0
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = TestCipher().encrypt(plaintext)
        override fun decrypt(envelope: CipherEnvelope): ByteArray {
            decryptCalls++
            return TestCipher().decrypt(envelope)
        }
    }

    private class OversizedClearCipher : SecretCipher {
        var decryptCalls = 0
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = error("not used")
        override fun decrypt(envelope: CipherEnvelope): ByteArray {
            decryptCalls++
            return ByteArray(600 * 1024)
        }
    }

    @kotlinx.serialization.Serializable
    private data class Envelope(val version: Int, val iv: String, val ciphertext: String)

    companion object {
        private const val PREFERENCES = "collie_launch_intents"
        private const val RECORD = "encrypted_records"
    }
}
