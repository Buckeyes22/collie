package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.lateapex.collie.domain.Scope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap

/** Inert receipt routing only: never a restored request actor or permission to dispatch. */
@Serializable
data class ScopedControlReceiptOwner(
    val route: SavedServerCustodyRoute?, val owner: ScopedCustodyOwner, val incarnation: String,
    val host: String?, val session: String?, val viewAll: Boolean, val subject: String, val kind: String,
) {
    override fun toString() = "ScopedControlReceiptOwner(<redacted>)"
    fun matches(context: ScopedReadContext): Boolean = from(context, kind) == this
    companion object {
        fun from(context: ScopedReadContext, kind: String): ScopedControlReceiptOwner? {
            val incarnation = context.connectionIncarnation ?: return null
            val committed = context.committedSnapshot ?: return null
            if (!context.committedStore || committed.connection !== context.connection || committed.incarnationId != incarnation) return null
            val subject = context.key.subjectIdentity ?: return null
            val route = context.savedServerCustodyRoute()
            if (context.committedServerId != null && (route == null || context.publicationLease() == null)) return null
            val scope = context.requestScope
            if (context.key.host != scope.host || context.key.session != scope.session) return null
            return ScopedControlReceiptOwner(route, context.custodyOwner, incarnation, scope.host, scope.session, scope.viewAll,
                subject, kind).takeIf(::validOwner)
        }
    }
}

@Serializable
data class ScopedControlReceipt(
    val owner: ScopedControlReceiptOwner, val version: ScopedCustodyVersion,
    val requestId: String, val bodySha256: String, val state: String = "pending",
) { override fun toString() = "ScopedControlReceipt(state=$state, privateCustody=<redacted>)" }

sealed interface ScopedControlReceiptRead {
    data class Available(val rows: List<ScopedControlReceipt>) : ScopedControlReceiptRead
    data object Unavailable : ScopedControlReceiptRead
}
sealed interface ScopedControlReceiptReservation {
    data object Reserved : ScopedControlReceiptReservation
    data class Unresolved(val original: ScopedControlReceipt) : ScopedControlReceiptReservation
    data object Refused : ScopedControlReceiptReservation
    data object Unavailable : ScopedControlReceiptReservation
}
@Serializable private data class ControlReceiptFence(val version: ScopedCustodyVersion,
    val route: SavedServerCustodyRoute?, val wholeIncarnation: Boolean)
@Serializable private data class ControlReceiptJournal(val schema: Int = 1,
    val rows: List<ScopedControlReceipt>, val fences: List<ControlReceiptFence>,
    val migrations: List<ControlReceiptMigration> = emptyList(),
    /** The verified destination image is staged beside its source until read-back succeeds. */
    val stagedRows: List<ScopedControlReceipt> = emptyList())
@Serializable private data class ControlReceiptEnvelope(val schema: Int = 1, val iv: String, val ciphertext: String)
@Serializable private data class ControlReceiptMigration(
    val migrationId: String,
    val sourceEnvelopeDigest: String,
    val originalOwner: ScopedCustodyOwner?,
    val originalIncarnation: String?,
    val route: SavedServerCustodyRoute?,
    val sourceDigest: String,
    val targetDigest: String,
    val quarantinedDigest: String,
    val mappedCount: Int,
    val quarantinedCount: Int,
    val state: String,
)

/** Distinct metadata/view protocol: no terminal or plan witness is invented. Reservation and acknowledgment enter
 * original repository admission before this monitor; the monitor never calls repositories/listeners.
 * Pending survives process death as UNKNOWN; normal lane disposal quarantines it, never deletes it. */
