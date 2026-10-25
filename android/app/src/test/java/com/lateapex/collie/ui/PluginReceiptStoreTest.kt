package com.lateapex.collie.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.data.SavedServerCustodyRoute
import com.lateapex.collie.data.ScopedCustodyOwner
import com.lateapex.collie.data.LegacyMigrationSourceProof
import com.lateapex.collie.data.StartupMigrationSource
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
class PluginReceiptStoreTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = Scope("plugin-host", "session-a")

    @Test
    fun routesAndOriginalOwnerWitnessPartitionSameReceiptAndRetireOnlyExactPair() {
        val preferencesName = "plugin-route-test-${UUID.randomUUID()}"
        val incarnation = UUID.randomUUID().toString()
        val serverId = ServerId.random()
        val ownerA = ScopedCustodyOwner("https://plugin-a.test/", "https://plugin-a.test/", "a".repeat(64))
        val ownerB = ScopedCustodyOwner("https://plugin-b.test/", "https://plugin-b.test/", "b".repeat(64))
        val routeA = SavedServerCustodyRoute(serverId, incarnation, ownerA)
        val routeB = SavedServerCustodyRoute(serverId, incarnation, ownerB)
        val profileA = requireNotNull(PluginReceiptOwner.create(ownerA.pairedDeviceIdentity, scope, routeA))
        val profileB = requireNotNull(PluginReceiptOwner.create(ownerB.pairedDeviceIdentity, scope, routeB))
        val legacyA = requireNotNull(PluginReceiptOwner.create(ownerA.pairedDeviceIdentity, scope))
        val store = PluginReceiptStore(context, preferencesName)

        assertTrue(store.add(profileA, "same-request", PluginReceiptKind.OWNER_OPERATION))
        assertTrue(store.add(profileB, "same-request", PluginReceiptKind.CONTROL_OPERATION))
        assertTrue(store.pending(legacyA).isEmpty())
        assertEquals(PluginReceiptKind.OWNER_OPERATION, store.pending(profileA)["same-request"])
        assertEquals(PluginReceiptKind.CONTROL_OPERATION, store.pending(profileB)["same-request"])
        assertTrue(store.retireSavedServer(routeA))

        val reopened = PluginReceiptStore(context, preferencesName)
        assertTrue(reopened.pending(profileA).isEmpty())
        assertEquals(PluginReceiptKind.CONTROL_OPERATION, reopened.pending(profileB)["same-request"])
        assertFalse(reopened.add(profileA, "late-request", PluginReceiptKind.OWNER_OPERATION))
        assertTrue(reopened.retireSavedServer(routeA))
    }

    @Test
    fun zeroRowRouteTombstoneSurvivesRestartWithoutPoisoningDifferentOwnerAtSameSelector() {
        val preferencesName = "plugin-zero-row-${UUID.randomUUID()}"
        val incarnation = UUID.randomUUID().toString()
        val serverId = ServerId.random()
        val ownerA = ScopedCustodyOwner("https://plugin-a.test/", "https://plugin-a.test/", "a".repeat(64))
        val ownerB = ScopedCustodyOwner("https://plugin-b.test/", "https://plugin-b.test/", "b".repeat(64))
        val routeA = SavedServerCustodyRoute(serverId, incarnation, ownerA)
        val routeB = SavedServerCustodyRoute(serverId, incarnation, ownerB)
        val a = requireNotNull(PluginReceiptOwner.create(ownerA.pairedDeviceIdentity, scope, routeA))
        val b = requireNotNull(PluginReceiptOwner.create(ownerB.pairedDeviceIdentity, scope, routeB))
        assertTrue(PluginReceiptStore(context, preferencesName).retireSavedServer(routeA))
        val reopened = PluginReceiptStore(context, preferencesName)
        assertFalse(reopened.add(a, "late-a", PluginReceiptKind.OWNER_OPERATION))
        assertTrue(reopened.add(b, "b-request", PluginReceiptKind.OWNER_OPERATION))
        assertEquals(PluginReceiptKind.OWNER_OPERATION, PluginReceiptStore(context, preferencesName).pending(b)["b-request"])
    }

    @Test
    fun legacyUnknownRequestIdBlocksRoutedAddWithoutAdoptionAndCapacityStaysGlobal() {
        val preferencesName = "plugin-legacy-barrier-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        val identity = "c".repeat(64)
        val legacy = requireNotNull(PluginReceiptOwner.create(identity, scope))
        val legacyKey = legacy.storageKey
        assertTrue(preferences.edit()
            .putStringSet("profile_$legacyKey", setOf("legacy-id"))
            .putStringSet("owners", setOf(legacyKey)).commit())
        val route = SavedServerCustodyRoute(ServerId.random(), UUID.randomUUID().toString(),
            ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", identity))
        val routed = requireNotNull(PluginReceiptOwner.create(identity, scope, route))
        val store = PluginReceiptStore(context, preferencesName)
        assertFalse(store.add(routed, "legacy-id", PluginReceiptKind.OWNER_OPERATION))
        assertTrue(store.pending(routed).isEmpty())
        assertEquals(PluginReceiptKind.LEGACY_UNKNOWN, store.pending(legacy)["legacy-id"])

        val capacityName = "plugin-global-cap-${UUID.randomUUID()}"
        val bounded = PluginReceiptStore(context, capacityName)
        val globalOwner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", identity)
        repeat(16) { index ->
            val serverRoute = SavedServerCustodyRoute(ServerId.random(), UUID.randomUUID().toString(), globalOwner)
            val profile = requireNotNull(PluginReceiptOwner.create(identity, scope, serverRoute))
            assertTrue(bounded.add(profile, "request-$index", PluginReceiptKind.OWNER_OPERATION))
        }
        val overflowRoute = SavedServerCustodyRoute(ServerId.random(), UUID.randomUUID().toString(), globalOwner)
        val overflow = requireNotNull(PluginReceiptOwner.create(identity, scope, overflowRoute))
        assertFalse("adding route buckets must not multiply the shared owner limit",
            bounded.add(overflow, "overflow", PluginReceiptKind.OWNER_OPERATION))
    }
    @Test fun incompleteSavedActorCannotAcquireOrMatchLegacyReceiptPartition() {
        val identity = "d".repeat(64)
        val connection = com.lateapex.collie.domain.Connection(com.lateapex.collie.domain.CollieOrigin("https://plugin.test/"), "phone", "fixture-token")
        val key = com.lateapex.collie.data.ScopedRequestKey(connection.origin.value, 1, identity, 0, scope.host, scope.session, null)
        val legacy = requireNotNull(PluginReceiptOwner.create(identity, scope))
        for (incarnation in listOf(null, UUID.randomUUID().toString())) {
            val incomplete = com.lateapex.collie.data.ScopedReadContext(key, connection, 0,
                connectionIncarnation = incarnation, committedStore = true, committedServerId = ServerId.random())
            assertEquals(null, PluginReceiptOwner.from(incomplete, scope))
            assertFalse(legacy.matches(incomplete, requireCommitted = false))
            assertFalse(legacy.matches(incomplete, requireCommitted = true))
        }
        val actualLegacy = com.lateapex.collie.data.ScopedReadContext(key, connection, 0)
        assertTrue(legacy.matches(actualLegacy, requireCommitted = false))
        assertTrue(PluginReceiptOwner.from(actualLegacy, scope) != null)
    }

    @Test fun startupMapsOnlyKnownExactOwnerScopesAndPersistsOpaqueQuarantine() {
        val name = "plugin-startup-map-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", "e".repeat(64))
        val defaultScope = Scope(null, null, false)
        val exactHint = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope))
        val exactDefault = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, defaultScope))
        val opaque = requireNotNull(PluginReceiptOwner.create("f".repeat(64), Scope("opaque-host", "opaque-session")))
        assertTrue(prefs.edit().putStringSet("profile_${exactHint.storageKey}", setOf("owner:request-a", "control:request-b"))
            .putStringSet("profile_${exactDefault.storageKey}", setOf("request-c"))
            .putStringSet("profile_${opaque.storageKey}", setOf("unknown-request")).commit())
        val source = startupSource(owner, UUID.randomUUID().toString(), scope)
        val store = PluginReceiptStore(context, name, MigrationCipher())
        val first = store.reconcileLegacyExact(source) as com.lateapex.collie.data.StartupMigrationStepResult.Reconciled
        val route = requireNotNull(source.importedRoute)
        val mappedHint = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope, route))
        val mappedDefault = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, defaultScope, route))
        assertEquals(PluginReceiptKind.OWNER_OPERATION, store.pending(mappedHint)["request-a"])
        assertEquals(PluginReceiptKind.CONTROL_OPERATION, store.pending(mappedHint)["request-b"])
        assertEquals(PluginReceiptKind.LEGACY_UNKNOWN, store.pending(mappedDefault)["request-c"])
        assertEquals(PluginReceiptKind.LEGACY_UNKNOWN, store.pending(opaque)["unknown-request"])
        assertFalse("mapped legacy source partitions are cleaned after target proof", prefs.contains("profile_${exactHint.storageKey}"))
        assertFalse(prefs.contains("profile_${exactDefault.storageKey}"))
        assertEquals(setOf(mappedHint.storageKey, mappedDefault.storageKey), prefs.getStringSet("owners", emptySet()))
        assertTrue("opaque legacy bucket remains quarantined outside active owner capacity", prefs.contains("profile_${opaque.storageKey}"))
        val repeated = PluginReceiptStore(context, name, MigrationCipher()).reconcileLegacyExact(source) as com.lateapex.collie.data.StartupMigrationStepResult.Reconciled
        assertEquals(first.receipt, repeated.receipt)
        assertEquals(3, repeated.receipt.mappedCount)
        assertEquals(1, repeated.receipt.quarantinedCount)
    }

    @Test fun firstNonemptyImportRetriesAfterTargetReadbackButBeforeEncryptedProof() {
        val name = "plugin-startup-proof-retry-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", "a".repeat(64))
        val legacy = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope))
        val source = startupSource(owner, UUID.randomUUID().toString(), scope)
        assertTrue(prefs.edit().putStringSet("profile_${legacy.storageKey}", setOf("owner:request-proof")).putStringSet("owners", setOf(legacy.storageKey)).commit())

        val first = PluginReceiptStore(context, name, MigrationCipher())
        first.beforeMigrationProofCommitForTesting = { error("interrupt before encrypted proof") }
        assertTrue(first.reconcileLegacyExact(source) is com.lateapex.collie.data.StartupMigrationStepResult.Unavailable)
        val route = requireNotNull(source.importedRoute)
        val target = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope, route))
        assertEquals(setOf("owner:request-proof"), prefs.getStringSet("profile_${target.storageKey}", emptySet()))
        assertEquals(setOf("owner:request-proof"), prefs.getStringSet("profile_${legacy.storageKey}", emptySet()))

        val recovered = PluginReceiptStore(context, name, MigrationCipher())
        val receipt = (recovered.reconcileLegacyExact(source) as com.lateapex.collie.data.StartupMigrationStepResult.Reconciled).receipt
        assertEquals(PluginReceiptKind.OWNER_OPERATION, recovered.pending(target)["request-proof"])
        assertFalse(prefs.contains("profile_${legacy.storageKey}"))
        assertEquals(receipt, (PluginReceiptStore(context, name, MigrationCipher()).reconcileLegacyExact(source) as
            com.lateapex.collie.data.StartupMigrationStepResult.Reconciled).receipt)
    }

    @Test fun targetCommitWithoutAcknowledgmentIsRetriedAndReadBackBeforeProof() {
        val name = "plugin-startup-target-retry-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", "d".repeat(64))
        val legacy = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope))
        val source = startupSource(owner, UUID.randomUUID().toString(), scope)
        assertTrue(prefs.edit().putStringSet("profile_${legacy.storageKey}", setOf("request-target")).putStringSet("owners", setOf(legacy.storageKey)).commit())

        val first = PluginReceiptStore(context, name, MigrationCipher())
        first.returnFalseAfterNextTargetCommitForTesting = true
        assertTrue(first.reconcileLegacyExact(source) is com.lateapex.collie.data.StartupMigrationStepResult.Unavailable)
        val route = requireNotNull(source.importedRoute)
        val target = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope, route))
        assertEquals(setOf("legacy:request-target"), prefs.getStringSet("profile_${target.storageKey}", emptySet()))
        assertEquals(setOf("request-target"), prefs.getStringSet("profile_${legacy.storageKey}", emptySet()))

        val retry = PluginReceiptStore(context, name, MigrationCipher())
        val result = retry.reconcileLegacyExact(source) as com.lateapex.collie.data.StartupMigrationStepResult.Reconciled
        assertEquals(PluginReceiptKind.LEGACY_UNKNOWN, retry.pending(target)["request-target"])
        assertFalse(prefs.contains("profile_${legacy.storageKey}"))
        assertEquals(result.receipt, (PluginReceiptStore(context, name, MigrationCipher()).reconcileLegacyExact(source) as
            com.lateapex.collie.data.StartupMigrationStepResult.Reconciled).receipt)
    }

    @Test fun cleanupInterruptionUsesDurableProofAndPreservesChangedLegacySuccessor() {
        val name = "plugin-startup-cleanup-retry-${UUID.randomUUID()}"
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        val owner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", "b".repeat(64))
        val legacy = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope))
        val source = startupSource(owner, UUID.randomUUID().toString(), scope)
        val original = setOf("control:request-cleanup")
        assertTrue(prefs.edit().putStringSet("profile_${legacy.storageKey}", original).putStringSet("owners", setOf(legacy.storageKey)).commit())

        val first = PluginReceiptStore(context, name, MigrationCipher())
        first.beforeSourceCleanupForTesting = { error("interrupt after target proof") }
        assertTrue(first.reconcileLegacyExact(source) is com.lateapex.collie.data.StartupMigrationStepResult.Unavailable)
        assertTrue(prefs.contains("profile_${legacy.storageKey}"))
        val recovered = PluginReceiptStore(context, name, MigrationCipher())
        val receipt = (recovered.reconcileLegacyExact(source) as com.lateapex.collie.data.StartupMigrationStepResult.Reconciled).receipt
        assertFalse(prefs.contains("profile_${legacy.storageKey}"))
        assertEquals(receipt, (PluginReceiptStore(context, name, MigrationCipher()).reconcileLegacyExact(source) as
            com.lateapex.collie.data.StartupMigrationStepResult.Reconciled).receipt)

        val changedName = "plugin-startup-successor-${UUID.randomUUID()}"
        val changedPrefs = context.getSharedPreferences(changedName, Context.MODE_PRIVATE)
        assertTrue(changedPrefs.edit().putStringSet("profile_${legacy.storageKey}", original).putStringSet("owners", setOf(legacy.storageKey)).commit())
        val changedSource = startupSource(owner, UUID.randomUUID().toString(), scope)
        val changed = PluginReceiptStore(context, changedName, MigrationCipher())
        changed.beforeSourceCleanupForTesting = {
            changedPrefs.edit().putStringSet("profile_${legacy.storageKey}", original + "owner:successor").commit()
        }
        assertTrue(changed.reconcileLegacyExact(changedSource) is com.lateapex.collie.data.StartupMigrationStepResult.Unavailable)
        assertEquals(original + "owner:successor", changedPrefs.getStringSet("profile_${legacy.storageKey}", emptySet()))
    }

    @Test fun missingIncarnationRecordsQuarantineAndCreatesNoSavedPartition() {
        val name = "plugin-startup-missing-inc-${UUID.randomUUID()}"
        val owner = ScopedCustodyOwner("https://plugin.test/", "https://plugin.test/", "a".repeat(64))
        val legacy = requireNotNull(PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope))
        val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putStringSet("profile_${legacy.storageKey}", setOf("legacy-id")).commit())
        val source = startupSource(owner, null, scope)
        val result = PluginReceiptStore(context, name, MigrationCipher()).reconcileLegacyExact(source)
        assertTrue(result is com.lateapex.collie.data.StartupMigrationStepResult.Reconciled)
        assertEquals(PluginReceiptKind.LEGACY_UNKNOWN, PluginReceiptStore(context, name, MigrationCipher()).pending(legacy)["legacy-id"])
        assertFalse(prefs.all.keys.any { it.startsWith("profile_route_") })
    }

    private fun startupSource(owner: ScopedCustodyOwner?, incarnation: String?, hint: Scope): StartupMigrationSource =
        StartupMigrationSource("migration-${UUID.randomUUID()}", owner?.let { ServerId.random() }, owner, incarnation, null,
            LegacyMigrationSourceProof("1".repeat(64), owner?.let { "2".repeat(64) }, incarnation), hint)

    private class MigrationCipher : com.lateapex.collie.data.SecretCipher {
        override fun encrypt(plaintext: ByteArray) = com.lateapex.collie.data.CipherEnvelope(byteArrayOf(1), plaintext)
        override fun decrypt(envelope: com.lateapex.collie.data.CipherEnvelope) = envelope.ciphertext
    }

}
