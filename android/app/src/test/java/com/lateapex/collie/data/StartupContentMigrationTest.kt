package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.auth.ProxyJose
import com.lateapex.collie.auth.ProxyProfile
import com.lateapex.collie.domain.*
import com.lateapex.collie.ui.NativePreferences
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class StartupContentMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cipher = FixtureCipher()
    private val directory = File(context.noBackupFilesDir, "startup-content-${UUID.randomUUID()}")
    private var clock = System.currentTimeMillis()
    private val owner = ScopedCustodyOwner("https://content.fixture/mount/", "https://content.fixture/mount/", "a".repeat(64))
    private val incarnation = "00000000-0000-4000-8000-000000000001"
    private val scope = RetainedReadScope(owner, incarnation, "host", "session", "pane-1")
    private val source = StartupMigrationSource(UUID.randomUUID().toString(), ServerId.random(), owner, incarnation,
        Connection(CollieOrigin(owner.origin), "fixture phone", "fixture-token"),
        LegacyMigrationSourceProof("b".repeat(64), "c".repeat(64), incarnation), Scope("host", "session"))
    private val prefs get() = context.getSharedPreferences(NativePreferences.PREFERENCES, Context.MODE_PRIVATE)
    private fun database() = RetainedReadDatabase(context, cipher, { clock }, directory)
    private fun cold() = OfflineContentStore(database()) { clock }
    private fun native(store: OfflineContentStore = cold()) = NativePreferences(context, store, cipher) { clock }
    private fun receipt(result: StartupMigrationStepResult) = (result as StartupMigrationStepResult.Reconciled).receipt
    private fun legacyKey() = listOf(owner.origin, owner.pairedDeviceIdentity, "host", "session", "pane-1").joinToString("|")
    @Before @After fun cleanup() {
        prefs.edit().clear().commit()
        context.getSharedPreferences("collie_proxy_identity_v1", Context.MODE_PRIVATE).edit().clear().commit()
        listOf("draft", "presentation", "proxy").forEach { name -> listOf("", ".bak", ".new").forEach {
            File(context.noBackupFilesDir, "$name-startup-migration-v1$it").delete()
        } }
        directory.deleteRecursively()
    }

    @Test fun actualEncryptedReadsAndDraftsMapExactOwnerAndScopeAcrossColdReconstruction() {
        val store = cold(); assertTrue(store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)); assertTrue(store.chooseDrafts(true))
        assertTrue(store.retainDashboard(scope.copy(subject = null), OfflineContentStoreTest.snapshot()) { true })
        assertTrue(store.retainPane(scope, OfflineContentStoreTest.mirror(), OfflineContentStoreTest.entries()) { true })
        assertTrue(store.saveDraft(legacyKey(), "original draft", owner, scope))
        val other = scope.copy(owner = owner.copy(pairedDeviceIdentity = "d".repeat(64)))
        assertTrue(store.retainPane(other, OfflineContentStoreTest.mirror().copy(text = "other owner"), null) { true })
        val result = receipt(store.reconcileLegacyExact(source))
        assertEquals(3, result.mappedCount); assertEquals(1, result.quarantinedCount)
        val mapped = scope.copy(savedServerRoute = source.importedRoute)
        val restored = cold()
        assertEquals("masked retained output", restored.pane(mapped)!!.value.pane!!.text)
        assertNotNull(restored.dashboard(mapped.copy(subject = null)))
        assertEquals("original draft", restored.draft(migratedPaneDraftStorageKey(legacyKey(), source.importedRoute!!), owner, mapped))
        assertNull(restored.pane(scope)); assertEquals("other owner", restored.pane(other)!!.value.pane!!.text)
        assertNull(restored.pane(mapped.copy(savedServerRoute = source.importedRoute!!.copy(serverId = ServerId.random()))))
        assertEquals(result, receipt(restored.reconcileLegacyExact(source)))
    }

    @Test fun interruptionBeforeSqlCommitRollsBackBothTargetAndSourceRetirement() {
        val db = database(); val store = OfflineContentStore(db) { clock }
        store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)
        assertTrue(store.retainPane(scope, OfflineContentStoreTest.mirror(), null) { true })
        db.beforeMigrationCommitForTesting = { error("controlled interruption") }
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(source))
        assertNotNull(cold().pane(scope)); assertNull(cold().pane(scope.copy(savedServerRoute = source.importedRoute)))
        assertEquals(1, receipt(cold().reconcileLegacyExact(source)).mappedCount)
    }

    @Test fun lostSqlCommitAcknowledgmentReusesDurableReceiptWithoutDuplicateImport() {
        val db = database(); val store = OfflineContentStore(db) { clock }
        store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)
        store.retainPane(scope, OfflineContentStoreTest.mirror(), null) { true }
        db.afterMigrationCommitForTesting = { error("controlled lost acknowledgment") }
        assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(source))
        val restored = cold(); val first = receipt(restored.reconcileLegacyExact(source))
        assertEquals(1, first.mappedCount); assertEquals(first, receipt(cold().reconcileLegacyExact(source)))
        assertNull(restored.pane(scope)); assertNotNull(restored.pane(scope.copy(savedServerRoute = source.importedRoute)))
    }

    @Test fun wrongIncarnationIsQuarantinedAndMissingSourceIncarnationIsNeverInvented() {
        val store = cold(); store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)
        store.retainPane(scope.copy(incarnation = "00000000-0000-4000-8000-000000000002"), OfflineContentStoreTest.mirror(), null) { true }
        val result = receipt(store.reconcileLegacyExact(source))
        assertEquals(0, result.mappedCount); assertEquals(1, result.quarantinedCount)
        assertNull(store.pane(scope.copy(savedServerRoute = source.importedRoute)))
    }

    @Test fun absentOriginalIncarnationLeavesOwnedContentQuarantined() {
        val store = cold(); store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)
        store.retainPane(scope, OfflineContentStoreTest.mirror(), null) { true }
        val missing = StartupMigrationSource(source.migrationId, source.importedServerId, owner, null, source.connection,
            LegacyMigrationSourceProof("b".repeat(64), "c".repeat(64), null), source.dashboardScopeHint)
        val result = receipt(store.reconcileLegacyExact(missing))
        assertEquals(0, result.mappedCount); assertEquals(1, result.quarantinedCount)
        assertNull(missing.importedRoute); assertNotNull(cold().pane(scope))
    }

    @Test fun ambiguousExistingReadTargetQuarantinesOnlyItsOriginalSource() {
        val store = cold(); store.chooseRetention(OfflineContentStore.Retention.ONE_DAY)
        store.retainPane(scope, OfflineContentStoreTest.mirror().copy(text = "old source"), null) { true }
        val sibling = scope.copy(subject = "pane-2")
        store.retainPane(sibling, OfflineContentStoreTest.mirror().copy(paneId = "pane-2", text = "sibling"), null) { true }
        val mapped = scope.copy(savedServerRoute = source.importedRoute)
        store.retainPane(mapped, OfflineContentStoreTest.mirror().copy(text = "existing destination"), null) { true }
        val result = receipt(store.reconcileLegacyExact(source))
        assertEquals(1, result.mappedCount); assertEquals(1, result.quarantinedCount)
        assertEquals("old source", cold().pane(scope)!!.value.pane!!.text)
        assertEquals("existing destination", cold().pane(mapped)!!.value.pane!!.text)
        assertEquals("sibling", cold().pane(sibling.copy(savedServerRoute = source.importedRoute))!!.value.pane!!.text)
    }

    @Test fun saturatedEncryptedDraftMigrationPreservesEveryOriginalAndSavedSibling() = verifyRetainedCapacity("draft")

    @Test fun saturatedRetainedReadMigrationPreservesEveryOriginalAndSavedSibling() = verifyRetainedCapacity("read")

    private fun verifyRetainedCapacity(kind: String) {
        val store = cold()
        if (kind == "read") store.chooseRetention(OfflineContentStore.Retention.ONE_DAY) else store.chooseDrafts(true)
        val siblingRoute = source.importedRoute!!.copy(serverId = ServerId.random())
        val sibling = scope.copy(subject = "saved-sibling", savedServerRoute = siblingRoute)
        if (kind == "read") assertTrue(store.retainPane(sibling,
            com.lateapex.collie.network.PaneReadResponse("saved-sibling", "saved sibling", false, 1), null) { true })
        else assertTrue(store.saveDraft("saved-sibling", "saved sibling", owner, sibling))
        val rows = mutableListOf<Pair<RetainedReadScope, String>>()
        fun seed(text: String) {
            val pane = "pane-%03d".format(rows.size)
            val old = scope.copy(subject = pane)
            val key = listOf(owner.origin, owner.pairedDeviceIdentity, "host", "session", pane).joinToString("|")
            if (kind == "read") assertTrue(store.retainPane(old,
                com.lateapex.collie.network.PaneReadResponse(pane, text, false, 1), null) { true })
            else assertTrue(store.saveDraft(key, text, owner, old))
            rows += old to key
        }
        fun usage(): Long = SQLiteDatabase.openDatabase(File(directory, "content.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COALESCE(SUM(bytes),0) FROM records WHERE kind=?", arrayOf(kind)).use { it.moveToFirst(); it.getLong(0) }
        }
        seed("")
        val overhead = SQLiteDatabase.openDatabase(File(directory, "content.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT bytes FROM records WHERE route IS NULL", emptyArray()).use { it.moveToFirst(); it.getLong(0) }
        }
        val budget = if (kind == "read") RetainedReadDatabase.MAX_READ_BYTES else RetainedReadDatabase.MAX_DRAFT_TOTAL_BYTES
        val maxTextBytes = if (kind == "read") 128 * 1024 else 8192 * 3
        while (budget - usage() > maxTextBytes + overhead + 64) seed(if (kind == "read") "x".repeat(maxTextBytes) else "\u0800".repeat(8192))
        val lastBytes = (budget - usage() - overhead - 64).toInt()
        if (lastBytes > 0) seed(if (kind == "read") "x".repeat(lastBytes) else "\u0800".repeat(lastBytes / 3) + "x".repeat(lastBytes % 3))
        val before = usage()
        assertTrue("saturated $kind", budget - before in 0..128)
        val first = receipt(store.reconcileLegacyExact(source))
        assertEquals(0, first.mappedCount); assertEquals(rows.size, first.quarantinedCount)
        assertEquals(before, usage())
        val restored = cold()
        rows.forEach { (old, key) ->
            if (kind == "read") assertNotNull(restored.pane(old)) else assertNotNull(restored.draft(key, owner, old))
        }
        if (kind == "read") assertEquals("saved sibling", restored.pane(sibling)!!.value.pane!!.text)
        else assertEquals("saved sibling", restored.draft("saved-sibling", owner, sibling))
        assertEquals(first, receipt(cold().reconcileLegacyExact(source)))
    }

    @Test fun plaintextDraftRequiresOriginalOwnerAndConsentAndRetainsOriginalDeadline() {
        val store = cold(); store.chooseDrafts(true)
        val key = legacyKey()
        prefs.edit().putString("pane_draft:$key", "private upgrade draft").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock - 1000).putString("pane_draft:ownerless", "keep quarantined").commit()
        val first = receipt(native(store).reconcileLegacyDraftsExact(source))
        assertEquals(1, first.mappedCount); assertEquals(1, first.quarantinedCount)
        val mapped = scope.copy(savedServerRoute = source.importedRoute)
        val localKey = "draft:server-route:v1:${source.importedRoute!!.routeHash}:$key"
        assertEquals("private upgrade draft", native().paneDraft(localKey, owner, mapped))
        assertFalse(prefs.contains("pane_draft:$key")); assertTrue(prefs.contains("pane_draft:ownerless"))
        assertEquals(first, receipt(native().reconcileLegacyDraftsExact(source)))
        clock += NativePreferences.PANE_DRAFT_TTL_MS - 1000
        assertEquals("", native().paneDraft(localKey, owner, mapped))
    }

    @Test fun disabledDraftPolicyDoesNotSilentlyOptIntoPlaintextPersistence() {
        val key = legacyKey()
        prefs.edit().putString("pane_draft:$key", "original").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock).commit()
        val result = receipt(native().reconcileLegacyDraftsExact(source))
        assertEquals(0, result.mappedCount); assertEquals(1, result.quarantinedCount)
        assertTrue(prefs.contains("pane_draft:$key")); assertFalse(cold().draftsEnabled)
    }

    @Test fun fullEncryptedDraftBudgetQuarantinesPlaintextWithoutInvalidatingEarlierProof() {
        val store = cold(); store.chooseDrafts(true)
        repeat(64) { index ->
            val legacyScope = scope.copy(subject = "pane-$index")
            val key = listOf(owner.origin, owner.pairedDeviceIdentity, "host", "session", "pane-$index").joinToString("|")
            assertTrue(store.saveDraft(key, "encrypted $index", owner, legacyScope))
        }
        val retained = receipt(store.reconcileLegacyExact(source)); assertEquals(64, retained.mappedCount)
        val key = listOf(owner.origin, owner.pairedDeviceIdentity, "host", "session", "extra").joinToString("|")
        prefs.edit().putString("pane_draft:$key", "preserve plaintext").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock).commit()
        val plaintext = receipt(native(store).reconcileLegacyDraftsExact(source))
        assertEquals(0, plaintext.mappedCount); assertEquals(1, plaintext.quarantinedCount)
        assertTrue(prefs.contains("pane_draft:$key")); assertEquals(retained, receipt(cold().reconcileLegacyExact(source)))
        assertEquals(plaintext, receipt(native().reconcileLegacyDraftsExact(source)))
    }

    @Test fun equalTextEncryptedCollisionKeepsAuthoritativeCaptureAndDeadline() {
        val store = cold(); store.chooseDrafts(true)
        val key = legacyKey(); clock -= 5000
        assertTrue(store.saveDraft(key, "equal text", owner, scope)); clock += 5000
        val retained = receipt(store.reconcileLegacyExact(source))
        prefs.edit().putString("pane_draft:$key", "equal text").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock - 1000).commit()
        val plaintext = receipt(native(store).reconcileLegacyDraftsExact(source))
        assertEquals(0, plaintext.mappedCount); assertEquals(1, plaintext.quarantinedCount)
        assertEquals(retained, receipt(cold().reconcileLegacyExact(source)))
        assertTrue(prefs.contains("pane_draft:$key"))
        clock += NativePreferences.PANE_DRAFT_TTL_MS - 5000
        val mapped = scope.copy(savedServerRoute = source.importedRoute)
        assertNull(cold().draft(migratedPaneDraftStorageKey(key, source.importedRoute!!), owner, mapped))
    }

    @Test fun unicodeByteBudgetAdmitsOnlyFittingTargetsAndPreservesEveryRejectedSource() {
        val store = cold(); store.chooseDrafts(true)
        val editor = prefs.edit()
        repeat(64) { index ->
            val key = listOf(owner.origin, owner.pairedDeviceIdentity, "host", "session", "unicode-$index").joinToString("|")
            editor.putString("pane_draft:$key", "\u0800".repeat(8192)).putString("pane_draft_owner:$key", owner.storageIdentity)
                .putLong("pane_draft_saved:$key", clock)
        }
        assertTrue(editor.commit())
        val result = receipt(native(store).reconcileLegacyDraftsExact(source))
        assertTrue(result.mappedCount in 1..63); assertEquals(64, result.mappedCount + result.quarantinedCount)
        assertEquals(result.quarantinedCount, native().legacyDraftCount)
        assertEquals(result, receipt(native().reconcileLegacyDraftsExact(source)))
    }

    @Test fun plaintextSqlLostCommitAcknowledgmentRetriesWithoutRenewalOrCollisionAdoption() {
        val db = database(); val store = OfflineContentStore(db) { clock }; store.chooseDrafts(true)
        val key = legacyKey()
        prefs.edit().putString("pane_draft:$key", "lost acknowledgment").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock - 1000).commit()
        db.afterDraftImportCommitForTesting = { error("controlled lost acknowledgment") }
        assertEquals(StartupMigrationStepResult.Unavailable, native(store).reconcileLegacyDraftsExact(source))
        assertTrue(prefs.contains("pane_draft:$key"))
        clock += 1000
        val result = receipt(native().reconcileLegacyDraftsExact(source))
        assertEquals(1, result.mappedCount); assertFalse(prefs.contains("pane_draft:$key"))
        assertEquals(result, receipt(native().reconcileLegacyDraftsExact(source)))
    }

    @Test fun plaintextSqlPrecommitFailureRetainsOriginalAndAllowsColdExactRetry() {
        val db = database(); val store = OfflineContentStore(db) { clock }; store.chooseDrafts(true)
        val key = legacyKey()
        prefs.edit().putString("pane_draft:$key", "before commit").putString("pane_draft_owner:$key", owner.storageIdentity)
            .putLong("pane_draft_saved:$key", clock).commit()
        db.beforeDraftImportCommitForTesting = { error("controlled precommit failure") }
        assertEquals(StartupMigrationStepResult.Unavailable, native(store).reconcileLegacyDraftsExact(source))
        assertTrue(prefs.contains("pane_draft:$key"))
        assertEquals(1, receipt(native().reconcileLegacyDraftsExact(source)).mappedCount)
    }

    @Test fun operatorFontKeepsExactOwnerScopeAndPhoneAppearanceAcrossRestart() {
        val native = native(); native.themeMode = NativePreferences.ThemeMode.DARK
        assertTrue(native.selectOperatorTypeface("Fixture Font", "fixture.woff2", owner.storageIdentity, scope = Scope("host", "session")))
        val result = receipt(native.reconcilePresentationExact(source))
        assertEquals(1, result.mappedCount)
        assertEquals(source.importedServerId!!.value, native().operatorTypefaceSelection!!.serverId)
        assertEquals(incarnation, native().operatorTypefaceSelection!!.credentialIncarnation)
        assertEquals(Scope("host", "session"), native().operatorTypefaceSelection!!.scope)
        assertEquals(NativePreferences.ThemeMode.DARK, native().themeMode)
        assertEquals(result, receipt(native().reconcilePresentationExact(source)))
    }

    @Test fun draftKeyParserRejectsAmbiguityButAcceptsActualLengthFramedIdentifiers() {
        assertNotNull(legacyDraftScope(legacyKey(), source))
        assertNull(legacyDraftScope(legacyKey() + "|extra", source))
        val fields = listOf(owner.origin, owner.pairedDeviceIdentity, "host|private", "session", "pane-1")
        val key = "draft:v2:" + fields.joinToString("") { "${it.length}:$it" } + "0"
        assertEquals("host|private", legacyDraftScope(key, source)!!.host)
        assertNull(legacyDraftScope(key.dropLast(1) + "1", source))
    }

    @Test fun proxyMappingPreservesTokensTransactionAndOnlyIndependentlyProvenOutboxOwner() {
        val json = Json { encodeDefaults = true; explicitNulls = false }
        val store = ProxyIdentityStore(context, cipher, json)
        val binding = "fixture_binding_123456"
        val transaction = ProxyTransaction("fixture-state", "nonce", "verifier", clock + 1000, owner.pairedDeviceIdentity, 7, "old-process")
        val original = ProxyRecord(origin = owner.origin, connectionIdentity = owner.pairedDeviceIdentity, profile = profile(),
            tokens = ProxyTokens("access-fixture", "refresh-fixture", "subject", clock + 1000, "key", "nonce", binding, 3), transaction = transaction)
        val lease = store.capture().first
        assertTrue(store.commit(lease, original, ProxyBindingRetirement(binding, 3)))
        val result = receipt(store.reconcileLegacyExact(source)); assertEquals(2, result.mappedCount)
        assertEquals(result, receipt(ProxyIdentityStore(context, cipher, json).reconcileLegacyExact(source)))
        assertNull(store.record()) // Read-back and proof precede exact duplicate-token cleanup.
        val owned = store.pendingRetirements().single { it.serverId != null }
        assertEquals(source.importedServerId!!.value, owned.serverId); assertEquals(incarnation, owned.credentialIncarnation)
        val rawPrefs = context.getSharedPreferences("collie_proxy_identity_v1", Context.MODE_PRIVATE)
        val encoded = rawPrefs.all.entries.single { it.key.startsWith("record:") }.value as String
        val envelope = json.parseToJsonElement(encoded).jsonObject
        val clear = cipher.decrypt(CipherEnvelope(Base64.decode(envelope.getValue("iv").jsonPrimitive.content, Base64.NO_WRAP),
            Base64.decode(envelope.getValue("ciphertext").jsonPrimitive.content, Base64.NO_WRAP)))
        val mapped = json.decodeFromString(ProxyRecord.serializer(), clear.decodeToString())
        assertEquals(original.tokens!!.accessToken, mapped.tokens!!.accessToken)
        assertEquals("old-process", mapped.transaction!!.processIdentity); assertNull(mapped.transaction.custody)
        assertEquals(source.importedServerId.value, mapped.serverId)
        assertEquals(original.revision, mapped.revision)
        val proofEnvelope = json.parseToJsonElement(File(context.noBackupFilesDir, "proxy-startup-migration-v1").readText()).jsonObject
        val proof = cipher.decrypt(CipherEnvelope(Base64.decode(proofEnvelope.getValue("iv").jsonPrimitive.content, Base64.NO_WRAP),
            Base64.decode(proofEnvelope.getValue("ciphertext").jsonPrimitive.content, Base64.NO_WRAP))).decodeToString()
        assertFalse(proof.contains("access-fixture")); assertFalse(proof.contains("refresh-fixture")); assertFalse(proof.contains("verifier"))
    }

    @Test fun proxyInterruptedAtEveryMappingCleanupBoundaryKeepsExactSingleAuthority() {
        for (boundary in listOf("target", "proof", "cleanup")) {
            cleanup()
            val json = Json { encodeDefaults = true; explicitNulls = false }
            val store = ProxyIdentityStore(context, cipher, json)
            store.write(ProxyRecord(origin = owner.origin, connectionIdentity = owner.pairedDeviceIdentity,
                profile = profile(), tokens = ProxyTokens("access-$boundary", null, "subject", clock + 1000, "key", "nonce")))
            val interrupt: () -> Unit = { error("controlled interruption") }
            when (boundary) {
                "target" -> store.afterMigrationTargetReadbackForTesting = interrupt
                "proof" -> store.afterMigrationProofReadbackForTesting = interrupt
                else -> store.afterMigrationCleanupForTesting = interrupt
            }
            assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(source))
            val restored = ProxyIdentityStore(context, cipher, json)
            val result = receipt(restored.reconcileLegacyExact(source))
            assertEquals(1, result.mappedCount); assertNull(restored.record())
            assertEquals(result, receipt(ProxyIdentityStore(context, cipher, json).reconcileLegacyExact(source)))
        }
    }

    @Test fun proxyCommitFalseOrThrowAfterMemoryMutationNeverAcknowledgesMigration() {
        for (cleanupBoundary in listOf(false, true)) for (throwFailure in listOf(false, true)) {
            cleanup()
            val actual = context.getSharedPreferences("collie_proxy_identity_v1", Context.MODE_PRIVATE)
            var failNext = false
            val faulty = object : SharedPreferences by actual {
                override fun edit(): SharedPreferences.Editor {
                    val editor = actual.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun remove(key: String): SharedPreferences.Editor {
                            editor.remove(key)
                            return this
                        }
                        override fun commit(): Boolean {
                            val committed = editor.commit()
                            if (failNext) {
                                failNext = false
                                if (throwFailure) error("controlled commit acknowledgment exception")
                                return false
                            }
                            return committed
                        }
                    }
                }
            }
            val json = Json { encodeDefaults = true; explicitNulls = false }
            val store = ProxyIdentityStore(context, cipher, json, faulty)
            store.write(ProxyRecord(origin = owner.origin, connectionIdentity = owner.pairedDeviceIdentity,
                profile = profile(), tokens = ProxyTokens("source-only-token", null, "subject", clock + 1000, "key", "nonce")))
            if (cleanupBoundary) store.afterMigrationProofReadbackForTesting = { failNext = true }
            else failNext = true
            assertEquals(StartupMigrationStepResult.Unavailable, store.reconcileLegacyExact(source))
            assertTrue(actual.contains("record"))
            val restored = ProxyIdentityStore(context, cipher, json)
            assertEquals(1, receipt(restored.reconcileLegacyExact(source)).mappedCount)
            assertNull(restored.record())
        }
    }

    private fun profile() = buildJsonObject {
        put("schema", 1); put("issuer", "https://issuer.fixture/"); put("clientId", "native"); put("audience", "gateway")
        put("redirectUri", ProxyProfile.REDIRECT); put("authorizationEndpoint", "https://issuer.fixture/authorize")
        put("tokenEndpoint", "https://issuer.fixture/token"); put("jwksEndpoint", "https://issuer.fixture/jwks")
        put("gatewayOrigin", "https://content.fixture/"); put("algorithms", buildJsonArray { add("ES256") })
        put("jwks", buildJsonArray { add(buildJsonObject { put("kty", "EC"); put("crv", "P-256"); put("kid", "fixture")
            put("x", ProxyJose.encode(ByteArray(32) { 1 })); put("y", ProxyJose.encode(ByteArray(32) { 2 })) }) })
    }.toString()
}