class ScopedControlReceiptStore(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.scoped-control-receipts.v1",
        associatedData = "com.lateapex.collie.scoped-control-receipts.v1".encodeToByteArray()),
    private val json: Json = Json,
    preferencesOverride: SharedPreferences? = null,
) {
    private val preferences = preferencesOverride ?: context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val rows = linkedMapOf<String, ScopedControlReceipt>()
    private val migrations = linkedMapOf<String, ControlReceiptMigration>()
    private val stagedRows = linkedMapOf<String, ScopedControlReceipt>()
    private var unavailable = false
    private var loadedCommitted: String? = null
    @Volatile internal var afterMappingReadbackForTesting: () -> Unit = {}
    init {
        try {
            val initial = committedValue(preferences)
            loadedCommitted = initial
            initial?.let { encoded ->
                require(encoded.length <= MAX_ENVELOPE)
                val envelope = json.decodeFromString(ControlReceiptEnvelope.serializer(), encoded)
                require(envelope.schema == 1)
                val iv = Base64.decode(envelope.iv, Base64.NO_WRAP)
                val sealed = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
                require(iv.size == 12 && sealed.size in 16..MAX_CLEAR + 16)
                require(Base64.encodeToString(iv, Base64.NO_WRAP) == envelope.iv && Base64.encodeToString(sealed, Base64.NO_WRAP) == envelope.ciphertext)
                val clear = cipher.decrypt(CipherEnvelope(iv, sealed)); require(clear.size <= MAX_CLEAR)
                val journal = json.decodeFromString(ControlReceiptJournal.serializer(), clear.decodeToString(throwOnInvalidSequence = true))
                require(journal.schema == 1 && journal.rows.size <= MAX_ROWS && journal.fences.size <= MAX_FENCES &&
                    journal.migrations.size <= MAX_MIGRATIONS && journal.stagedRows.size <= MAX_ROWS)
                require(journal.rows.all(::validReceipt) && journal.fences.all(::validFence) &&
                    journal.migrations.all(::validMigration) && journal.stagedRows.all(::validReceipt))
                require(journal.rows.distinctBy(::key).size == journal.rows.size && journal.fences.distinct().size == journal.fences.size)
                require(journal.migrations.distinctBy { it.migrationId }.size == journal.migrations.size &&
                    journal.stagedRows.distinctBy(::key).size == journal.stagedRows.size)
                require(journal.stagedRows.all { it.owner.route != null })
                journal.rows.forEach { rows[key(it)] = it.copy(state = "unknown") }
                journal.migrations.forEach { migrations[it.migrationId] = it }
                journal.stagedRows.forEach { stagedRows[key(it)] = it.copy(state = "unknown") }
                // Older pre-release journals carried lane UUID tombstones. Their rows remain
                // quarantined; live repository admission now fences all new reservations.
            }
        } catch (_: Exception) { unavailable = true }
    }

    /**
     * Maps only receipts whose original owner and actual credential incarnation both match the
     * staged migration source. The mapped image and its durable proof are committed and decrypted
     * before exact legacy rows are removed in a second commit. Anything without that proof remains
     * in the legacy quarantine and is recorded as such; this never creates an actor or replays an
     * operation.
     */
    @Synchronized
    internal fun reconcileLegacyExact(source: StartupMigrationSource): StartupMigrationStepResult {
        if (unavailable) return StartupMigrationStepResult.Unavailable
        val migrationId = source.migrationId
        if (!migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return StartupMigrationStepResult.Unavailable
        val owner = source.originalOwner
        val incarnation = source.originalIncarnation
        val route = source.importedRoute
        if (source.sourceProof.incarnation != incarnation) return StartupMigrationStepResult.Unavailable
        if ((source.importedServerId == null) != (owner == null) ||
            source.importedServerId == null && incarnation != null) return StartupMigrationStepResult.Unavailable
        if (route != null && (owner == null || incarnation == null || route.originalScopedCustodyOwner != owner ||
                route.credentialIncarnation != incarnation || route.serverId != source.importedServerId)) {
            return StartupMigrationStepResult.Unavailable
        }
        if (route == null && owner == null && incarnation != null) return StartupMigrationStepResult.Unavailable

        // A process restart makes every pending receipt UNKNOWN. Normalize before hashing so a
        // same-process fault fixture and a real reconstructed process share one durable meaning.
        val normalizedRows = rows.values.map { row ->
            if (row.owner.route == null && row.state == "pending") row.copy(state = "unknown") else row
        }
        val legacyRows = normalizedRows.filter { it.owner.route == null }.stableRows()
        val mappable = if (route == null) emptyList() else legacyRows.filter { row ->
            row.owner.owner == owner && row.owner.incarnation == incarnation &&
                row.version.owner == owner && row.version.connectionIncarnation == incarnation
        }.stableRows()
        val targets = mappable.map { it.copy(owner = it.owner.copy(route = route)) }.stableRows()
        val quarantined = if (route == null) legacyRows else legacyRows.filterNot { it in mappable }
        val sourceDigest = digestRows(legacyRows)
        val targetDigest = digestRows(targets)
        val quarantinedDigest = digestRows(quarantined)
        val mappedCount = targets.size
        val quarantinedCount = quarantined.size

        val prior = migrations[migrationId]
        if (prior != null && (prior.sourceEnvelopeDigest != source.sourceProof.envelopeDigest ||
                prior.originalOwner != owner || prior.originalIncarnation != incarnation || prior.route != route ||
                prior.sourceDigest != sourceDigest && prior.state != "complete" ||
                prior.targetDigest != targetDigest && prior.state != "complete" ||
                prior.quarantinedDigest != quarantinedDigest && prior.state != "complete")) {
            return StartupMigrationStepResult.Unavailable
        }

        if (route == null) {
            val completed = prior?.takeIf { it.state == "quarantined" }
            if (completed != null) {
                if (completed.sourceDigest != sourceDigest || completed.quarantinedDigest != quarantinedDigest || stagedRows.isNotEmpty()) {
                    return StartupMigrationStepResult.Unavailable
                }
                return StartupMigrationStepResult.Reconciled(completed.stepReceipt())
            }
            if (prior != null || stagedRows.isNotEmpty()) return StartupMigrationStepResult.Unavailable
            val receipt = ControlReceiptMigration(migrationId, source.sourceProof.envelopeDigest, owner, incarnation, null, sourceDigest,
                digestRows(emptyList()), quarantinedDigest, 0, quarantinedCount, "quarantined")
            if (!commit(normalizedRows, migrations.values.filterNot { it.migrationId == migrationId } + receipt, emptyList())) {
                return StartupMigrationStepResult.Unavailable
            }
            rows.clear(); normalizedRows.forEach { rows[key(it)] = it }
            migrations[migrationId] = receipt
            return StartupMigrationStepResult.Reconciled(receipt.stepReceipt())
        }

        if (prior?.state == "complete") {
            val currentTargets = rows.values.filter { it.owner.route == route }.stableRows()
            val remainingMatchingLegacy = rows.values.filter { it.owner.route == null &&
                it.owner.owner == owner && it.owner.incarnation == incarnation && it.version.connectionIncarnation == incarnation }
            val remainingQuarantined = rows.values.filter { it.owner.route == null }.stableRows()
            if (digestRows(currentTargets) != prior.targetDigest || remainingMatchingLegacy.isNotEmpty() ||
                digestRows(remainingQuarantined) != prior.quarantinedDigest || stagedRows.isNotEmpty()) {
                return StartupMigrationStepResult.Unavailable
            }
            return StartupMigrationStepResult.Reconciled(prior.stepReceipt())
        }

        if (prior == null) {
            // No existing route rows may be adopted as proof for a different or interrupted migration.
            if (rows.values.any { it.owner.route == route } || stagedRows.isNotEmpty()) return StartupMigrationStepResult.Unavailable
            val staged = ControlReceiptMigration(migrationId, source.sourceProof.envelopeDigest, owner, incarnation, route, sourceDigest,
                targetDigest, quarantinedDigest, mappedCount, quarantinedCount, "mapped")
            if (!commit(normalizedRows, migrations.values + staged, targets)) return StartupMigrationStepResult.Unavailable
            rows.clear(); normalizedRows.forEach { rows[key(it)] = it }
            migrations[migrationId] = staged
            stagedRows.clear(); targets.forEach { stagedRows[key(it)] = it }
            afterMappingReadbackForTesting()
        } else {
            if (prior.state != "mapped" || digestRows(stagedRows.values.toList().stableRows()) != prior.targetDigest ||
                digestRows(legacyRows) != prior.sourceDigest || digestRows(stagedRows.values.toList().stableRows()) != targetDigest) {
                return StartupMigrationStepResult.Unavailable
            }
        }

        val staged = migrations[migrationId] ?: return StartupMigrationStepResult.Unavailable
        // Recheck the source and destination before the source cleanup commit.
        val currentLegacy = rows.values.filter { it.owner.route == null }.stableRows()
        if (digestRows(currentLegacy) != staged.sourceDigest || digestRows(stagedRows.values.toList().stableRows()) != staged.targetDigest) {
            return StartupMigrationStepResult.Unavailable
        }
        val exactSource = mappable.toSet()
        val remaining = rows.values.filterNot { it in exactSource }
        if (remaining.size + stagedRows.size > MAX_ROWS) return StartupMigrationStepResult.Unavailable
        val completed = staged.copy(state = "complete")
        if (!commit(remaining + stagedRows.values, migrations.values.map { if (it.migrationId == migrationId) completed else it }, emptyList())) {
            return StartupMigrationStepResult.Unavailable
        }
        rows.clear(); (remaining + stagedRows.values).forEach { rows[key(it)] = it }
        stagedRows.clear()
        migrations[migrationId] = completed
        return StartupMigrationStepResult.Reconciled(completed.stepReceipt())
    }

    internal fun startupMigrationStep() = StartupMigrationStep("control-receipts", ::reconcileLegacyExact)

    /** A host-wide view blocks another pane's view write too; the row still retains its exact
     * original pane/scope for receipt reads. Metadata barriers remain exact target scoped. */
    @Synchronized fun pending(owner: ScopedControlReceiptOwner): ScopedControlReceiptRead =
        if (unavailable || !validOwner(owner)) ScopedControlReceiptRead.Unavailable
        else ScopedControlReceiptRead.Available((rows.values + stagedRows.values).filter { barrierMatches(it.owner, owner) })

    /** Repository admission is outermost: no escaped inert row/version can reserve custody. */
    fun reserve(repository: CollieRepository, original: ScopedReadContext, record: ScopedControlReceipt): ScopedControlReceiptReservation {
        var result: ScopedControlReceiptReservation = ScopedControlReceiptReservation.Refused
        repository.acknowledgeLocalCustody(original) {
            if (record.owner != ScopedControlReceiptOwner.from(original, record.owner.kind) || record.version != original.custodyVersion) false
            else { result = reserveAdmitted(record); result == ScopedControlReceiptReservation.Reserved }
        }
        return result
    }

    @Synchronized private fun reserveAdmitted(record: ScopedControlReceipt): ScopedControlReceiptReservation {
        if (unavailable) return ScopedControlReceiptReservation.Unavailable
        if (!validReceipt(record) || record.state != "pending") return ScopedControlReceiptReservation.Refused
        rows[key(record)]?.let { return ScopedControlReceiptReservation.Unresolved(it) }
        stagedRows[key(record)]?.let { return ScopedControlReceiptReservation.Unresolved(it) }
        (rows.values + stagedRows.values).firstOrNull { barrierMatches(it.owner, record.owner) }?.let {
            return ScopedControlReceiptReservation.Unresolved(it)
        }
        if (rows.size >= MAX_ROWS) return ScopedControlReceiptReservation.Unavailable
        return if (commit(rows.values.toList() + record)) {
            rows[key(record)] = record; ScopedControlReceiptReservation.Reserved
        } else ScopedControlReceiptReservation.Unavailable
    }

    @Synchronized fun markUnknown(original: ScopedControlReceipt): Boolean {
        if (unavailable) return false
        val held = rows[key(original)]?.takeIf { exact(it, original) } ?: return false
        if (held.state == "unknown") return true
        val next = held.copy(state = "unknown")
        if (!commit(rows.values.map { if (key(it) == key(held)) next else it })) return false
        rows[key(held)] = next; return true
    }

    /** Only a correlated terminal receipt (or a deliberate UNKNOWN acknowledgment) may remove
     * this exact original row. Both enter current original-owner admission before touching the journal. */
    fun acknowledgeTerminal(repository: CollieRepository, actor: ScopedReadContext, original: ScopedControlReceipt): Boolean =
        acknowledge(repository, actor, original, unknownOnly = false)
    fun abandonUnknown(repository: CollieRepository, actor: ScopedReadContext, original: ScopedControlReceipt): Boolean =
        acknowledge(repository, actor, original, unknownOnly = true)
    private fun acknowledge(repository: CollieRepository, actor: ScopedReadContext, original: ScopedControlReceipt, unknownOnly: Boolean): Boolean =
        repository.acknowledgeLocalCustody(actor) {
            original.owner == ScopedControlReceiptOwner.from(actor, original.owner.kind) && removeExact(original, unknownOnly)
        }
    @Synchronized private fun removeExact(original: ScopedControlReceipt, unknownOnly: Boolean): Boolean {
        if (unavailable) return false
        val held = rows[key(original)]?.takeIf { exact(it, original) && (!unknownOnly || it.state == "unknown") } ?: return false
        if (!commit(rows.values.filterNot { key(it) == key(held) })) return false
        rows.remove(key(held)); return true
    }

    @Synchronized fun retire(event: AuthorityRetirement, route: SavedServerCustodyRoute? = null): Boolean {
        if (unavailable) return false
        if (!event.retiresReadActor) return true
        val original = event.custodyVersion ?: return true
        // Empty/unproven legacy lanes cannot have reserved rows and cannot invent a tombstone.
        if (original.connectionIncarnation == null) return true
        if (route != null && (route.originalScopedCustodyOwner != original.owner || route.credentialIncarnation != original.connectionIncarnation)) return false
        if (!validPublicationVersion(original)) return false
        // Admission rejects late original actors, including zero-row and process-dead cases.
        // UUID history is deliberately not accumulated: ordinary lane disposal must be bounded.
        val next = rows.values.map { row -> if (row.owner.route == route && event.affectsCustody(row.version)) row.copy(state = "unknown") else row }
        if (!commit(next)) return false
        rows.clear(); next.forEach { rows[key(it)] = it }
        return true
    }

    /** Cold exact-route UNKNOWN from the latest validated commit, including explicit storage recovery. */
    @Synchronized internal fun quarantineSavedServer(route: SavedServerCustodyRoute): Boolean = synchronized(committedValues) {
        val priorUnavailable = unavailable
        val priorLoaded = loadedCommitted
        try {
            val encoded = committedValue(preferences)
            val journal = encoded?.let(::decodeJournal) ?: ControlReceiptJournal(rows = emptyList(), fences = emptyList())
            val next = journal.rows.map { if (it.owner.route == route) it.copy(state = "unknown") else it }
            // Adopt only a validated committed snapshot; never the failed preferences memory candidate.
            loadedCommitted = encoded
            val nextStaged = journal.stagedRows.map { if (it.owner.route == route) it.copy(state = "unknown") else it }
            if (!commit(next, journal.migrations, nextStaged)) {
                // This cleanup never published its candidate. Retain the previous validated
                // read snapshot (including B), and its source CAS; a poisoned handle stays closed.
                unavailable = priorUnavailable
                loadedCommitted = priorLoaded
                return@synchronized false
            }
            rows.clear(); next.forEach { rows[key(it)] = it }
            migrations.clear(); journal.migrations.forEach { migrations[it.migrationId] = it }
            stagedRows.clear(); nextStaged.forEach { stagedRows[key(it)] = it }
            unavailable = false
            true
        } catch (_: Exception) { false }
    }

    private fun commit(next: List<ScopedControlReceipt>): Boolean =
        commit(next, migrations.values.toList(), stagedRows.values.toList())

    private fun commit(
        next: List<ScopedControlReceipt>,
        nextMigrations: List<ControlReceiptMigration>,
        nextStagedRows: List<ScopedControlReceipt>,
    ): Boolean = synchronized(committedValues) {
        var attempted = false
        try {
        check(committedValue(preferences) == loadedCommitted) { "Control receipt source changed" }
        val journal = ControlReceiptJournal(rows = next, fences = emptyList(), migrations = nextMigrations, stagedRows = nextStagedRows)
        require(next.size <= MAX_ROWS && nextMigrations.size <= MAX_MIGRATIONS && nextStagedRows.size <= MAX_ROWS)
        require(next.distinctBy(::key).size == next.size && nextMigrations.distinctBy { it.migrationId }.size == nextMigrations.size &&
            nextStagedRows.distinctBy(::key).size == nextStagedRows.size)
        val clear = json.encodeToString(ControlReceiptJournal.serializer(), journal).encodeToByteArray()
        require(clear.size <= MAX_CLEAR)
        val sealed = cipher.encrypt(clear); require(sealed.iv.size == 12 && sealed.ciphertext.size in 16..MAX_CLEAR + 16)
        val encoded = json.encodeToString(ControlReceiptEnvelope.serializer(), ControlReceiptEnvelope(iv = Base64.encodeToString(sealed.iv, Base64.NO_WRAP),
            ciphertext = Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP)))
        require(encoded.length <= MAX_ENVELOPE)
        val editor = preferences.edit().putString("sealed", encoded)
        attempted = true
        check(editor.commit()) { "Control receipt custody did not commit" }
        val readBack = preferences.getString("sealed", null)
        check(readBack == encoded) { "Control receipt custody read-back differed" }
        val decoded = decodeJournal(readBack ?: error("Control receipt custody disappeared during read-back"))
        check(decoded == journal) { "Control receipt custody read-back did not match the committed journal" }
        committedValues[preferences] = readBack
        observedValues[preferences] = readBack
        loadedCommitted = readBack
        true
    } catch (_: Exception) {
        // Remember exact applied memory only as a refusal witness, never as committed authority.
        if (attempted) runCatching { observedValues[preferences] = preferences.getString("sealed", null) }
        unavailable = true
        false
    } }

    private fun decodeJournal(encoded: String): ControlReceiptJournal {
        require(encoded.length <= MAX_ENVELOPE)
        val envelope = json.decodeFromString(ControlReceiptEnvelope.serializer(), encoded)
        require(envelope.schema == 1)
        val iv = Base64.decode(envelope.iv, Base64.NO_WRAP)
        val sealed = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
        require(iv.size == 12 && sealed.size in 16..MAX_CLEAR + 16)
        require(Base64.encodeToString(iv, Base64.NO_WRAP) == envelope.iv && Base64.encodeToString(sealed, Base64.NO_WRAP) == envelope.ciphertext)
        val clear = cipher.decrypt(CipherEnvelope(iv, sealed)); require(clear.size <= MAX_CLEAR)
        val journal = json.decodeFromString(ControlReceiptJournal.serializer(), clear.decodeToString(throwOnInvalidSequence = true))
        require(journal.schema == 1 && journal.rows.size <= MAX_ROWS && journal.fences.size <= MAX_FENCES &&
            journal.migrations.size <= MAX_MIGRATIONS && journal.stagedRows.size <= MAX_ROWS)
        require(journal.rows.all(::validReceipt) && journal.fences.all(::validFence) && journal.migrations.all(::validMigration) &&
            journal.stagedRows.all(::validReceipt) && journal.rows.distinctBy(::key).size == journal.rows.size &&
            journal.stagedRows.distinctBy(::key).size == journal.stagedRows.size &&
            journal.migrations.distinctBy { it.migrationId }.size == journal.migrations.size &&
            journal.fences.distinct().size == journal.fences.size && journal.stagedRows.all { it.owner.route != null })
        return journal
    }

    private fun exact(a: ScopedControlReceipt, b: ScopedControlReceipt) = a.copy(state = "pending") == b.copy(state = "pending")
    private fun key(row: ScopedControlReceipt) = listOf(row.owner.route?.routeHash ?: "legacy", row.owner.owner.storageIdentity,
        row.owner.incarnation, row.requestId).joinToString(":")
    private fun barrierMatches(a: ScopedControlReceiptOwner, b: ScopedControlReceiptOwner) = a.route == b.route && a.owner == b.owner &&
        a.incarnation == b.incarnation && a.kind == b.kind && (a.kind == AGENT_VIEW || a.host == b.host && a.session == b.session && a.viewAll == b.viewAll && a.subject == b.subject)

    companion object {
        const val PREFERENCES = "scoped-control-receipts-v1"
        const val PANE_METADATA = "pane-metadata"
        const val WORKSPACE_METADATA = "workspace-metadata"
        const val AGENT_VIEW = "agent-view"
        // A valid old <=64KiB journal must fit alongside its <=64 routed copies and
        // finite migration proof until destination read-back permits source cleanup.
        // Row, staged-row and history bounds remain independent of this byte allowance.
        private const val MAX_CLEAR = 512 * 1024
        private const val MAX_ENVELOPE = 768 * 1024
        private const val MAX_ROWS = 64
        private const val MAX_FENCES = 128
        private const val MAX_MIGRATIONS = 8
        /** SharedPreferences can mutate its process cache even when commit() returns false. */
        private val committedValues = WeakHashMap<SharedPreferences, String?>()
        private val observedValues = WeakHashMap<SharedPreferences, String?>()
        private fun committedValue(preferences: SharedPreferences): String? = synchronized(committedValues) {
            val actual = preferences.getString("sealed", null)
            if (committedValues.containsKey(preferences)) {
                check(observedValues.containsKey(preferences) && observedValues[preferences] == actual) {
                    "Control receipt source changed outside its committed store"
                }
                committedValues[preferences]
            } else actual.also { committedValues[preferences] = it; observedValues[preferences] = it }
        }
        fun bodySha256(body: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun List<ScopedControlReceipt>.stableRows(): List<ScopedControlReceipt> = sortedWith(
        compareBy<ScopedControlReceipt> { it.owner.route?.routeHash.orEmpty() }
            .thenBy { it.owner.owner.storageIdentity }.thenBy { it.owner.incarnation }
            .thenBy { it.owner.kind }.thenBy { it.requestId },
    )

    private fun digestRows(value: List<ScopedControlReceipt>): String {
        val bytes = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ScopedControlReceipt.serializer()), value.stableRows()).encodeToByteArray()
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun ControlReceiptMigration.stepReceipt() = StartupMigrationStepReceipt(
        stepId = "control-receipts", mappedCount = mappedCount, quarantinedCount = quarantinedCount,
        sourceDigest = sourceDigest, targetDigest = targetDigest,
    )
}

private fun validOwner(owner: ScopedControlReceiptOwner): Boolean = owner.kind in setOf(ScopedControlReceiptStore.PANE_METADATA,
    ScopedControlReceiptStore.WORKSPACE_METADATA, ScopedControlReceiptStore.AGENT_VIEW) && owner.subject.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) &&
    owner.owner.pairedDeviceIdentity.matches(Regex("[a-f0-9]{64}")) && owner.owner.origin.length in 1..2048 && owner.owner.mount == owner.owner.origin &&
    runCatching { UUID.fromString(owner.incarnation).toString() == owner.incarnation && Scope(owner.host, owner.session, owner.viewAll).let { !it.viewAll } }.getOrDefault(false) &&
    listOf(owner.host, owner.session).all { it == null || it.length in 1..256 && it.none { c -> c.code < 32 } } &&
    (owner.route == null || owner.route.credentialIncarnation == owner.incarnation && owner.route.originalScopedCustodyOwner == owner.owner) &&
    (owner.kind != ScopedControlReceiptStore.AGENT_VIEW || owner.host == null)
