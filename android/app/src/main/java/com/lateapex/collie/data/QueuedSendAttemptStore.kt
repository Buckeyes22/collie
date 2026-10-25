package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Opaque action receipt persisted before a queued-send POST can leave the phone. */
interface QueuedSendAttemptStore {
    fun wasAttempted(actionIdentity: String): Boolean
    /** Records a new authoritative action identity and retires an older one for this pane. */
    fun observe(paneIdentity: String, actionIdentity: String): Boolean
    /** Durable, synchronous latch. False means storage is full or failed closed. */
    fun recordBeforeDispatch(paneIdentity: String, actionIdentity: String): Boolean
    fun recordOutcome(actionIdentity: String, outcome: String)
}

/** Test/partial-host fallback that never authorizes a write without encrypted application custody. */
object UnavailableQueuedSendAttemptStore : QueuedSendAttemptStore {
    override fun wasAttempted(actionIdentity: String): Boolean = true
    override fun observe(paneIdentity: String, actionIdentity: String): Boolean = false
    override fun recordBeforeDispatch(paneIdentity: String, actionIdentity: String): Boolean = false
    override fun recordOutcome(actionIdentity: String, outcome: String) = Unit
}

/**
 * Encrypted bounded custody for queued-send identity/outcome metadata only.
 * No transcript text, keys, or credentials are stored. Saved-server provenance stays encrypted.
 */
