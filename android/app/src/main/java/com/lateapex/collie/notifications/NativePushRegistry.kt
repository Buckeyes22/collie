package com.lateapex.collie.notifications

import android.content.Context
import android.util.AtomicFile
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.CipherEnvelope
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.domain.ServerId
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A durable lookup key plus the exact origin and credential proof captured for that owner. */
internal data class NativePushOwner(
    val serverId: ServerId,
    val credentialIncarnation: String,
    val origin: String,
    val credentialHash: String,
) {
    init {
        require(UUID_TEXT.matches(credentialIncarnation)) { "Push owner requires a committed credential incarnation" }
        require(origin.startsWith("https://") && origin.length <= MAX_ORIGIN_LENGTH)
        require(SHA256_HEX.matches(credentialHash)) { "Push owner requires the exact credential hash" }
    }

    internal fun matches(enrollment: PushEnrollment): Boolean =
        enrollment.origin == origin && enrollment.incarnation == credentialIncarnation &&
            enrollment.credentialHash == credentialHash

    override fun toString(): String = "NativePushOwner(serverId=$serverId, hasIncarnation=true)"

    companion object {
        private val UUID_TEXT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA256_HEX = Regex("[0-9a-f]{64}")
        private const val MAX_ORIGIN_LENGTH = 2048
    }
}

/** Exact owner-qualified binding retirement retained until its consumer ACKs it. */
internal data class PushRetirementOutboxEntry(
    val serverId: ServerId,
    val credentialIncarnation: String,
    val bindingId: String,
    val revision: Long,
) {
    init {
        require(UUID_TEXT.matches(credentialIncarnation))
        require(BINDING_ID.matches(bindingId) && revision > 0)
    }

    internal fun toWire() = PushRetirementOutboxWire(serverId.value, credentialIncarnation, bindingId, revision)

    companion object {
        private val UUID_TEXT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val BINDING_ID = Regex("[A-Za-z0-9_-]{16,64}")
    }
}

@Serializable
internal data class PushRetirementOutboxWire(
    val serverId: String,
    val credentialIncarnation: String,
    val bindingId: String,
    val revision: Long,
) {
    fun toEntry() = PushRetirementOutboxEntry(
        ServerId.parse(serverId), credentialIncarnation, bindingId, revision,
    )
}

/**
 * Versioned encrypted owner registry. The old single-enrollment file is intentionally not read
 * here: legacy import requires a caller with an exact, present incarnation witness.
 */