private fun validReceipt(row: ScopedControlReceipt): Boolean = validOwner(row.owner) && row.version.owner == row.owner.owner &&
    row.version.connectionIncarnation == row.owner.incarnation && row.version.connectionGeneration >= 0 && row.version.navigationGeneration >= 0 &&
    validPublicationVersion(row.version) &&
    row.requestId.matches(Regex("[A-Za-z0-9_-]{1,128}")) && row.bodySha256.matches(Regex("[a-f0-9]{64}")) && row.state in setOf("pending", "unknown")
private fun validFence(fence: ControlReceiptFence): Boolean = fence.version.connectionIncarnation?.let {
    runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
} == true && fence.version.connectionGeneration >= 0 && fence.version.navigationGeneration >= 0 &&
    validPublicationVersion(fence.version) && fence.version.owner.pairedDeviceIdentity.matches(Regex("[a-f0-9]{64}")) &&
    (fence.route == null || fence.route.credentialIncarnation == fence.version.connectionIncarnation && fence.route.originalScopedCustodyOwner == fence.version.owner)
private fun validMigration(value: ControlReceiptMigration): Boolean = value.migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) &&
    listOf(value.sourceEnvelopeDigest, value.sourceDigest, value.targetDigest, value.quarantinedDigest).all { it.matches(Regex("[a-f0-9]{64}")) } &&
    value.mappedCount in 0..64 && value.quarantinedCount in 0..64 && value.state in setOf("mapped", "complete", "quarantined") &&
    (value.originalIncarnation == null || runCatching { UUID.fromString(value.originalIncarnation).toString() == value.originalIncarnation }.getOrDefault(false)) &&
    ((value.route == null) == (value.state == "quarantined")) &&
    (value.route == null || value.originalOwner != null && value.originalIncarnation != null &&
        value.route.originalScopedCustodyOwner == value.originalOwner && value.route.credentialIncarnation == value.originalIncarnation)
private fun validPublicationVersion(version: ScopedCustodyVersion): Boolean = listOf(version.processIdentity, version.publicationLaneStamp).all {
    it != null && runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false)
}