class EncryptedQueuedSendAttemptStore(
    context: Context,
    private val cipher: SecretCipher,
    private val json: Json,
) : QueuedSendAttemptStore {
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    @Volatile internal var returnFalseAfterNextStoredCommitForTesting: Boolean = false

    internal fun startupMigrationStep() = StartupMigrationStep("queued-send", ::reconcileLegacyExact)

    /** Old raw action digests have no authenticated owner/incarnation. Keep each one as a
     * phone-wide duplicate barrier and persist a durable quarantine receipt without assigning it. */
    @Synchronized
    internal fun reconcileLegacyExact(source: StartupMigrationSource): StartupMigrationStepResult {
        if (source.sourceProof.incarnation != source.originalIncarnation ||
            (source.importedServerId == null) != (source.originalOwner == null)) return StartupMigrationStepResult.Unavailable
        val current = readStored()
        val oldRows = stableAttempts(current.records.filter { it.routeHash == null })
        val routedRows = stableAttempts(current.records.filter { it.routeHash != null })
        val sourceDigest = migrationDigest("queued-send-source-v1", source.sourceProof.envelopeDigest,
            json.encodeToString(StoredAttempts.serializer(), StoredAttempts(oldRows)))
        val targetDigest = migrationDigest("queued-send-target-v1", json.encodeToString(StoredAttempts.serializer(), StoredAttempts(routedRows)))
        val receipt = QueuedSendMigration(source.migrationId, source.sourceProof.envelopeDigest,
            source.originalOwner, source.originalIncarnation, sourceDigest, targetDigest, oldRows.size)
        val prior = current.migrations.firstOrNull { it.migrationId == source.migrationId }
        if (prior != null) {
            if (prior != receipt || current.migrations.count { it.migrationId == source.migrationId } != 1 ||
                oldRows.size != prior.quarantinedCount) return StartupMigrationStepResult.Unavailable
            // A previous commit may have changed SharedPreferences' visible memory before
            // returning false. Re-commit the exact encrypted journal and read it back before
            // treating that in-memory receipt as durable proof.
            if (!writeStored(current) || readStored() != current) return StartupMigrationStepResult.Unavailable
            return StartupMigrationStepResult.Reconciled(prior.stepReceipt())
        }
        val next = current.copy(migrations = current.migrations + receipt)
        if (!writeStored(next)) return StartupMigrationStepResult.Unavailable
        if (readStored() != next) return StartupMigrationStepResult.Unavailable
        return StartupMigrationStepResult.Reconciled(receipt.stepReceipt())
    }

    @Synchronized
    override fun wasAttempted(actionIdentity: String): Boolean = read().any { it.routeHash == null && it.action == actionIdentity }

    @Synchronized
    override fun observe(paneIdentity: String, actionIdentity: String): Boolean {
        if (!isDigest(paneIdentity) || !isDigest(actionIdentity)) return false
        val current = read().toMutableList()
        val same = current.any { it.routeHash == null && it.pane == paneIdentity && it.action == actionIdentity }
        if (!same) {
            current.removeAll { it.routeHash == null && it.pane == paneIdentity }
            if (!write(current)) return false
        }
        return true
    }

    @Synchronized
    override fun recordBeforeDispatch(paneIdentity: String, actionIdentity: String): Boolean {
        if (!isDigest(paneIdentity) || !isDigest(actionIdentity)) return false
        val current = read().toMutableList()
        if (current.any { it.routeHash == null && it.action == actionIdentity }) return false
        current.removeAll { it.routeHash == null && it.pane == paneIdentity }
        // Uncertain attempts are never evicted to make room for a newer request.
        if (current.size >= MAX_RECORDS) return false
        current += Attempt(paneIdentity, actionIdentity, OUTCOME_UNKNOWN)
        return write(current)
    }

    @Synchronized
    override fun recordOutcome(actionIdentity: String, outcome: String) {
        if (!isDigest(actionIdentity) || outcome !in OUTCOMES) return
        val current = read().map { record ->
            if (record.routeHash == null && record.action == actionIdentity) record.copy(outcome = outcome) else record
        }
        write(current)
    }

    /** Route-bound latch. A legacy raw action digest remains a duplicate barrier for every route. */
    @Synchronized
    fun recordBeforeDispatch(route: SavedServerCustodyRoute, paneIdentity: String, originalActionIdentity: String): Boolean {
        if (!isDigest(paneIdentity) || !isDigest(originalActionIdentity)) return false
        val current = read().toMutableList()
        if (conflictingRoute(current, route)) return false
        if (current.any { it.routeHash == null && it.action == originalActionIdentity ||
                it.savedServerRoute == route && it.originalAction == originalActionIdentity }) return false
        val action = routedDigest("queued-send-action-v1", route, originalActionIdentity)
        val pane = routedDigest("queued-send-pane-v1", route, paneIdentity)
        current.removeAll { it.savedServerRoute == route && it.originalPane == paneIdentity }
        // The 64-row phone-wide limit is shared with untagged legacy evidence.
        if (current.size >= MAX_RECORDS) return false
        current += Attempt(pane, action, OUTCOME_UNKNOWN, route.routeHash, originalActionIdentity, paneIdentity, route)
        return write(current)
    }

    @Synchronized
    fun wasAttempted(route: SavedServerCustodyRoute, originalActionIdentity: String): Boolean {
        if (!isDigest(originalActionIdentity)) return true
        val current = read()
        return conflictingRoute(current, route) || current.any { it.routeHash == null && it.action == originalActionIdentity ||
            it.savedServerRoute == route && it.originalAction == originalActionIdentity }
    }

    @Synchronized
    fun recordOutcome(route: SavedServerCustodyRoute, originalActionIdentity: String, outcome: String) {
        if (!isDigest(originalActionIdentity) || outcome !in OUTCOMES) return
        val current = read()
        if (conflictingRoute(current, route)) return
        write(current.map { row ->
            if (row.savedServerRoute == route && row.originalAction == originalActionIdentity) row.copy(outcome = outcome) else row
        })
    }

    /** Exact routed attempt metadata remains a duplicate barrier; never erase legacy digests. */
    @Synchronized internal fun quarantineSavedServer(route: SavedServerCustodyRoute): Boolean = try {
        val prior = readStored()
        val next = prior.copy(records = prior.records.map { if (it.savedServerRoute == route) it.copy(outcome = OUTCOME_UNKNOWN) else it })
        writeStored(next) && readStored() == next
    } catch (_: Exception) { false }

    /** A conflicting original owner cannot use the same saved ID/incarnation as a fresh namespace. */
    private fun conflictingRoute(records: List<Attempt>, route: SavedServerCustodyRoute): Boolean =
        records.any { it.routeHash == route.routeHash && it.savedServerRoute != route }

    private fun read(): List<Attempt> = readStored().records

    private fun readStored(): StoredAttempts {
        val encoded = preferences.getString(RECORD, null) ?: return StoredAttempts(emptyList())
        return try {
            val envelope = json.decodeFromString(StoredEnvelope.serializer(), encoded)
            require(envelope.version == VERSION)
            val clear = cipher.decrypt(
                CipherEnvelope(
                    Base64.decode(envelope.iv, Base64.NO_WRAP),
                    Base64.decode(envelope.ciphertext, Base64.NO_WRAP),
                ),
            )
            val stored = json.decodeFromString(StoredAttempts.serializer(), clear.decodeToString())
            val records = stored.records
            require(records.size <= MAX_RECORDS && records.all {
                isDigest(it.pane) && isDigest(it.action) && it.outcome in OUTCOMES &&
                    (it.routeHash == null && it.originalAction == null && it.originalPane == null && it.savedServerRoute == null ||
                        it.routeHash?.let(::isDigest) == true && it.originalAction?.let(::isDigest) == true && it.originalPane?.let(::isDigest) == true &&
                        it.savedServerRoute?.routeHash == it.routeHash && it.savedServerRoute != null &&
                        it.action == routedDigest("queued-send-action-v1", it.savedServerRoute, requireNotNull(it.originalAction)) &&
                        it.pane == routedDigest("queued-send-pane-v1", it.savedServerRoute, requireNotNull(it.originalPane)))
            })
            require(stored.migrations.size <= MAX_MIGRATIONS && stored.migrations.distinctBy { it.migrationId }.size == stored.migrations.size &&
                stored.migrations.all(::validMigration))
            stored
        } catch (_: Exception) {
            // A damaged latch must never make an old queued action eligible again.
            throw IllegalStateException("Unable to read encrypted queued-send action custody")
        }
    }

    private fun write(records: List<Attempt>): Boolean = writeStored(readStored().copy(records = records))

    private fun writeStored(stored: StoredAttempts): Boolean = try {
        require(stored.records.size <= MAX_RECORDS && stored.migrations.size <= MAX_MIGRATIONS)
        val encrypted = cipher.encrypt(json.encodeToString(StoredAttempts.serializer(), stored).encodeToByteArray())
        val encoded = json.encodeToString(
            StoredEnvelope.serializer(),
            StoredEnvelope(VERSION, Base64.encodeToString(encrypted.iv, Base64.NO_WRAP), Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP)),
        )
        val committed = preferences.edit().putString(RECORD, encoded).commit()
        if (!committed) false
        else if (returnFalseAfterNextStoredCommitForTesting) {
            returnFalseAfterNextStoredCommitForTesting = false
            false
        } else true
    } catch (_: Exception) {
        false
    }

    @Serializable
    private data class Attempt(
        val pane: String, val action: String, val outcome: String,
        val routeHash: String? = null, val originalAction: String? = null, val originalPane: String? = null,
        val savedServerRoute: SavedServerCustodyRoute? = null,
    )

    @Serializable
    private data class StoredAttempts(val records: List<Attempt>, val migrations: List<QueuedSendMigration> = emptyList())

    @Serializable
    private data class QueuedSendMigration(
        val migrationId: String, val sourceEnvelopeDigest: String, val originalOwner: ScopedCustodyOwner?,
        val originalIncarnation: String?, val sourceDigest: String, val targetDigest: String, val quarantinedCount: Int,
    ) {
        fun stepReceipt() = StartupMigrationStepReceipt("queued-send", 0, quarantinedCount, sourceDigest,
            migrationDigest("queued-send-receipt-v1", migrationId, sourceEnvelopeDigest, targetDigest))
    }

    private fun stableAttempts(records: List<Attempt>): List<Attempt> =
        records.sortedWith(compareBy<Attempt> { it.routeHash.orEmpty() }.thenBy { it.pane }.thenBy { it.action })

    private fun validMigration(value: QueuedSendMigration): Boolean =
        value.migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) && value.sourceEnvelopeDigest.matches(Regex("[a-f0-9]{64}")) &&
            value.sourceDigest.matches(Regex("[a-f0-9]{64}")) && value.targetDigest.matches(Regex("[a-f0-9]{64}")) &&
            value.quarantinedCount in 0..64 && (value.originalIncarnation == null || runCatching {
                java.util.UUID.fromString(value.originalIncarnation).toString() == value.originalIncarnation
            }.getOrDefault(false))

    @Serializable
    private data class StoredEnvelope(val version: Int, val iv: String, val ciphertext: String)

    companion object {
        private const val PREFERENCES = "queued_send_attempts_v1"
        private const val RECORD = "encrypted_attempts"
        private const val VERSION = 1
        private const val MAX_RECORDS = 64
        private const val MAX_MIGRATIONS = 64
        const val OUTCOME_UNKNOWN = "outcome_unknown"
        const val OUTCOME_ACCEPTED = "accepted"
        const val OUTCOME_REFUSED = "refused_after_dispatch"
        const val OUTCOME_PRE_DISPATCH_REFUSED = "pre_dispatch_refused"
        private val OUTCOMES = setOf(OUTCOME_UNKNOWN, OUTCOME_ACCEPTED, OUTCOME_REFUSED, OUTCOME_PRE_DISPATCH_REFUSED)
        private val DIGEST = Regex("[a-f0-9]{64}")
        private fun isDigest(value: String): Boolean = DIGEST.matches(value)
        private fun routedDigest(kind: String, route: SavedServerCustodyRoute, original: String): String =
            RetainedReadDatabase.digest(com.lateapex.collie.domain.CanonicalOwnedKey.encode(kind, listOf(route.routeHash, route.ownerHash, original)))
    }
}