internal class NativePushRegistry(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreCipher(KEY_ALIAS, ASSOCIATED_DATA.encodeToByteArray()),
) {
    private val file = AtomicFile(File(context.noBackupFilesDir, FILE_NAME))
    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = false }

    /** A deterministic failure seam; a thrown exception leaves the prior AtomicFile intact. */
    @Volatile internal var beforeCommitForTesting: () -> Unit = {}

    internal fun read(owner: NativePushOwner): PushEnrollment? = synchronized(PROCESS_LOCK) {
        readState().enrollments.filter { it.owner == owner }.let { rows ->
            rows.firstOrNull { !it.enrollment.retired }?.enrollment ?: rows.lastOrNull()?.enrollment
        }
    }

    internal fun readInstance(owner: NativePushOwner, instance: String): PushEnrollment? = synchronized(PROCESS_LOCK) {
        readState().enrollments.firstOrNull { it.owner == owner && it.enrollment.instance == instance }?.enrollment
    }

    /** Lookup only; callers still need a live matching runtime before acting on a callback. */
    internal fun ownerForInstance(instance: String): NativePushOwner? = synchronized(PROCESS_LOCK) {
        readState().enrollments.singleOrNull { it.enrollment.instance == instance }?.owner
    }

    /** Bounded enrollment inventory for startup reconciliation and owner-specific UI. */
    internal fun enrollments(): List<Pair<NativePushOwner, PushEnrollment>> = synchronized(PROCESS_LOCK) {
        readState().enrollments.map { it.owner to it.enrollment }
    }

    /** Serialize the final Android display publication with owner retirement/CAS tombstones. */
    internal fun <T> withActiveEnrollment(owner: NativePushOwner, instance: String, action: (PushEnrollment) -> T): T? =
        synchronized(PROCESS_LOCK) {
            val state = readState().enrollments.firstOrNull { it.owner == owner && it.enrollment.instance == instance }
                ?.enrollment?.takeIf { !it.retired } ?: return@synchronized null
            action(state)
        }

    /** Inert replay history only; this lookup grants no enrollment or delivery authority. */
    internal fun registrationWatermarks(owner: NativePushOwner, instance: String, registrationId: String): Map<String, Long>? = synchronized(PROCESS_LOCK) {
        readState().enrollments.firstOrNull { it.owner == owner && it.enrollment.instance == instance }
            ?.registrationLedgers?.get(registrationId)?.toMap()
    }

    /** Writes one enrollment without replacing any sibling owner or same-owner tombstone. */
    internal fun write(owner: NativePushOwner, enrollment: PushEnrollment) = synchronized(PROCESS_LOCK) {
        require(owner.matches(enrollment)) { "Enrollment owner does not match its immutable owner binding" }
        validateEnrollment(enrollment)
        val old = readState()
        val index = old.enrollments.indexOfFirst { it.enrollment.instance == enrollment.instance }
        require(enrollment.retired || !old.bindingTombstones.any {
            it.serverId == owner.serverId.value && it.credentialIncarnation == owner.credentialIncarnation &&
                it.bindingId == enrollment.bindingId && it.revision == enrollment.bindingRevision
        }) { "A retired owner binding cannot be reactivated" }
        val rows = old.enrollments.toMutableList()
        if (index >= 0) {
            require(rows[index].owner == owner) { "Enrollment instance is already bound to another owner" }
            check(rows[index].enrollment == enrollment) {
                "Existing enrollment changes require exact compare-and-set"
            }
            return@synchronized
        } else {
            require(!enrollment.retired) { "A new enrollment cannot begin as a tombstone" }
            require(rows.none { it.owner == owner && !it.enrollment.retired }) {
                "This owner already has an active push enrollment"
            }
            require(enrollment.registrationId == null || rows.none {
                it.owner == owner && enrollment.registrationId in it.registrationHistory
            }) { "A registration ID cannot be reused by another enrollment instance" }
            require(rows.size < MAX_ENROLLMENTS) { "Push enrollment registry capacity is exhausted" }
            rows += OwnedEnrollment.of(owner, enrollment)
        }
        commit(old.copy(enrollments = rows))
    }

    /**
     * Exact single-record CAS used by receiver and delayed callback work. Each registration has
     * its own monotonic slot ledger: server endpoint/binding rotation starts a new sequence at one.
     * Returning to an earlier registration must restore its archived watermarks explicitly.
     */
    internal fun compareAndSet(
        owner: NativePushOwner,
        expected: PushEnrollment,
        replacement: PushEnrollment,
    ): Boolean = synchronized(PROCESS_LOCK) {
        if (!owner.matches(expected) || !owner.matches(replacement) ||
            expected.instance != replacement.instance ||
            (expected.retired && replacement != expected)
        ) return@synchronized false
        validateEnrollment(replacement)
        val old = readState()
        if (!replacement.retired && old.bindingTombstones.any {
                it.serverId == owner.serverId.value && it.credentialIncarnation == owner.credentialIncarnation &&
                    it.bindingId == replacement.bindingId && it.revision == replacement.bindingRevision
            }
        ) return@synchronized false
        if (replacement.registrationId != null && replacement.registrationId != expected.registrationId &&
            old.enrollments.any {
                it.owner == owner && it.enrollment.instance != expected.instance &&
                    replacement.registrationId in it.registrationHistory
            }
        ) return@synchronized false
        val index = old.enrollments.indexOfFirst { it.owner == owner && it.enrollment.instance == expected.instance }
        if (index < 0 || old.enrollments[index].enrollment != expected) return@synchronized false
        val prior = old.enrollments[index]
        val targetLedger = replacement.registrationId?.let { prior.registrationLedgers[it] }.orEmpty()
        if (targetLedger.any { (slot, sequence) -> (replacement.sequences[slot] ?: -1L) < sequence }) return@synchronized false
        val rows = old.enrollments.toMutableList().also {
            it[index] = prior.copy(
                enrollment = replacement,
                registrationHistory = prior.registrationHistory + listOfNotNull(replacement.registrationId),
                registrationLedgers = if (replacement.registrationId == null) prior.registrationLedgers
                    else prior.registrationLedgers + (replacement.registrationId to replacement.sequences),
            )
        }
        commit(old.copy(enrollments = rows))
        true
    }

    /** Commit the exact owner event and matching enrollment tombstone before source ACK. */
    internal fun enqueueRetirement(entry: PushRetirementOutboxEntry): Boolean = synchronized(PROCESS_LOCK) {
        val old = readState()
        val wire = entry.toWire()
        if (wire in old.bindingTombstones) return@synchronized true
        if (old.retirementOutbox.size >= MAX_RETIREMENTS || old.bindingTombstones.size >= MAX_RETIREMENTS) return@synchronized false
        val rows = old.enrollments.map { row ->
            val sameOwner = row.owner.serverId == entry.serverId && row.owner.credentialIncarnation == entry.credentialIncarnation
            val enrollment = row.enrollment
            if (sameOwner && !enrollment.retired && enrollment.bindingId == entry.bindingId &&
                enrollment.bindingRevision == entry.revision
            ) row.copy(enrollment = enrollment.copy(
                retired = true, endpoint = null, p256dh = null, auth = null,
            )) else row
        }
        commit(old.copy(
            enrollments = rows,
            retirementOutbox = old.retirementOutbox + wire,
            bindingTombstones = old.bindingTombstones + wire,
        ))
        true
    }

    /** Ownerless legacy source events are deliberately not mapped onto this multi-owner registry. */
    internal fun enqueueRetirement(event: ProxyBindingRetirement): Boolean {
        val serverId = event.serverId ?: return false
        val incarnation = event.credentialIncarnation ?: return false
        return enqueueRetirement(PushRetirementOutboxEntry(
            ServerId.parse(serverId), incarnation, event.bindingId, event.revision,
        ))
    }

    internal fun pendingRetirements(): List<PushRetirementOutboxEntry> = synchronized(PROCESS_LOCK) {
        readState().retirementOutbox.map { it.toEntry() }
    }

    /** ACKs only one exact event; a stale or owner-mismatched acknowledgement is inert. */
    internal fun acknowledgeRetirement(entry: PushRetirementOutboxEntry): Boolean = synchronized(PROCESS_LOCK) {
        val old = readState()
        val index = old.retirementOutbox.indexOf(entry.toWire())
        if (index < 0) return@synchronized false
        val pending = old.retirementOutbox.toMutableList().also { it.removeAt(index) }
        commit(old.copy(retirementOutbox = pending))
        true
    }

    /** Retires only the exact captured owner; sibling enrollments and their watermarks survive. */
    internal fun retire(owner: NativePushOwner): PushEnrollment? = synchronized(PROCESS_LOCK) {
        val old = readState()
        val rowIndex = old.enrollments.indexOfLast { it.owner == owner && !it.enrollment.retired }
        if (rowIndex < 0) return@synchronized old.enrollments.lastOrNull { it.owner == owner }?.enrollment
        val prior = old.enrollments[rowIndex]
        val retired = prior.enrollment.copy(
            retired = true,
            endpoint = null,
            p256dh = null,
            auth = null,
        )
        val rows = old.enrollments.toMutableList().also { it[rowIndex] = prior.copy(enrollment = retired) }
        commit(old.copy(enrollments = rows))
        retired
    }

    /** Fresh encrypted readback ACK even when this exact owner had no enrollment. */
    internal fun retireExactOwner(owner: NativePushOwner): Boolean = synchronized(PROCESS_LOCK) {
        try {
            val old = readState()
            val rows = old.enrollments.map { row -> if (row.owner == owner) row.copy(enrollment = row.enrollment.copy(
                retired = true, endpoint = null, p256dh = null, auth = null)) else row }
            val next = old.copy(enrollments = rows)
            commit(next)
            readState() == next && readState().enrollments.filter { it.owner == owner }.all { it.enrollment.retired }
        } catch (_: Exception) { false }
    }

    /**
     * Retire only the captured enrollment instance. A successor for the same credential owner is
     * independent, even when a disable/unregistered/startup callback still holds its predecessor.
     * Returning an existing tombstone permits exact-instance cleanup retries without reactivation.
     */
    internal fun retireInstance(owner: NativePushOwner, instance: String): PushEnrollment? = synchronized(PROCESS_LOCK) {
        val old = readState()
        val index = old.enrollments.indexOfFirst { it.owner == owner && it.enrollment.instance == instance }
        if (index < 0) return@synchronized null
        val prior = old.enrollments[index]
        if (prior.enrollment.retired) return@synchronized prior.enrollment
        val retired = prior.enrollment.copy(retired = true, endpoint = null, p256dh = null, auth = null)
        val rows = old.enrollments.toMutableList().also { it[index] = prior.copy(enrollment = retired) }
        commit(old.copy(enrollments = rows))
        retired
    }

    /**
     * Dormant MS-027 bridge for the legacy singleton. It accepts only a complete exact witness;
     * a missing incarnation is never inferred from origin, token hash, or enrollment instance.
     */
    internal fun importLegacyExact(legacy: PushEnrollment, owner: NativePushOwner): Boolean = synchronized(PROCESS_LOCK) {
        if (!owner.matches(legacy)) return@synchronized false
        validateEnrollment(legacy)
        val old = readState()
        if (old.enrollments.any {
                it.enrollment.instance == legacy.instance || it.owner == owner ||
                    (it.owner.origin == legacy.origin &&
                        it.owner.credentialIncarnation == legacy.incarnation &&
                        it.owner.credentialHash == legacy.credentialHash)
            }
        ) return@synchronized false
        if (!legacy.retired && legacy.bindingId != null && old.bindingTombstones.any {
                it.serverId == owner.serverId.value && it.credentialIncarnation == owner.credentialIncarnation &&
                    it.bindingId == legacy.bindingId && it.revision == legacy.bindingRevision
            }
        ) return@synchronized false
        if (legacy.registrationId != null && old.enrollments.any {
                it.owner == owner && legacy.registrationId in it.registrationHistory
            }
        ) return@synchronized false
        require(old.enrollments.size < MAX_ENROLLMENTS) { "Push enrollment registry capacity is exhausted" }
        commit(old.copy(enrollments = old.enrollments + OwnedEnrollment.of(owner, legacy)))
        true
    }

    /** Exact startup mapping and its receipt share one encrypted/read-back registry commit. */
    internal fun reconcileStartupMigration(
        source: com.lateapex.collie.data.StartupMigrationSource,
        legacy: LegacyPushMigrationCapture,
    ): com.lateapex.collie.data.StartupMigrationStepResult = synchronized(PROCESS_LOCK) {
        val old = readState()
        val binding = com.lateapex.collie.data.migrationDigest("push-startup-v1", source.migrationId,
            source.sourceProof.envelopeDigest, source.importedServerId?.value.orEmpty(),
            source.originalIncarnation.orEmpty(), source.originalOwner?.storageIdentity.orEmpty())
        old.startupMigration?.let {
            check(it.binding == binding && it.receipt.sourceDigest == legacy.digest) { "Push startup source changed" }
            check(it.receipt.targetDigest == migrationTargetDigest(old.copy(startupMigration = null))) { "Push startup target changed" }
            return@synchronized com.lateapex.collie.data.StartupMigrationStepResult.Reconciled(it.receipt)
        }
        val original = legacy.enrollment
        original?.let(::validateEnrollment)
        val connection = source.connection
        val owner = if (source.importedServerId != null && source.originalIncarnation != null && connection != null && connection.isPaired)
            NativePushOwner(source.importedServerId, source.originalIncarnation, connection.origin.value,
                java.security.MessageDigest.getInstance("SHA-256").digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray())
                    .joinToString("") { "%02x".format(it.toInt() and 255) }) else null
        val matched = owner != null && original != null && owner.matches(original)
        var next = old
        var mapped = 0
        var quarantined = if (original != null && !matched) 1 else 0
        if (matched) {
            val exactOwner = requireNotNull(owner)
            val exact = requireNotNull(original)
            check(old.enrollments.none { it.enrollment.instance == exact.instance || it.owner == exactOwner ||
                it.owner.origin == exact.origin && it.owner.credentialIncarnation == exact.incarnation && it.owner.credentialHash == exact.credentialHash }) {
                "Push startup target conflicts with existing owner custody"
            }
            check(exact.bindingId == null || old.bindingTombstones.none { it.serverId == exactOwner.serverId.value &&
                it.credentialIncarnation == exactOwner.credentialIncarnation && it.bindingId == exact.bindingId && it.revision == exact.bindingRevision })
            next = next.copy(enrollments = next.enrollments + OwnedEnrollment.of(exactOwner, exact))
            mapped++
        }
        for (event in legacy.retirements) {
            val exactOwner = owner
            val provenBinding = matched && exactOwner != null && original?.bindingId == event.bindingId && original.bindingRevision == event.revision
            val qualifiedMatches = event.serverId == null && event.credentialIncarnation == null ||
                exactOwner != null && event.serverId == exactOwner.serverId.value && event.credentialIncarnation == exactOwner.credentialIncarnation
            if (!provenBinding || !qualifiedMatches) { quarantined++; continue }
            val wire = PushRetirementOutboxEntry(requireNotNull(exactOwner).serverId, exactOwner.credentialIncarnation, event.bindingId, event.revision).toWire()
            val rows = next.enrollments.map { row ->
                if (row.owner == exactOwner && row.enrollment.bindingId == event.bindingId && row.enrollment.bindingRevision == event.revision)
                    row.copy(enrollment = row.enrollment.copy(retired = true, endpoint = null, p256dh = null, auth = null)) else row
            }
            next = next.copy(enrollments = rows,
                retirementOutbox = (next.retirementOutbox + wire).distinct(), bindingTombstones = (next.bindingTombstones + wire).distinct())
            mapped++
        }
        val receipt = com.lateapex.collie.data.StartupMigrationStepReceipt("native-push", mapped, quarantined,
            legacy.digest, migrationTargetDigest(next))
        commit(next.copy(startupMigration = PushStartupMigration(binding, receipt)))
        com.lateapex.collie.data.StartupMigrationStepResult.Reconciled(receipt)
    }

    private fun migrationTargetDigest(state: PushRegistryState): String = com.lateapex.collie.data.migrationDigest(
        "push-startup-target-v1", json.encodeToString(PushRegistryState.serializer(), state.copy(startupMigration = null)))

    private fun readState(): PushRegistryState {
        if (!file.baseFile.exists()) return PushRegistryState()
        try {
            val bytes = file.openRead().use { it.readNBytes(MAX_ENVELOPE_BYTES + 1) }
            if (bytes.size !in MIN_ENVELOPE_BYTES..MAX_ENVELOPE_BYTES) throw PushRegistryRecoveryException("Push registry size is invalid")
            val clear = cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, IV_BYTES), bytes.copyOfRange(IV_BYTES, bytes.size)))
            val state = json.decodeFromString<PushRegistryState>(clear.decodeToString())
            validateState(state)
            return state
        } catch (failure: PushRegistryRecoveryException) {
            throw failure
        } catch (_: Exception) {
            throw PushRegistryRecoveryException("Encrypted push registry is corrupt or unsupported")
        }
    }

    private fun commit(state: PushRegistryState) {
        validateState(state)
        val bytes = cipher.encrypt(json.encodeToString(PushRegistryState.serializer(), state).encodeToByteArray())
        require(bytes.iv.size == IV_BYTES && bytes.ciphertext.size + IV_BYTES <= MAX_ENVELOPE_BYTES) {
            "Push registry exceeds its encrypted storage bound"
        }
        beforeCommitForTesting()
        val stream = file.startWrite()
        try {
            stream.write(bytes.iv)
            stream.write(bytes.ciphertext)
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw IllegalStateException("Unable to commit encrypted push registry", failure)
        }
        val readBack = readState()
        check(readBack == state) { "Push registry commit did not read back as written" }
    }

    private fun validateState(state: PushRegistryState) {
        if (state.version != FORMAT_VERSION) throw PushRegistryRecoveryException("Push registry version is unsupported")
        require(state.enrollments.size <= MAX_ENROLLMENTS) { "Push registry enrollment count exceeds its bound" }
        require(state.enrollments.map { it.enrollment.instance }.toSet().size == state.enrollments.size) {
            "Push registry contains duplicate enrollment instances"
        }
        require(state.enrollments.groupBy { it.owner }.values.all { entries -> entries.count { !it.enrollment.retired } <= 1 }) {
            "Push registry contains multiple active enrollments for one owner"
        }
        require(state.enrollments.sumOf { it.registrationHistory.size } <= MAX_REGISTRATION_RESERVATIONS) {
            "Push registration history capacity is exhausted"
        }
        require(state.enrollments.sumOf { row -> row.registrationLedgers.values.sumOf { it.size } } <= MAX_ARCHIVED_SEQUENCES) {
            "Push replay history capacity is exhausted"
        }
        require(state.enrollments.groupBy { it.owner }.values.all { entries ->
            val reservations = entries.flatMap { it.registrationHistory }
            reservations.toSet().size == reservations.size
        }) { "Push registry reuses a registration ID across enrollment instances" }
        require(state.retirementOutbox.size <= MAX_RETIREMENTS && state.bindingTombstones.size <= MAX_RETIREMENTS)
        require(state.retirementOutbox.toSet().size == state.retirementOutbox.size)
        require(state.bindingTombstones.toSet().size == state.bindingTombstones.size)
        require(state.retirementOutbox.all { it in state.bindingTombstones })
        state.retirementOutbox.forEach { it.toEntry() }
        state.bindingTombstones.forEach { it.toEntry() }
        state.enrollments.forEach {
            require(it.owner.matches(it.enrollment)) { "Push registry owner witness disagrees with enrollment" }
            require(it.registrationHistory.all(REGISTRATION::matches))
            require(it.registrationLedgers.keys == it.registrationHistory) { "Push registry lost registration replay history" }
            it.registrationLedgers.values.forEach(::validateSequences)
            require(it.enrollment.registrationId == null || it.enrollment.registrationId in it.registrationHistory) {
                "Push registry lost its current registration reservation"
            }
            require(it.enrollment.sequences == it.enrollment.registrationId?.let(it.registrationLedgers::get).orEmpty()) {
                "Push registry current replay ledger disagrees with its registration"
            }
            validateEnrollment(it.enrollment)
        }
    }

    private fun validateEnrollment(enrollment: PushEnrollment) {
        require(enrollment.instance.matches(INSTANCE) && enrollment.origin.length <= MAX_ORIGIN_LENGTH)
        validateSequences(enrollment.sequences)
        require(enrollment.registrationId != null || enrollment.sequences.isEmpty())
        require(enrollment.endpoint == null || enrollment.endpoint.length <= MAX_ENDPOINT_LENGTH)
        require(enrollment.p256dh == null || enrollment.p256dh.length <= MAX_KEY_LENGTH)
        require(enrollment.auth == null || enrollment.auth.length <= MAX_KEY_LENGTH)
        require(enrollment.registrationId == null || enrollment.registrationId.matches(REGISTRATION))
        require(enrollment.signingPublicKey == null || enrollment.signingPublicKey.length <= MAX_KEY_LENGTH)
        require(enrollment.bindingId == null || enrollment.bindingId.matches(BINDING_ID))
        require(enrollment.bindingRevision == null || enrollment.bindingRevision >= 0)
    }

    private fun validateSequences(sequences: Map<String, Long>) {
        require(sequences.size <= MAX_SEQUENCES)
        require(sequences.all { (slot, sequence) -> slot.length in 1..128 && sequence >= 0 })
    }

    @Serializable
    private data class OwnedEnrollment(
        val serverId: String,
        val credentialIncarnation: String,
        val origin: String,
        val credentialHash: String,
        val enrollment: PushEnrollment,
        // Required in this unreleased format: missing history cannot safely imply no prior IDs.
        // Reservations outlive rotation and retirement; only this instance may reuse its own ID.
        val registrationHistory: Set<String>,
        val registrationLedgers: Map<String, Map<String, Long>>,
    ) {
        val owner: NativePushOwner
            get() = NativePushOwner(ServerId.parse(serverId), credentialIncarnation, origin, credentialHash)

        companion object {
            fun of(owner: NativePushOwner, enrollment: PushEnrollment) = OwnedEnrollment(
                owner.serverId.value, owner.credentialIncarnation, owner.origin, owner.credentialHash, enrollment,
                setOfNotNull(enrollment.registrationId),
                enrollment.registrationId?.let { mapOf(it to enrollment.sequences) }.orEmpty(),
            )
        }
    }

    @Serializable
    private data class PushRegistryState(
        val version: Int = FORMAT_VERSION,
        val enrollments: List<OwnedEnrollment> = emptyList(),
        val retirementOutbox: List<PushRetirementOutboxWire> = emptyList(),
        val bindingTombstones: List<PushRetirementOutboxWire> = emptyList(),
        val startupMigration: PushStartupMigration? = null,
    )
    @Serializable private data class PushStartupMigration(val binding: String,
        val receipt: com.lateapex.collie.data.StartupMigrationStepReceipt)

    companion object {
        private const val FILE_NAME = "native-push-owner-registry-v1"
        private const val KEY_ALIAS = "com.lateapex.collie.push.registry.v1"
        private const val ASSOCIATED_DATA = "collie.native-push-owner-registry.v1"
        private const val FORMAT_VERSION = 1
        private const val IV_BYTES = 12
        private const val MIN_ENVELOPE_BYTES = IV_BYTES + 2
        private const val MAX_ENVELOPE_BYTES = 256 * 1024
        private const val MAX_ENROLLMENTS = 64
        private const val MAX_REGISTRATION_RESERVATIONS = 256
        private const val MAX_SEQUENCES = 128
        private const val MAX_ARCHIVED_SEQUENCES = MAX_ENROLLMENTS * MAX_SEQUENCES
        private const val MAX_RETIREMENTS = 128
        private const val MAX_ORIGIN_LENGTH = 2048
        private const val MAX_ENDPOINT_LENGTH = 8192
        private const val MAX_KEY_LENGTH = 4096
        private val INSTANCE = Regex("[A-Za-z0-9_-]{1,128}")
        private val REGISTRATION = Regex("[A-Za-z0-9_-]{16,128}")
        private val BINDING_ID = Regex("[A-Za-z0-9_-]{16,64}")
        private val PROCESS_LOCK = Any()
    }
}

/** Fixed-owner adapter used by receiver/callback work captured for one committed enrollment. */
internal class OwnerBoundNativePushStore(
    private val registry: NativePushRegistry,
    val owner: NativePushOwner,
) : NativePushEnrollmentStore {
    override fun read(): PushEnrollment? = registry.read(owner)

    override fun write(state: PushEnrollment) {
        check(owner.matches(state)) { "Callback enrollment does not belong to its captured owner" }
        registry.write(owner, state)
    }

    override fun compareAndSet(expected: PushEnrollment, replacement: PushEnrollment): Boolean =
        registry.compareAndSet(owner, expected, replacement)

    fun readInstance(instance: String): PushEnrollment? = registry.readInstance(owner, instance)
    fun registrationWatermarks(instance: String, registrationId: String): Map<String, Long>? =
        registry.registrationWatermarks(owner, instance, registrationId)
}

internal class PushRegistryRecoveryException(message: String) : IllegalStateException(message)
