package com.lateapex.collie.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.network.OriginValidator
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Durable custody witness. Its diagnostic form never prints ID, origin, label or bearer. */
data class CommittedConnectionSnapshot(val revision: Long, val incarnationId: String?, val connection: Connection?) {
    override fun toString(): String = "CommittedConnectionSnapshot(revision=$revision, connected=${connection != null})"
}

interface ConnectionStore {
    val connection: StateFlow<Connection?>
    fun save(connection: Connection)
    fun clear()
    /** Atomic, durable replacement of this exact credential incarnation. No check/save fallback. */
    fun compareAndSet(expected: Connection, replacement: Connection): Boolean = false
    /** Null means an unsupported test store, distinct from a supported legacy record without ID. */
    fun captureCommitted(): CommittedConnectionSnapshot? = null
    fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable = AutoCloseable { }
    fun compareAndSet(expected: CommittedConnectionSnapshot, replacement: Connection?): Boolean = false
}

/** Process-wide bounded notification delivery; no Android Looper is needed by the store. */
private object ConnectionPublisher {
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "collie-connection-publisher").apply { isDaemon = true }
    }
}

data class CipherEnvelope(val iv: ByteArray, val ciphertext: ByteArray)

interface SecretCipher {
    fun encrypt(plaintext: ByteArray): CipherEnvelope
    fun decrypt(envelope: CipherEnvelope): ByteArray
}

/** AES/GCM whose non-exportable key lives in Android Keystore. */
class AndroidKeystoreCipher(
    private val alias: String = KEY_ALIAS,
    private val associatedData: ByteArray = alias.encodeToByteArray(),
) : SecretCipher {
    override fun encrypt(plaintext: ByteArray): CipherEnvelope {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(associatedData)
        return CipherEnvelope(cipher.iv, cipher.doFinal(plaintext))
    }

    override fun decrypt(envelope: CipherEnvelope): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, envelope.iv))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(envelope.ciphertext)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "com.lateapex.collie.connection.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}

/**
 * Persists one encrypted connection envelope. Origin, label, and token are encrypted together so a
 * filesystem copy reveals neither credentials nor private-network metadata.
 */
