package com.lateapex.collie.notifications

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.data.*
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.OriginValidator
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NativePushStartupMigrationTest {
    @Test fun exactEnrollmentWatermarksAndRetirementCommitWithIdempotentProof() = Fixture().use { f ->
        val original = f.enrollment()
        f.legacy.write(original)
        f.legacy.commitRetirement(ProxyBindingRetirement(original.bindingId!!, original.bindingRevision!!))
        val capture = f.legacy.captureForMigration()
        val result = f.registry.reconcileStartupMigration(f.source(), capture) as StartupMigrationStepResult.Reconciled
        assertEquals(2, result.receipt.mappedCount)
        val mapped = f.registry.read(f.owner())!!
        assertTrue(mapped.retired)
        assertNull(mapped.endpoint)
        assertNull(mapped.auth)
        assertEquals(original.sequences, mapped.sequences)
        assertEquals(original.sequences, f.registry.registrationWatermarks(f.owner(), original.instance, original.registrationId!!))
        assertEquals(1, f.registry.pendingRetirements().size)
        assertEquals(result, f.registry.reconcileStartupMigration(f.source(), capture))
        assertEquals(original, f.legacy.read()) // No source deletion or remote action.
    }

    @Test fun absentIncarnationQuarantinesEnrollmentAndOwnerlessOutbox() = Fixture().use { f ->
        f.legacy.write(f.enrollment())
        f.legacy.commitRetirement(ProxyBindingRetirement("different_binding_01", 9))
        val result = f.registry.reconcileStartupMigration(f.source(null), f.legacy.captureForMigration()) as StartupMigrationStepResult.Reconciled
        assertEquals(0, result.receipt.mappedCount)
        assertEquals(2, result.receipt.quarantinedCount)
        assertTrue(f.registry.enrollments().isEmpty())
        assertTrue(f.registry.pendingRetirements().isEmpty())
        assertNotNull(f.legacy.read())
    }

    @Test fun replaySourceChangeAfterCommitIsRecoveryRatherThanFreshImport() = Fixture().use { f ->
        f.legacy.write(f.enrollment())
        val original = f.legacy.captureForMigration()
        f.registry.reconcileStartupMigration(f.source(), original)
        f.legacy.write(f.enrollment().copy(sequences = mapOf("pane" to 99L)))
        assertTrue(runCatching { f.registry.reconcileStartupMigration(f.source(), f.legacy.captureForMigration()) }.isFailure)
        assertEquals(mapOf("pane" to 42L), f.registry.read(f.owner())!!.sequences)
    }

    @Test fun unreadableLegacyBytesCannotBeClassifiedAsNoEnrollment() = Fixture().use { f ->
        File(f.context.noBackupFilesDir, "native-push-v1").writeText("bad")
        assertNull(f.legacy.read()) // Compatibility read remains permissive.
        assertTrue(runCatching { f.legacy.captureForMigration() }.isFailure)
        assertEquals("bad", File(f.context.noBackupFilesDir, "native-push-v1").readText())
    }

    private class Fixture : AutoCloseable {
        private val base = ApplicationProvider.getApplicationContext<Context>()
        private val directory = File(base.noBackupFilesDir, "push-startup-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) { override fun getNoBackupFilesDir(): File = directory }
        private val cipher = object : SecretCipher {
            override fun encrypt(plaintext: ByteArray) = CipherEnvelope(ByteArray(12) { 7 }, plaintext.map { (it.toInt() xor 0x53).toByte() }.toByteArray())
            override fun decrypt(envelope: CipherEnvelope) = envelope.ciphertext.map { (it.toInt() xor 0x53).toByte() }.toByteArray()
        }
        val legacy = NativePushStore(context, cipher)
        val registry = NativePushRegistry(context, cipher)
        private val id = ServerId.random()
        private val incarnation = UUID.randomUUID().toString()
        private val connection = Connection(OriginValidator().requireValid("https://push.example/mount/"), "fixture phone", "fixture-token")
        private val hash = MessageDigest.getInstance("SHA-256").digest((connection.origin.value + "\u0000" + connection.token).encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        private val migrationId = UUID.randomUUID().toString()
        fun owner() = NativePushOwner(id, incarnation, connection.origin.value, hash)
        fun enrollment() = PushEnrollment("fixture-instance", connection.origin.value, incarnation, hash,
            endpoint = "https://distributor.example/endpoint", p256dh = "fixture-key", auth = "fixture-auth",
            registrationId = "registration_fixture_01", signingPublicKey = "fixture-signing-key",
            bindingId = "binding_fixture_01", bindingRevision = 2, sequences = mapOf("pane" to 42L))
        fun source(inc: String? = incarnation) = StartupMigrationSource(migrationId, id,
            ScopedCustodyOwner(connection.origin.value, connection.origin.value, "a".repeat(64)), inc, connection,
            LegacyMigrationSourceProof("b".repeat(64), "c".repeat(64), inc), Scope())
        override fun close() { directory.deleteRecursively() }
    }
}
