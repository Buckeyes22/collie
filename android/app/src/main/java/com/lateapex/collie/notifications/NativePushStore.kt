package com.lateapex.collie.notifications

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
internal data class PushEnrollment(
    val instance: String, val origin: String, val incarnation: String, val credentialHash: String,
    val endpoint: String? = null, val p256dh: String? = null, val auth: String? = null,
    val registrationId: String? = null, val signingPublicKey: String? = null,
    val bindingId: String? = null, val bindingRevision: Long? = null,
    val sequences: Map<String, Long> = emptyMap(), val retired: Boolean = false,
) { override fun toString() = "PushEnrollment(enrolled=${registrationId != null}, retired=$retired)" }

/** Minimal receiver boundary; implementations may bind lookup to one immutable saved-server owner. */
internal interface NativePushEnrollmentStore {
    fun read(): PushEnrollment?
    fun write(state: PushEnrollment)
    fun compareAndSet(expected: PushEnrollment, replacement: PushEnrollment): Boolean
}

internal data class LegacyPushMigrationCapture(
    val enrollment: PushEnrollment?,
    val retirements: List<com.lateapex.collie.auth.ProxyBindingRetirement>,
    val digest: String,
)

/** Push endpoint/auth-secret, owner witness and replay watermarks share one encrypted commit. */
internal class NativePushStore(context: Context, private val cipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.push.v1")) : NativePushEnrollmentStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "native-push-v1"))
    private val retirements = AtomicFile(File(context.noBackupFilesDir, "native-push-retirements-v1"))
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    override fun read(): PushEnrollment? = synchronized(LEGACY_LOCK) {
        if (!file.baseFile.exists()) return@synchronized null
        runCatching {
            val bytes = file.openRead().use { it.readNBytes(128 * 1024 + 1) }
            require(bytes.size in 14..128 * 1024)
            val plaintext = cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size)))
            json.decodeFromString<PushEnrollment>(plaintext.decodeToString())
        }.getOrNull()
    }
    override fun write(state: PushEnrollment) = synchronized(LEGACY_LOCK) {
        require(state.sequences.size <= 128)
        val envelope = cipher.encrypt(json.encodeToString(PushEnrollment.serializer(), state).encodeToByteArray())
        val stream = file.startWrite()
        try { stream.write(envelope.iv); stream.write(envelope.ciphertext); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }
    override fun compareAndSet(expected: PushEnrollment, replacement: PushEnrollment): Boolean = synchronized(LEGACY_LOCK) {
        if (read() != expected) return@synchronized false
        write(replacement)
        true
    }
    fun commitRetirement(event: com.lateapex.collie.auth.ProxyBindingRetirement) = synchronized(LEGACY_LOCK) {
        val old = if (retirements.baseFile.exists()) {
            val bytes = retirements.openRead().use { it.readNBytes(64 * 1024 + 1) }
            require(bytes.size in 14..64 * 1024)
            json.decodeFromString<List<com.lateapex.collie.auth.ProxyBindingRetirement>>(
                cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size))).decodeToString())
        } else emptyList()
        if (event in old) return@synchronized
        require(old.size < 128) { "Legacy push retirement history is full" }
        val rows = old + event
        val sealed = cipher.encrypt(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(com.lateapex.collie.auth.ProxyBindingRetirement.serializer()), rows).encodeToByteArray())
        val stream = retirements.startWrite()
        try { stream.write(sealed.iv); stream.write(sealed.ciphertext); retirements.finishWrite(stream) }
        catch (e: Exception) { retirements.failWrite(stream); throw e }
    }
    /** Deletes only a strictly decoded exact private-source duplicate. Untagged outbox stays inert. */
    internal fun retireLegacyExact(origin: String, incarnation: String?, credentialHash: String): Boolean = synchronized(LEGACY_LOCK) {
        try {
            val original = captureForMigration()
            val enrollment = original.enrollment ?: return@synchronized true
            if (enrollment.origin != origin || enrollment.incarnation != incarnation || enrollment.credentialHash != credentialHash) {
                return@synchronized true // independently owned successor/unprovable source is quarantined, never erased
            }
            if (captureForMigration().digest != original.digest) return@synchronized false
            file.delete()
            !file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() && !File(file.baseFile.path + ".new").exists()
        } catch (_: Exception) { false }
    }

    fun newInstance(): String = UUID.randomUUID().toString()
    /** Strict migration read: unreadable encrypted bytes are not a missing enrollment. */
    internal fun captureForMigration(): LegacyPushMigrationCapture = synchronized(LEGACY_LOCK) {
        fun bytes(source: AtomicFile, limit: Int): ByteArray? {
            if (!source.baseFile.exists() && !File(source.baseFile.path + ".bak").exists()) return null
            return source.openRead().use { it.readNBytes(limit + 1) }.also { require(it.size in 14..limit) }
        }
        fun clear(raw: ByteArray): String = cipher.decrypt(CipherEnvelope(raw.copyOfRange(0, 12), raw.copyOfRange(12, raw.size)))
            .decodeToString(throwOnInvalidSequence = true)
        val enrollmentRaw = bytes(file, 128 * 1024)
        val retirementRaw = bytes(retirements, 64 * 1024)
        val enrollment = enrollmentRaw?.let { json.decodeFromString<PushEnrollment>(clear(it)) }
        val retired = retirementRaw?.let { json.decodeFromString<List<com.lateapex.collie.auth.ProxyBindingRetirement>>(clear(it)) }.orEmpty()
        require(retired.size <= 128 && retired.distinct().size == retired.size)
        LegacyPushMigrationCapture(enrollment, retired, com.lateapex.collie.data.migrationDigest("legacy-push-source-v1",
            enrollmentRaw?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: "absent",
            retirementRaw?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: "absent"))
    }
    companion object {
        private val LEGACY_LOCK = Any()
        fun decode64(value: String): ByteArray = Base64.decode(value, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