@SuppressLint("ApplySharedPref", "UseKtx")
class EncryptedConnectionStore(
    context: Context,
    private val cipher: SecretCipher,
    private val json: Json,
    private val originValidator: OriginValidator,
    preferencesOverride: SharedPreferences? = null,
) : ConnectionStore {
    private val preferences: SharedPreferences =
        preferencesOverride ?: context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val persistenceLock = synchronized(migrationLocks) {
        migrationLocks.getOrPut(preferences) { Any() }
    }
    private var committedRaw: String? = preferences.getString(RECORD, null)
    private var migrationSourceUnreadable = false
    private val current = AtomicReference(read())
    private val committedObservers = java.util.concurrent.CopyOnWriteArrayList<(CommittedConnectionSnapshot) -> Unit>()
    private val notifications = MutableStateFlow(current.get())
    private val publicationScheduled = AtomicBoolean(false)
    /** Runs on the single publisher, outside all mutation locks; no-op in production. */
    @Volatile internal var beforePublicationForTesting: () -> Unit = {}

    // Durable ownership and notification delivery are distinct. Callers never borrow a stale
    // emitted value for admission: value/replayCache always project the committed incarnation.
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val connection: StateFlow<Connection?> = object : StateFlow<Connection?> {
        override val value: Connection? get() = current.get().connection
        override val replayCache: List<Connection?> get() = listOf(value)

        @OptIn(InternalCoroutinesApi::class)
        override suspend fun collect(collector: FlowCollector<Connection?>): Nothing {
            var seenRevision = -1L
            var initialized = false
            var emitted: Connection? = null
            return notifications.collect(object : FlowCollector<CommittedConnectionSnapshot> {
                override suspend fun emit(value: CommittedConnectionSnapshot) {
                    val latest = current.get()
                    if (latest.revision > seenRevision) {
                        seenRevision = latest.revision
                        if (!initialized || emitted != latest.connection) {
                            initialized = true
                            emitted = latest.connection
                            collector.emit(latest.connection)
                        }
                    }
                }
            })
        }
    }

    override fun captureCommitted(): CommittedConnectionSnapshot = current.get()

    override fun observeCommitted(observer: (CommittedConnectionSnapshot) -> Unit): AutoCloseable {
        committedObservers += observer
        schedulePublication()
        return AutoCloseable { committedObservers -= observer }
    }

    override fun save(connection: Connection) {
        synchronized(persistenceLock) { commitLocked(connection) }
        schedulePublication()
    }

    /** Compatibility only. Production lifecycle callers must supply their originally captured snapshot. */
    override fun compareAndSet(expected: Connection, replacement: Connection): Boolean {
        val snapshot = captureCommitted()
        return snapshot.connection === expected && compareAndSet(snapshot, replacement)
    }

    override fun compareAndSet(expected: CommittedConnectionSnapshot, replacement: Connection?): Boolean {
        val changed = synchronized(persistenceLock) {
            val actual = current.get()
            if (actual.revision != expected.revision || actual.incarnationId != expected.incarnationId ||
                actual.connection !== expected.connection || preferences.getString(RECORD, null) != committedRaw) false
            else { commitLocked(replacement); true }
        }
        if (changed) schedulePublication()
        return changed
    }

    /** Called only under persistenceLock. No observer or external ACK runs in this transaction. */
    private fun commitLocked(connection: Connection?) {
        // Unconditional save/clear must not let a stale handle overwrite another handle's commit,
        // including during rollback after an ambiguous preference ACK.
        check(preferences.getString(RECORD, null) == committedRaw) { "Encrypted Collie connection source changed" }
        val prior = current.get()
        val revision = Math.addExact(prior.revision, 1L)
        val id = if (connection == null) null
            else prior.incarnationId?.takeIf { prior.connection === connection } ?: java.util.UUID.randomUUID().toString()
        val priorRaw = committedRaw
        val intendedRaw = connection?.let { encodeConnection(it, id!!) }
        try {
            val editor = preferences.edit()
            if (intendedRaw == null) editor.remove(RECORD) else editor.putString(RECORD, intendedRaw)
            check(editor.commit()) { "Unable to persist encrypted Collie connection" }
            check(preferences.getString(RECORD, null) == intendedRaw) { "Encrypted Collie connection read-back failed" }
        } catch (failure: Exception) {
            // A false/throwing commit can already have changed SharedPreferences memory. Restore
            // only this failed candidate, never an independently changed successor envelope.
            runCatching {
                if (preferences.getString(RECORD, null) == intendedRaw && intendedRaw != priorRaw) {
                    val rollback = preferences.edit()
                    if (priorRaw == null) rollback.remove(RECORD) else rollback.putString(RECORD, priorRaw)
                    rollback.commit()
                }
            }
            // No ACK publishes a new snapshot. A deliberate retry still requires a fresh commit;
            // failed rollback that leaves different bytes remains fenced by the existing raw CAS.
            throw failure
        }
        // Failed encryption/persistence leaves the original complete committed witness unchanged.
        committedRaw = intendedRaw
        migrationSourceUnreadable = false
        current.set(CommittedConnectionSnapshot(revision, id, connection))
    }

    /** Exact encrypted source identity survives restart; the process revision/object does not. */
    internal fun captureForMigration(expected: LegacyMigrationSourceProof? = null): LegacyMigrationCapture = synchronized(persistenceLock) {
        check(!migrationSourceUnreadable) { "Legacy connection requires storage recovery" }
        val raw = preferences.getString(RECORD, null)
        check(raw == committedRaw) { "Legacy connection source changed outside this committed handle" }
        val snapshot = current.get()
        val proof = LegacyMigrationSourceProof.of(raw, snapshot)
        check(expected == null || proof == expected) { "Legacy migration source has changed" }
        LegacyMigrationCapture(snapshot, proof)
    }

    /** Reacquire the real current snapshot only after checking durable original-envelope proof. */
    internal fun clearMigrationSource(expected: LegacyMigrationSourceProof): LegacyMigrationCleanup {
        val result = synchronized(persistenceLock) {
            val raw = preferences.getString(RECORD, null)
            check(!migrationSourceUnreadable && raw == committedRaw) { "Legacy connection requires storage recovery" }
            if (raw == null && current.get().connection == null) LegacyMigrationCleanup.AlreadyAbsent
            else if (LegacyMigrationSourceProof.of(raw, current.get()) != expected) LegacyMigrationCleanup.SourceChanged
            else {
                commitLocked(null)
                check(preferences.getString(RECORD, null) == null) { "Legacy cleanup read-back failed" }
                LegacyMigrationCleanup.Cleared
            }
        }
        if (result == LegacyMigrationCleanup.Cleared) schedulePublication()
        return result
    }

    private fun encodeConnection(connection: Connection, incarnationId: String): String {
        require(connection.label.isNotBlank() && connection.label.length <= MAX_LABEL_CHARS)
        val clear = json.encodeToString(
            StoredConnection.serializer(),
            StoredConnection(connection.origin.value, connection.label, connection.token, incarnationId),
        ).encodeToByteArray()
        val envelope = cipher.encrypt(clear)
        val encoded = json.encodeToString(
            StoredEnvelope.serializer(),
            StoredEnvelope(
                version = ENVELOPE_VERSION,
                iv = Base64.encodeToString(envelope.iv, Base64.NO_WRAP),
                ciphertext = Base64.encodeToString(envelope.ciphertext, Base64.NO_WRAP),
            ),
        )
        return encoded
    }

    override fun clear() {
        synchronized(persistenceLock) { commitLocked(null) }
        schedulePublication()
    }

    private fun schedulePublication() {
        if (publicationScheduled.compareAndSet(false, true)) {
            // Always enqueue, even for Main.immediate callers and repository CAS under admission.
            // One shared publisher and at most one queued drain per store bound the work. Releasing
            // the flag before reading current prevents lost wakeups; sequential drains and collector
            // revision checks prevent an obsolete notification from republishing an older owner.
            ConnectionPublisher.executor.execute {
                publicationScheduled.set(false)
                beforePublicationForTesting()
                notifications.value = current.get()
                // Coalescing is safe because authority compares the durable ID, never the emitted
                // Connection reference. Read latest for each observer; no stale callback clears B.
                committedObservers.forEach { observer -> runCatching { observer(current.get()) } }
            }
        }
    }

    private fun read(): CommittedConnectionSnapshot {
        val encoded = committedRaw ?: return CommittedConnectionSnapshot(0, null, null)
        return try {
            val stored = json.decodeFromString(StoredEnvelope.serializer(), encoded)
            require(stored.version == ENVELOPE_VERSION)
            val plaintext = cipher.decrypt(
                CipherEnvelope(
                    Base64.decode(stored.iv, Base64.NO_WRAP),
                    Base64.decode(stored.ciphertext, Base64.NO_WRAP),
                ),
            )
            val record = json.decodeFromString(StoredConnection.serializer(), plaintext.decodeToString())
            require(record.label.isNotBlank() && record.label.length <= MAX_LABEL_CHARS)
            require(record.incarnationId == null || record.incarnationId.matches(INCARNATION_ID))
            // A legacy record stays identifiable as missing custody; do not mint read authority.
            CommittedConnectionSnapshot(0, record.incarnationId,
                Connection(originValidator.requireValid(record.origin), record.label, record.token))
        } catch (_: Exception) {
            // Preserve original bytes for explicit storage recovery. Startup migration must not
            // mistake an unreadable credential for a genuinely empty installation.
            migrationSourceUnreadable = true
            CommittedConnectionSnapshot(0, null, null)
        }
    }

    @Serializable
    private data class StoredEnvelope(
        val version: Int,
        val iv: String,
        val ciphertext: String,
    )

    @Serializable
    private data class StoredConnection(
        val origin: String,
        val label: String,
        val token: String? = null,
        val incarnationId: String? = null,
    )

    companion object {
        private val migrationLocks = java.util.IdentityHashMap<SharedPreferences, Any>()
        internal const val PREFERENCES = "collie_connection"
        internal const val RECORD = "encrypted_record"
        private const val ENVELOPE_VERSION = 1
        private const val MAX_LABEL_CHARS = 80
        private val INCARNATION_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
