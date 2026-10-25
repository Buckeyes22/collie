package com.lateapex.collie.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.OriginValidator
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StartupMigrationCoordinatorTest {
    @Test fun stagedRegistryNeverPublishesOrCleansBeforeEveryRequiredProof() = Fixture().use { f ->
        f.seed()
        val initial = f.legacy.captureCommitted()
        var publications = 0
        f.registry.observe { publications++ }
        val coordinator = f.coordinator(f.steps().filterNot { it.id == "native-push" })
        assertTrue(coordinator.run() is StartupMigrationState.RecoveryRequired)
        assertSame(initial.connection, f.legacy.captureCommitted().connection)
        assertEquals(1, publications) // initial observer only, never a staged import publication
        val staged = f.registry.capture().records.single()
        assertTrue(runCatching { f.registry.updateMetadata(staged.serverId, patch = ServerMetadataPatch()) }.isFailure)
        assertNull(f.navigation.capture().initializationId)
    }

    @Test fun restartAtEveryDurablePhaseKeepsOneIdAndOriginalCustody() {
        val phases = listOf("prepared", "registry") + StartupMigrationCoordinator.REQUIRED_STEP_IDS.map { "dependent-$it" } +
            listOf("ready", "legacy-cleanup", "complete")
        for (crashAt in phases) Fixture().use { f ->
            f.seed()
            val incarnation = f.legacy.captureCommitted().incarnationId
            val coordinator = f.coordinator()
            coordinator.afterPhaseForTesting = { if (it == crashAt) error("controlled interruption") }
            assertTrue("$crashAt interrupted", coordinator.run() is StartupMigrationState.RecoveryRequired)
            val stagedId = f.registry.capture().records.singleOrNull()?.serverId
            val restarted = f.coordinator(legacy = f.newLegacy())
            assertTrue("$crashAt restart", restarted.run() is StartupMigrationState.Ready)
            val record = f.registry.capture().records.single()
            if (stagedId != null) assertEquals(stagedId, record.serverId)
            assertEquals(incarnation, record.credentialIncarnationId)
            assertEquals("fixture-bearer", record.connection?.token)
            assertNull(f.newLegacy().connection.value)
            val selected = f.navigation.capture().selection as com.lateapex.collie.domain.DashboardSelection.OneServer
            assertEquals(record.serverId, selected.serverId)
            assertEquals(Scope("host", "session"), f.navigation.capture().scopes[selected.serverId])
        }
    }

    @Test fun exactEnvelopeProofRejectsSameValuesRewrittenAfterPreparation() = Fixture().use { f ->
        f.seed()
        val coordinator = f.coordinator()
        coordinator.afterPhaseForTesting = { if (it == "prepared") error("controlled interruption") }
        coordinator.run()
        // Same object keeps incarnation but produces another encrypted source envelope. Revision
        // is process local, so only the original raw proof prevents this ABA cleanup/import.
        val original = f.legacy.captureCommitted().connection!!
        f.legacy.save(original)
        assertTrue(f.coordinator(legacy = f.newLegacy()).run() is StartupMigrationState.RecoveryRequired)
        assertEquals("fixture-bearer", f.newLegacy().connection.value?.token)
        assertTrue(f.registry.capture().records.isEmpty())
    }

    @Test fun lateSuccessorAfterReadyIsNeverErased() = Fixture().use { f ->
        f.seed()
        val coordinator = f.coordinator()
        coordinator.afterPhaseForTesting = { if (it == "ready") {
            f.legacy.save(Connection(f.validator.requireValid("https://successor.example/"), "successor", "different-fixture-token"))
        } }
        assertTrue(coordinator.run() is StartupMigrationState.RecoveryRequired)
        assertEquals("different-fixture-token", f.newLegacy().connection.value?.token)
        assertEquals("fixture-bearer", f.registry.capture().records.single().connection?.token)
    }

    @Test fun missingIncarnationAndEmptyInstallRemainDistinct() {
        Fixture().use { f ->
            f.seedMissingIncarnation()
            assertTrue(f.coordinator().run() is StartupMigrationState.Ready)
            val record = f.registry.capture().records.single()
            assertNull(record.credentialIncarnationId)
            assertTrue(f.observedSources.all { it.importedServerId == record.serverId && it.importedRoute == null && it.originalIncarnation == null })
        }
        Fixture().use { f ->
            assertTrue(f.coordinator().run() is StartupMigrationState.Ready)
            assertTrue(f.registry.capture().records.isEmpty())
            assertEquals(com.lateapex.collie.domain.DashboardSelection.AllServers, f.navigation.capture().selection)
            assertTrue(f.navigation.capture().scopes.isEmpty())
        }
    }

    @Test fun completedImportDoesNotInferIdentityFromLaterRegistryEdits() = Fixture().use { f ->
        f.seed()
        assertTrue(f.coordinator().run() is StartupMigrationState.Ready)
        val original = f.registry.capture().records.single()
        f.registry.updateMetadata(original.serverId, patch = ServerMetadataPatch(friendlyName = FieldUpdate.Set("renamed")))
        val another = com.lateapex.collie.domain.SavedServer(com.lateapex.collie.domain.ServerId.random(), "another",
            Connection(f.validator.requireValid("https://another.example/"), "other phone", "other-fixture-token"))
        f.registry.insert(another)
        val calls = f.observedSources.size
        assertTrue(f.coordinator(legacy = f.newLegacy()).run() is StartupMigrationState.Ready)
        assertEquals(calls, f.observedSources.size)
        assertEquals(2, f.registry.capture().records.size)
        assertEquals(original.serverId, (f.navigation.capture().selection as com.lateapex.collie.domain.DashboardSelection.OneServer).serverId)
    }

    @Test fun corruptNavigationNeverResurrectsAlreadyRetiredLegacyCredentials() = Fixture().use { f ->
        f.seed()
        assertTrue(f.coordinator().run() is StartupMigrationState.Ready)
        File(f.context.noBackupFilesDir, "dashboard-navigation-v1").writeText("unreadable")
        assertTrue(f.coordinator(legacy = f.newLegacy()).run() is StartupMigrationState.RecoveryRequired)
        assertNull(f.newLegacy().connection.value)
        assertEquals(1, f.registry.capture().records.size)
    }

    private class Fixture : AutoCloseable {
        private val base = ApplicationProvider.getApplicationContext<Context>()
        private val directory = File(base.noBackupFilesDir, "startup-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) { override fun getNoBackupFilesDir(): File = directory }
        val validator = OriginValidator()
        private val json = Json { encodeDefaults = true; explicitNulls = false }
        private val sourcePrefs = base.getSharedPreferences("startup-source-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        private val registryPrefs = base.getSharedPreferences("startup-registry-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        private val cipher = ChangingCipher()
        var legacy = newLegacy()
        val registry = EncryptedServerRegistryStore(context, cipher, json, validator, registryPrefs)
        val navigation = DashboardNavigationStore(context, cipher)
        val observedSources = mutableListOf<StartupMigrationSource>()
        fun seed() { legacy.save(Connection(validator.requireValid("https://original.example/mount/"), "fixture phone", "fixture-bearer")) }
        fun seedMissingIncarnation() {
            val clear = """{"origin":"https://original.example/mount/","label":"fixture phone","token":"fixture-bearer"}""".encodeToByteArray()
            val envelope = cipher.encrypt(clear)
            val raw = """{"version":1,"iv":"${android.util.Base64.encodeToString(envelope.iv, android.util.Base64.NO_WRAP)}","ciphertext":"${android.util.Base64.encodeToString(envelope.ciphertext, android.util.Base64.NO_WRAP)}"}"""
            sourcePrefs.edit().putString(EncryptedConnectionStore.RECORD, raw).commit()
            legacy = newLegacy()
        }
        fun newLegacy() = EncryptedConnectionStore(context, cipher, json, validator, sourcePrefs)
        fun steps(): List<StartupMigrationStep> = StartupMigrationCoordinator.REQUIRED_STEP_IDS.map { id ->
            StartupMigrationStep(id) { source ->
                observedSources += source
                val file = VerifiedEncryptedStateFile(context, "fixture-$id", cipher, StartupMigrationStepReceipt.serializer()) { check(it.stepId == id) }
                val receipt = StartupMigrationStepReceipt(id, 0, 0, source.sourceProof.envelopeDigest,
                    migrationDigest(source.migrationId, source.importedServerId?.value.orEmpty(), source.originalIncarnation.orEmpty()))
                val current = file.read()
                check(current == null || current == receipt)
                if (current == null) file.write(receipt)
                StartupMigrationStepResult.Reconciled(requireNotNull(file.read()))
            }
        }
        fun coordinator(steps: List<StartupMigrationStep> = steps(), legacy: EncryptedConnectionStore = this.legacy) =
            StartupMigrationCoordinator(context, legacy, registry, navigation, { Scope("host", "session") }, steps, cipher)
        override fun close() { directory.deleteRecursively(); sourcePrefs.edit().clear().commit(); registryPrefs.edit().clear().commit() }
    }
    private class ChangingCipher : SecretCipher {
        private var nonce = 0
        override fun encrypt(plaintext: ByteArray): CipherEnvelope = CipherEnvelope(ByteArray(12) { (++nonce).toByte() }, plaintext.map { (it.toInt() xor 0x73).toByte() }.toByteArray())
        override fun decrypt(envelope: CipherEnvelope): ByteArray = envelope.ciphertext.map { (it.toInt() xor 0x73).toByte() }.toByteArray()
    }
}
