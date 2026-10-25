package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

/** A serializable snapshot of the authority and exact request body for one launch-like action. */
@Serializable
data class FrozenLaunchIntent(
    val requestId: String,
    val origin: String,
    val mount: String,
    /** Capture-time actor fence; process-local and deliberately not a durable replay identity. */
    val connectionGeneration: Long,
    val pairedDeviceIdentity: String,
    /** Capture-time actor fence; same-owner lead takeover does not change durable request ownership. */
    val leadEpoch: Long,
    val host: String?,
    val session: String?,
    val subjectIdentity: String?,
    val operation: String,
    /** Captured capability mode; legacy one-shot records can never be upgraded by later config. */
    val receiptMode: LaunchIntentReceiptMode = LaunchIntentReceiptMode.ownerBound,
    /** Stable route target (for example a workspace ID), when the HTTP path is target-specific. */
    val targetIdentity: String? = null,
    /** Exact removal evidence retained privately; never included in the wire request. */
    val plannedWorktreePath: String? = null,
    val plannedWorktreeBranch: String? = null,
    /** The user's explicit consent to skip prompts, frozen with this exact request. */
    val confirmedNoPrompts: Boolean,
    /** Canonical JSON bytes, represented as UTF-8 text and encrypted at rest. */
    val canonicalBody: String,
    val bodySha256: String = LaunchIntentStore.sha256(canonicalBody),
    /** Inert saved-server destination captured alongside this exact original operation. */
    val credentialIncarnation: String? = null,
    val savedServerRoute: SavedServerCustodyRoute? = null,
    /** Startup routing proof is inert and preserves a missing original operation incarnation. */
    val startupRouting: StartupMutationRouting? = null,
) {
    override fun toString(): String =
        "FrozenLaunchIntent(requestId=$requestId, operation=$operation, bodySha256=$bodySha256, canonicalBody=<redacted>)"
}

@Serializable
enum class LaunchIntentState { pending, unknown, succeeded, refused }

@Serializable
enum class LaunchIntentReceiptMode { ownerBound, legacyInitialOnly }

@Serializable
data class StoredLaunchIntent(
    val intent: FrozenLaunchIntent,
    val state: LaunchIntentState,
    /** Optional non-secret receipt reference; never store a bearer or response body here. */
    val receiptReference: String? = null,
)

sealed interface ReserveIntentResult {
    data class Reserved(val record: StoredLaunchIntent) : ReserveIntentResult
    data class Existing(val record: StoredLaunchIntent) : ReserveIntentResult
    data class Unresolved(val record: StoredLaunchIntent) : ReserveIntentResult
    data object Mismatch : ReserveIntentResult
    data object Retired : ReserveIntentResult
}

/**
 * Encrypted local journal for non-replayable remote intents. A pending record found at process
 * startup becomes unknown: the server may have acted before the process died. The store never
 * retries or replaces an unknown intent automatically.
 *
 * The supplied cipher should use a dedicated Android Keystore alias for this store.
 */
class LaunchIntentStore(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreCipher(alias = KEY_ALIAS),
    private val json: Json = Json,
    preferencesOverride: SharedPreferences? = null,
) {
    private val preferences: SharedPreferences =
        preferencesOverride ?: context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val migration = StartupMutationState(context, "launch-intents", cipher)
    internal val startupMigrationStateForTesting get() = migration
    private val records = linkedMapOf<String, StoredLaunchIntent>()
    private var unavailable = false
    private val retiredOwners = linkedSetOf<String>()
    private val retiredRoutes = linkedSetOf<String>()
    @Volatile internal var beforeReserveForTesting: () -> Unit = {}

    init {
        try { if (migration.read("clear-legacy-source") { null } == "pending") finishLegacyClear() }
        catch (_: Exception) { unavailable = true }
        read()
        if (!unavailable) recoverPendingAsUnknown()
    }

    @Synchronized
    fun all(): List<StoredLaunchIntent> {
        checkAvailable()
        return records.values.filter { it.intent.savedServerRoute == null }
    }

    @Synchronized fun all(route: SavedServerCustodyRoute): List<StoredLaunchIntent> {
        checkAvailable()
        return records.values.filter { it.intent.savedServerRoute == route }
    }

    @Synchronized
    fun get(requestId: String): StoredLaunchIntent? {
        checkAvailable()
        return records[recordKey(null, requestId)]
    }

    @Synchronized fun get(route: SavedServerCustodyRoute, requestId: String): StoredLaunchIntent? {
        checkAvailable()
        return records[recordKey(route, requestId)]
    }

    /** Retire private request bodies when pairing is explicitly removed or authoritatively revoked. */
    @Synchronized
    fun clear() {
        try {
            check(migration.write(mapOf("clear-legacy-source" to "pending")) {
                preferences.edit().remove(RECORD).remove(RETIRED_RECORD).commit()
            }) { "Unable to retire encrypted launch intents" }
            finishLegacyClear()
            records.clear()
            retiredOwners.clear()
            retiredRoutes.clear()
            unavailable = false
        } catch (error: Exception) {
            unavailable = true
            throw error
        }
    }

    private fun finishLegacyClear() {
        check(preferences.edit().remove(RECORD).remove(RETIRED_RECORD).commit()) { "Legacy launch body cleanup requires recovery" }
        check(migration.write(emptyMap()) { true })
    }

    /** Atomic durable retirement of the ENTRY owner. A delayed A ACK cannot erase B's barrier. */
    @Synchronized
    fun retireOwned(owner: ScopedCustodyOwner, originalLegacyGeneration: Long? = null): Int {
        checkAvailable()
        val next = records.values.filterNot { record -> record.intent.savedServerRoute == null &&
            record.intent.origin == owner.origin && record.intent.mount == owner.mount &&
                record.intent.pairedDeviceIdentity == owner.pairedDeviceIdentity &&
                (originalLegacyGeneration == null || record.intent.connectionGeneration == originalLegacyGeneration)
        }
        val removed = records.size - next.size
        val retired = ownerHash(owner.origin, owner.mount, owner.pairedDeviceIdentity, originalLegacyGeneration)
        if (removed == 0 && retired in retiredOwners) return 0
        // Serialized with reservation, including a zero-row purge. Bounds do not weaken the
        // immutable production predicate: an evicted old owner still fails original admission.
        val nextOwners = (retiredOwners + retired).toList().takeLast(MAX_RETIRED_OWNERS).toSet()
        try { persist(next, nextOwners) } catch (error: Exception) {
            unavailable = true
            throw error
        }
        records.clear()
        next.forEach { records[recordKey(it.intent)] = it }
        retiredOwners.clear(); retiredOwners.addAll(nextOwners)
        return removed
    }

    /**
     * Retire only this inert saved destination; marker remains when no row existed. Call only for
     * explicit committed saved-server/credential removal; lane disposal, navigation or scope
     * changes, and ordinary authentication freezes must preserve unresolved UNKNOWN custody.
     */
    @Synchronized
    fun retireSavedServer(route: SavedServerCustodyRoute): Int {
        // Adopted AtomicFile authority can be freshly validated after a failed ACK or another
        // handle's sibling commit. Never recover from failed legacy preference memory.
        val refreshed = migration.retireFromCommitted { values ->
            val fresh = values[RECORD]?.let { decodeRetirementRecords(it) } ?: emptyList()
            val fences = values[RETIRED_RECORD]?.let { decodeRetirementFences(it) } ?: RetiredOwnerList(emptyList())
            val next = fresh.filterNot { it.intent.savedServerRoute == route }
            val routes = fences.routes.toSet() + routeRetirementKey(route)
            require(routes.size <= MAX_RETIRED_ROUTES)
            values.toMutableMap().apply {
                put(RECORD, sealRetirement(RecordList.serializer(), RecordList(next)))
                put(RETIRED_RECORD, sealRetirement(RetiredOwnerList.serializer(), RetiredOwnerList(fences.owners, routes.toList())))
            }
        }
        if (refreshed != null) {
            val fresh = decodeRetirementRecords(requireNotNull(refreshed[RECORD]))
            val fences = decodeRetirementFences(requireNotNull(refreshed[RETIRED_RECORD]))
            val removed = records.values.count { it.intent.savedServerRoute == route }
            records.clear(); fresh.forEach { records[recordKey(it.intent)] = it }
            retiredOwners.clear(); retiredOwners.addAll(fences.owners)
            retiredRoutes.clear(); retiredRoutes.addAll(fences.routes)
            unavailable = false
            return removed
        }
        checkAvailable()
        val next = records.values.filterNot { it.intent.savedServerRoute == route }
        val removed = records.size - next.size
        val retired = routeRetirementKey(route)
        if (removed == 0 && retired in retiredRoutes) return 0
        if (retired !in retiredRoutes && retiredRoutes.size >= MAX_RETIRED_ROUTES) {
            throw JournalLimitException("Launch route retirement limit reached; existing tombstones were retained")
        }
        val nextRoutes = retiredRoutes + retired
        try { persist(next, retiredOwners, nextRoutes) } catch (error: Exception) { unavailable = true; throw error }
        records.clear(); next.forEach { records[recordKey(it.intent)] = it }
        retiredRoutes.clear(); retiredRoutes.addAll(nextRoutes)
        return removed
    }

    /** Forget an uncertain request only after the user confirms the duplicate-risk disclosure. */
    @Synchronized
    fun abandonUnknown(requestId: String, expectedBodySha256: String): Boolean {
        checkAvailable()
        val current = records[recordKey(null, requestId)] ?: return false
        return abandonUnknownExact(current, requestId, expectedBodySha256)
    }

    @Synchronized
    fun abandonUnknown(route: SavedServerCustodyRoute, requestId: String, expectedBodySha256: String): Boolean {
        checkAvailable()
        val current = records[recordKey(route, requestId)] ?: return false
        return abandonUnknownExact(current, requestId, expectedBodySha256)
    }

    private fun abandonUnknownExact(current: StoredLaunchIntent, requestId: String, expectedBodySha256: String): Boolean {
        if (current.state != LaunchIntentState.unknown || current.intent.bodySha256 != expectedBodySha256) return false
        val next = records.values.filterNot { it.intent.requestId == requestId && it.intent.savedServerRoute == current.intent.savedServerRoute }
        try {
            persist(next)
        } catch (error: Exception) {
            unavailable = true
            throw error
        }
        records.remove(recordKey(current.intent))
        return true
    }

    /** Atomically reserve a request ID for one frozen authority and canonical body. */
    fun reserve(intent: FrozenLaunchIntent, originalAdmission: () -> Boolean = { true }): ReserveIntentResult {
        if (intent.savedServerRoute != null || intent.credentialIncarnation != null) return ReserveIntentResult.Retired
        return reserveExact(intent, originalAdmission)
    }

    @Synchronized
    fun reserve(route: SavedServerCustodyRoute, intent: FrozenLaunchIntent,
        originalAdmission: () -> Boolean = { true }): ReserveIntentResult {
        if (intent.savedServerRoute != null && intent.savedServerRoute != route) return ReserveIntentResult.Retired
        if (intent.origin != route.originalScopedCustodyOwner.origin || intent.mount != route.originalScopedCustodyOwner.mount ||
            intent.pairedDeviceIdentity != route.originalScopedCustodyOwner.pairedDeviceIdentity) return ReserveIntentResult.Retired
        return reserveExact(intent.copy(credentialIncarnation = route.credentialIncarnation, savedServerRoute = route), originalAdmission)
    }

    private fun reserveExact(intent: FrozenLaunchIntent, originalAdmission: () -> Boolean): ReserveIntentResult {
        beforeReserveForTesting()
        return synchronized(this) {
        checkAvailable()
        requireValidIntent(intent)
        if (intent.savedServerRoute != null && routeRetirementKey(intent.savedServerRoute) in retiredRoutes) return@synchronized ReserveIntentResult.Retired
        if (ownerHash(intent.origin, intent.mount, intent.pairedDeviceIdentity) in retiredOwners ||
            ownerHash(intent.origin, intent.mount, intent.pairedDeviceIdentity, intent.connectionGeneration) in retiredOwners || !originalAdmission()) return@synchronized ReserveIntentResult.Retired
        require(intent.bodySha256 == sha256(intent.canonicalBody))
        val key = recordKey(intent)
        val prior = records[key]
        if (prior != null) {
            return@synchronized if (prior.intent == intent) ReserveIntentResult.Existing(prior) else ReserveIntentResult.Mismatch
        }
        val unresolved = records.values.firstOrNull { record ->
            (record.state == LaunchIntentState.pending || record.state == LaunchIntentState.unknown) &&
                sameAdmissionScope(record.intent, intent)
        }
        if (unresolved != null) return@synchronized ReserveIntentResult.Unresolved(unresolved)
        check(records.size < MAX_RECORDS) { "Launch intent journal is full; resolve or retain its existing intents" }
        val record = StoredLaunchIntent(intent, LaunchIntentState.pending)
        try {
            persist(records.values.toList() + record)
        } catch (error: Exception) {
            if (error !is JournalLimitException) unavailable = true
            throw error
        }
        records[key] = record
        ReserveIntentResult.Reserved(record)
        }
    }

    /** Update only the state for a matching immutable intent; there is no transition back to pending. */
    @Synchronized
    fun transition(
        requestId: String,
        expectedBodySha256: String,
        state: LaunchIntentState,
        receiptReference: String? = null,
    ): StoredLaunchIntent? {
        checkAvailable()
        val current = records[recordKey(null, requestId)] ?: return null
        return transitionExact(current, requestId, expectedBodySha256, state, receiptReference)
    }

    @Synchronized
    fun transition(route: SavedServerCustodyRoute, requestId: String, expectedBodySha256: String,
        state: LaunchIntentState, receiptReference: String? = null): StoredLaunchIntent? {
        checkAvailable()
        val current = records[recordKey(route, requestId)] ?: return null
        return transitionExact(current, requestId, expectedBodySha256, state, receiptReference)
    }

    private fun transitionExact(current: StoredLaunchIntent, requestId: String, expectedBodySha256: String,
        state: LaunchIntentState, receiptReference: String?): StoredLaunchIntent? {
        if (current.intent.bodySha256 != expectedBodySha256) return null
        if (current.state == LaunchIntentState.succeeded || current.state == LaunchIntentState.refused) {
            return current.takeIf { state == current.state && (receiptReference == null || receiptReference == current.receiptReference) }
        }
        if (receiptReference != null && !RECEIPT_REFERENCE.matches(receiptReference)) return null
        val allowed = when (current.state) {
            LaunchIntentState.pending -> state != LaunchIntentState.pending
            // A refusal of a deliberate replay says only that this attempt was rejected. It
            // cannot establish that the original attempt had no effect, so unknown custody may
            // resolve only when the owner returns an authoritative success receipt.
            LaunchIntentState.unknown -> state == LaunchIntentState.succeeded
            LaunchIntentState.succeeded, LaunchIntentState.refused -> state == current.state
        }
        if (!allowed) return null
        val updated = current.copy(state = state, receiptReference = receiptReference ?: current.receiptReference)
        try {
            persist(records.values.map { if (recordKey(it.intent) == recordKey(current.intent)) updated else it })
        } catch (error: Exception) {
            unavailable = true
            throw error
        }
        records[recordKey(current.intent)] = updated
        return updated
    }

    /** Exact legacy ownership maps routing only; operation fences/body/receipt mode stay intact. */
    @Synchronized internal fun reconcileStartupMigration(source: StartupMigrationSource): StartupMigrationStepResult {
        if (unavailable) return StartupMigrationStepResult.Unavailable
        return try {
            migration.existing(source)?.let { cleanupMappedMigrationSources(); return StartupMigrationStepResult.Reconciled(it) }
            val route = source.importedRoute
            val original = records.values.toList()
            val matched = original.filter { it.intent.savedServerRoute == null && source.importedServerId != null && source.originalOwner != null &&
                it.intent.origin == source.originalOwner.origin && it.intent.mount == source.originalOwner.mount &&
                it.intent.pairedDeviceIdentity == source.originalOwner.pairedDeviceIdentity }
            val next = original.map { if (it in matched) it.copy(intent = it.intent.copy(savedServerRoute = route, startupRouting = StartupMutationRouting.from(source)),
                state = if (it.state == LaunchIntentState.pending) LaunchIntentState.unknown else it.state) else it }
            require(next.map { recordKey(it.intent) }.distinct().size == next.size)
            val receipt = migration.reconcile(source, matched.size, original.count { it.intent.savedServerRoute == null } - matched.size) { persist(next) }
            records.clear(); next.forEach { records[recordKey(it.intent)] = it }
            cleanupMappedMigrationSources()
            StartupMigrationStepResult.Reconciled(receipt)
        } catch (_: Exception) { unavailable = true; StartupMigrationStepResult.Unavailable }
    }

    private fun cleanupMappedMigrationSources() = cleanupStartupMutationPreference(preferences, RECORD, cipher, json,
        mapOf("records" to records.values.filter { it.intent.startupRouting != null || it.intent.savedServerRoute != null }
            .map { json.encodeToJsonElement(StoredLaunchIntent.serializer(), it) }))

    private fun recoverPendingAsUnknown() {
        val recovered = records.values.map { record ->
            if (record.state == LaunchIntentState.pending) record.copy(state = LaunchIntentState.unknown) else record
        }
        if (recovered != records.values.toList()) {
            try {
                persist(recovered)
                records.clear()
                recovered.forEach { record -> records[recordKey(record.intent)] = record }
            } catch (_: Exception) {
                unavailable = true
            }
        }
    }

    private fun read() {
        try {
            migration.read(RETIRED_RECORD) { preferences.getString(RETIRED_RECORD, null) }?.let { encoded ->
                require(encoded.length <= MAX_ENVELOPE_CHARS)
                val envelope = json.decodeFromString(Envelope.serializer(), encoded)
                require(envelope.version == VERSION && envelope.iv.length == IV_BASE64_CHARS && envelope.ciphertext.length in MIN_CIPHERTEXT_BASE64_CHARS..MAX_CIPHERTEXT_BASE64_CHARS)
                val clear = cipher.decrypt(CipherEnvelope(Base64.decode(envelope.iv, Base64.NO_WRAP), Base64.decode(envelope.ciphertext, Base64.NO_WRAP)))
                val retired = try { require(clear.size <= MAX_JOURNAL_BYTES); json.decodeFromString(RetiredOwnerList.serializer(), clear.decodeToString()) } finally { clear.fill(0) }
                val owners = retired.owners
                require(owners.size <= MAX_RETIRED_OWNERS && owners.distinct().size == owners.size && owners.all { it.matches(Regex("[0-9a-f]{64}")) })
                require(retired.routes.size <= MAX_RETIRED_ROUTES && retired.routes.distinct().size == retired.routes.size && retired.routes.all { it.matches(Regex("[0-9a-f]{64}")) })
                retiredOwners.addAll(owners)
                retiredRoutes.addAll(retired.routes)
            }
        } catch (_: Exception) { unavailable = true; return }
        val encoded = try { migration.read(RECORD) { preferences.getString(RECORD, null) } } catch (_: Exception) { unavailable = true; return } ?: return
        try {
            require(encoded.length <= MAX_ENVELOPE_CHARS)
            val envelope = json.decodeFromString(Envelope.serializer(), encoded)
            require(envelope.version == VERSION)
            require(envelope.iv.length == IV_BASE64_CHARS)
            require(envelope.ciphertext.length in MIN_CIPHERTEXT_BASE64_CHARS..MAX_CIPHERTEXT_BASE64_CHARS)
            val clear = cipher.decrypt(
                CipherEnvelope(
                    Base64.decode(envelope.iv, Base64.NO_WRAP),
                    Base64.decode(envelope.ciphertext, Base64.NO_WRAP),
                ),
            )
            require(clear.size <= MAX_JOURNAL_BYTES)
            val stored = json.decodeFromString(RecordList.serializer(), clear.decodeToString())
            val validated = linkedMapOf<String, StoredLaunchIntent>()
            require(stored.records.size <= MAX_RECORDS)
            stored.records.forEach { record ->
                requireValidIntent(record.intent)
                require(record.intent.bodySha256 == sha256(record.intent.canonicalBody))
                require(record.receiptReference == null || RECEIPT_REFERENCE.matches(record.receiptReference))
                require(validated.put(recordKey(record.intent), record) == null)
            }
            require(serializedSize(validated.values.toList()) <= MAX_JOURNAL_BYTES)
            records.putAll(validated)
        } catch (_: Exception) {
            // Keep the unreadable envelope and fail closed. Deleting it could permit a duplicate.
            unavailable = true
        }
    }

    private fun retirementClear(encoded: String): ByteArray {
        require(encoded.length <= MAX_ENVELOPE_CHARS)
        val envelope = json.decodeFromString(Envelope.serializer(), encoded)
        require(envelope.version == VERSION && envelope.iv.length == IV_BASE64_CHARS &&
            envelope.ciphertext.length in MIN_CIPHERTEXT_BASE64_CHARS..MAX_CIPHERTEXT_BASE64_CHARS)
        return cipher.decrypt(CipherEnvelope(Base64.decode(envelope.iv, Base64.NO_WRAP), Base64.decode(envelope.ciphertext, Base64.NO_WRAP))).also {
            require(it.size <= MAX_JOURNAL_BYTES)
        }
    }
    private fun decodeRetirementRecords(encoded: String): List<StoredLaunchIntent> {
        val clear = retirementClear(encoded)
        val rows = try { json.decodeFromString(RecordList.serializer(), clear.decodeToString(throwOnInvalidSequence = true)).records }
            finally { clear.fill(0) }
        require(rows.size <= MAX_RECORDS && rows.distinctBy { recordKey(it.intent) }.size == rows.size)
        rows.forEach { row -> requireValidIntent(row.intent); require(row.intent.bodySha256 == sha256(row.intent.canonicalBody))
            require(row.receiptReference == null || RECEIPT_REFERENCE.matches(row.receiptReference)) }
        require(serializedSize(rows) <= MAX_JOURNAL_BYTES)
        return rows
    }
    private fun decodeRetirementFences(encoded: String): RetiredOwnerList {
        val clear = retirementClear(encoded)
        return try { json.decodeFromString(RetiredOwnerList.serializer(), clear.decodeToString(throwOnInvalidSequence = true)).also {
            require(it.owners.size <= MAX_RETIRED_OWNERS && it.owners.distinct().size == it.owners.size && it.owners.all { key -> key.matches(Regex("[a-f0-9]{64}")) })
            require(it.routes.size <= MAX_RETIRED_ROUTES && it.routes.distinct().size == it.routes.size && it.routes.all { key -> key.matches(Regex("[a-f0-9]{64}")) })
        } } finally { clear.fill(0) }
    }
    private fun <T> sealRetirement(serializer: kotlinx.serialization.KSerializer<T>, value: T): String {
        val clear = json.encodeToString(serializer, value).encodeToByteArray()
        require(clear.size <= MAX_JOURNAL_BYTES)
        if (value is RecordList) require(reservedResolutionHeadroom(value.records) <= MAX_JOURNAL_BYTES - clear.size)
        val encrypted = try { cipher.encrypt(clear) } finally { clear.fill(0) }
        require(encrypted.iv.size == IV_BYTES && encrypted.ciphertext.size <= MAX_CIPHERTEXT_BYTES)
        return json.encodeToString(Envelope.serializer(), Envelope(VERSION,
            Base64.encodeToString(encrypted.iv, Base64.NO_WRAP), Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP)))
            .also { require(it.length <= MAX_ENVELOPE_CHARS) }
    }

    private fun persist(next: List<StoredLaunchIntent>, owners: Set<String> = retiredOwners, routes: Set<String> = retiredRoutes) {
        if (next.size > MAX_RECORDS) throw JournalLimitException("Launch intent journal is full; existing intents were retained")
        val clear = json.encodeToString(RecordList.serializer(), RecordList(next)).encodeToByteArray()
        if (clear.size > MAX_JOURNAL_BYTES || reservedResolutionHeadroom(next) > MAX_JOURNAL_BYTES - clear.size) {
            throw JournalLimitException("Launch intent journal size limit reached; existing intents were retained with resolution headroom")
        }
        val encrypted = cipher.encrypt(clear)
        require(encrypted.iv.size == IV_BYTES)
        require(encrypted.ciphertext.size <= MAX_CIPHERTEXT_BYTES)
        val encoded = json.encodeToString(
            Envelope.serializer(),
            Envelope(
                version = VERSION,
                iv = Base64.encodeToString(encrypted.iv, Base64.NO_WRAP),
                ciphertext = Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP),
            ),
        )
        check(encoded.length <= MAX_ENVELOPE_CHARS)
        val values = linkedMapOf(RECORD to encoded)
        val editor = preferences.edit().putString(RECORD, encoded)
        if (owners.isNotEmpty() || routes.isNotEmpty()) {
            val retiredClear = json.encodeToString(RetiredOwnerList.serializer(), RetiredOwnerList(owners.toList(), routes.toList())).encodeToByteArray()
            require(owners.size <= MAX_RETIRED_OWNERS && routes.size <= MAX_RETIRED_ROUTES && retiredClear.size <= MAX_JOURNAL_BYTES)
            val retired = try { cipher.encrypt(retiredClear) } finally { retiredClear.fill(0) }
            require(retired.iv.size == IV_BYTES && retired.ciphertext.size <= MAX_CIPHERTEXT_BYTES)
            val retiredEncoded = json.encodeToString(Envelope.serializer(), Envelope(VERSION, Base64.encodeToString(retired.iv, Base64.NO_WRAP), Base64.encodeToString(retired.ciphertext, Base64.NO_WRAP)))
            require(retiredEncoded.length <= MAX_ENVELOPE_CHARS)
            values[RETIRED_RECORD] = retiredEncoded
            editor.putString(RETIRED_RECORD, retiredEncoded)
        } else editor.remove(RETIRED_RECORD)
        check(migration.write(values) { editor.commit() }) {
            "Unable to persist encrypted launch intents"
        }
    }

    private fun requireValidIntent(intent: FrozenLaunchIntent) {
        require(REQUEST_ID.matches(intent.requestId))
        require(intent.origin.isNotBlank() && intent.origin.length <= MAX_IDENTITY_CHARS)
        require(intent.mount.isNotBlank() && intent.mount.length <= MAX_IDENTITY_CHARS)
        require(intent.pairedDeviceIdentity.isNotBlank() && intent.pairedDeviceIdentity.length <= MAX_IDENTITY_CHARS)
        require((intent.savedServerRoute == null && intent.credentialIncarnation == null) ||
            (intent.savedServerRoute != null && (intent.credentialIncarnation == null || intent.credentialIncarnation == intent.savedServerRoute.credentialIncarnation) &&
                intent.origin == intent.savedServerRoute.originalScopedCustodyOwner.origin &&
                intent.mount == intent.savedServerRoute.originalScopedCustodyOwner.mount &&
                intent.pairedDeviceIdentity == intent.savedServerRoute.originalScopedCustodyOwner.pairedDeviceIdentity))
        require(intent.operation.isNotBlank() && intent.operation.length <= MAX_OPERATION_CHARS)
        require(intent.targetIdentity == null || (intent.targetIdentity.isNotBlank() && intent.targetIdentity.length <= MAX_IDENTITY_CHARS))
        require(intent.plannedWorktreePath == null || (intent.operation == "worktree.remove" && intent.plannedWorktreePath.length in 2..4096 && intent.plannedWorktreePath.startsWith("/") && intent.plannedWorktreePath.none(Char::isISOControl)))
        require(intent.plannedWorktreeBranch == null || (intent.operation == "worktree.remove" && intent.plannedWorktreeBranch.length in 1..256 && intent.plannedWorktreeBranch.none(Char::isISOControl)))
        require(intent.canonicalBody.isNotBlank() && intent.canonicalBody.length <= MAX_BODY_CHARS)
        require(intent.connectionGeneration >= 0L && intent.leadEpoch >= 0L)
        require(intent.host == null || (intent.host.isNotBlank() && intent.host.length <= MAX_IDENTITY_CHARS))
        require(intent.session == null || (intent.session.isNotBlank() && intent.session.length <= MAX_IDENTITY_CHARS))
        require(intent.subjectIdentity == null || (intent.subjectIdentity.isNotBlank() && intent.subjectIdentity.length <= MAX_IDENTITY_CHARS))
    }

    /** One uncertain action blocks every new effect for the same stable authority and subject. */
    private fun sameAdmissionScope(first: FrozenLaunchIntent, second: FrozenLaunchIntent): Boolean =
        first.origin == second.origin && first.mount == second.mount &&
            first.pairedDeviceIdentity == second.pairedDeviceIdentity && first.host == second.host &&
            first.session == second.session && first.subjectIdentity == second.subjectIdentity &&
            (first.savedServerRoute == null || second.savedServerRoute == null || first.savedServerRoute == second.savedServerRoute)

    private fun routeRetirementKey(route: SavedServerCustodyRoute): String = sha256(
        "saved-server-launch-retirement-v1:${route.routeHash}:${route.ownerHash}")

    private fun recordKey(intent: FrozenLaunchIntent): String = recordKey(intent.savedServerRoute, intent.requestId)
    private fun recordKey(route: SavedServerCustodyRoute?, requestId: String): String =
        if (route == null) requestId else "route:${route.routeHash}:${route.ownerHash}:$requestId"

    private fun serializedSize(next: List<StoredLaunchIntent>): Int =
        json.encodeToString(RecordList.serializer(), RecordList(next)).encodeToByteArray().size

    private fun reservedResolutionHeadroom(next: List<StoredLaunchIntent>): Int =
        // A null reference is omitted by the serializer. Resolving it can add the 256-byte value,
        // JSON key/separator/quotes (23 bytes), and the longest state growth (pending→succeeded,
        // 2 bytes). Keep this exact maximum reserved for every unresolved row.
        next.sumOf { if (it.receiptReference == null) RESOLUTION_HEADROOM_BYTES else 0 }

    private class JournalLimitException(message: String) : IllegalStateException(message)

    private fun checkAvailable() {
        check(!unavailable) { "Encrypted launch intent journal is unreadable; refusing new intents" }
    }

    private fun ownerHash(origin: String, mount: String, pairedIdentity: String, legacyGeneration: Long? = null): String =
        sha256((listOf(origin, mount, pairedIdentity) + listOfNotNull(legacyGeneration?.toString())).joinToString("") { "${it.encodeToByteArray().size}:$it" })

    @Serializable
    private data class RetiredOwnerList(val owners: List<String>, val routes: List<String> = emptyList())

    @Serializable
    private data class RecordList(val records: List<StoredLaunchIntent>)

    @Serializable
    private data class Envelope(val version: Int, val iv: String, val ciphertext: String)

    companion object {
        private const val PREFERENCES = "collie_launch_intents"
        private const val RECORD = "encrypted_records"
        private const val RETIRED_RECORD = "encrypted_retired_owners"
        private const val MAX_RETIRED_OWNERS = 4096
        private const val MAX_RETIRED_ROUTES = 128
        private const val VERSION = 1
        private const val KEY_ALIAS = "com.lateapex.collie.launch-intents.v1"
        private const val MAX_RECORDS = 128
        private const val MAX_BODY_CHARS = 8_192
        private const val MAX_JOURNAL_BYTES = 512 * 1_024
        private const val MAX_IDENTITY_CHARS = 2_048
        private const val MAX_OPERATION_CHARS = 128
        private const val MAX_RECEIPT_REFERENCE_CHARS = 256
        private const val RECEIPT_JSON_FIELD_OVERHEAD = 23
        private const val TERMINAL_STATE_GROWTH_BYTES = 2
        private const val RESOLUTION_HEADROOM_BYTES =
            MAX_RECEIPT_REFERENCE_CHARS + RECEIPT_JSON_FIELD_OVERHEAD + TERMINAL_STATE_GROWTH_BYTES
        private const val IV_BYTES = 12
        private const val IV_BASE64_CHARS = 16
        private const val MIN_CIPHERTEXT_BASE64_CHARS = 24
        private const val MAX_CIPHERTEXT_BYTES = MAX_JOURNAL_BYTES + 16
        private const val MAX_CIPHERTEXT_BASE64_CHARS = ((MAX_CIPHERTEXT_BYTES + 2) / 3) * 4
        private const val MAX_ENVELOPE_CHARS = MAX_CIPHERTEXT_BASE64_CHARS + 128
        private val REQUEST_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
        private val RECEIPT_REFERENCE = Regex("^[A-Za-z0-9._:-]{1,$MAX_RECEIPT_REFERENCE_CHARS}$")

        fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray())
            .joinToString("") { byte -> "%02x".format(byte) }
    }
}

/**
 * After adoption this file is the store's source of truth, including later ordinary writes.
 * Original preferences remain untouched as recovery evidence, never a fallback once adopted.
 * Full encrypted payload and immutable source receipt share one AtomicFile commit/read-back.
 */
internal class StartupMutationState(context: Context, private val stepId: String, private val cipher: SecretCipher,
    private val maximumBytes: Int = 2 * 1024 * 1024) {
    private val file = android.util.AtomicFile(java.io.File(context.noBackupFilesDir, "startup-mutation-$stepId-v1"))
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    private val sourceLock = synchronized(sourceLocks) { sourceLocks.getOrPut(file.baseFile.absolutePath) { Any() } }
    private var observed: State? = null
    private var observedSource = false
    private var capturing = false
    private var captured: Map<String, String>? = null
    @Volatile internal var beforeCommitForTesting: () -> Unit = {}
    @Volatile internal var afterCommitForTesting: () -> Unit = {}

    @Synchronized fun read(key: String, legacy: () -> String?): String? = synchronized(sourceLock) {
        val current = state()
        if (observedSource) check(current == observed) { "Mutation source changed outside this handle" }
        else { observed = current; observedSource = true }
        if (current != null) current.values[key] else if (exists()) null else legacy()
    }
    /** Noncached compact-index clients serialize all consumers separately, then validate the
     * current authenticated source. Cached payload stores must keep using strict read/write. */
    @Synchronized fun readCurrent(key: String): String? = synchronized(sourceLock) {
        val current = state()
        observed = current; observedSource = true
        current?.values?.get(key)
    }
    @Synchronized fun write(values: Map<String, String>, legacy: () -> Boolean): Boolean = synchronized(sourceLock) {
        if (capturing) { captured = values.toMap(); return@synchronized true }
        val prior = state()
        if (observedSource && prior != observed) return@synchronized false
        if (prior == null) return@synchronized legacy()
        commit(prior.copy(values = values.toMap()))
        true
    }
    /** Fresh authenticated adopted payload only; no failed SharedPreferences memory fallback. */
    @Synchronized fun retireFromCommitted(transform: (Map<String, String>) -> Map<String, String>): Map<String, String>? = synchronized(sourceLock) {
        val prior = state() ?: return@synchronized null
        val next = prior.copy(values = transform(prior.values.toMap()).toMap())
        commit(next)
        next.values.toMap()
    }
    @Synchronized fun adopted(): Boolean = synchronized(sourceLock) { state() != null }
    @Synchronized fun existing(source: StartupMigrationSource): StartupMigrationStepReceipt? = synchronized(sourceLock) {
        state()?.let { check(it.binding == binding(source)) { "Mutation migration source changed" }; it.receipt }
    }
    @Synchronized fun reconcile(source: StartupMigrationSource, mapped: Int, quarantined: Int, prepare: () -> Unit): StartupMigrationStepReceipt = synchronized(sourceLock) {
        existing(source)?.let { return@synchronized it }
        check(!capturing)
        captured = null; capturing = true
        try { prepare() } finally { capturing = false }
        val values = requireNotNull(captured); captured = null
        val bound = binding(source)
        val target = migrationDigest(*values.toSortedMap().flatMap { listOf(it.key, it.value) }.toTypedArray())
        val receipt = StartupMigrationStepReceipt(stepId, mapped, quarantined, bound, target)
        commit(State(bound, receipt, values))
        receipt
    }
    private fun binding(source: StartupMigrationSource) = migrationDigest("startup-mutation-v1", stepId,
        source.migrationId, source.sourceProof.envelopeDigest, source.sourceProof.credentialDigest.orEmpty(),
        source.importedServerId?.value.orEmpty(), source.originalIncarnation.orEmpty(),
        source.originalOwner?.origin.orEmpty(), source.originalOwner?.mount.orEmpty(),
        source.originalOwner?.pairedDeviceIdentity.orEmpty())
    private fun exists() = file.baseFile.exists() || java.io.File(file.baseFile.path + ".bak").exists()
    private fun state(): State? {
        if (!exists()) return null
        val bytes = file.openRead().use { it.readNBytes(maximumBytes + 1) }
        require(bytes.size in 29..maximumBytes)
        val clear = cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size)))
        return try {
            require(clear.size <= maximumBytes - 64)
            json.decodeFromString(State.serializer(), clear.decodeToString(throwOnInvalidSequence = true)).also {
                require(it.schema == 1 && it.binding.matches(Regex("[a-f0-9]{64}")) && it.receipt.stepId == stepId &&
                    it.receipt.sourceDigest == it.binding && it.values.size <= 16)
            }
        } finally { clear.fill(0) }
    }
    private fun commit(value: State) = synchronized(sourceLock) {
        require(value.schema == 1 && value.binding.matches(Regex("[a-f0-9]{64}")) && value.receipt.stepId == stepId &&
            value.receipt.sourceDigest == value.binding && value.values.size <= 16)
        val clear = json.encodeToString(State.serializer(), value).encodeToByteArray()
        require(clear.size <= maximumBytes - 64)
        val encrypted = try { cipher.encrypt(clear) } finally { clear.fill(0) }
        require(encrypted.iv.size == 12 && encrypted.ciphertext.size <= maximumBytes - 12)
        beforeCommitForTesting()
        val stream = file.startWrite()
        try { stream.write(encrypted.iv); stream.write(encrypted.ciphertext); stream.fd.sync(); file.finishWrite(stream) }
        catch (error: Exception) { file.failWrite(stream); throw error }
        check(state() == value) { "Mutation migration read-back failed" }
        observed = value; observedSource = true
        afterCommitForTesting()
    }
    private companion object { val sourceLocks = mutableMapOf<String, Any>() }
    @Serializable private data class State(val binding: String, val receipt: StartupMigrationStepReceipt,
        val values: Map<String, String>, val schema: Int = 1)
}

/** Durable routing provenance, deliberately distinct from an original operation incarnation. */
@Serializable
data class StartupMutationRouting(val serverId: String, val sourceEnvelopeDigest: String,
    val originalOwner: ScopedCustodyOwner, val historicalCredentialIncarnation: String?) {
    init {
        com.lateapex.collie.domain.ServerId.parse(serverId)
        require(sourceEnvelopeDigest.matches(Regex("[a-f0-9]{64}")))
        require(historicalCredentialIncarnation == null || java.util.UUID.fromString(historicalCredentialIncarnation).toString() == historicalCredentialIncarnation)
    }
    override fun toString() = "StartupMutationRouting(<redacted>)"
    companion object {
        internal fun from(source: StartupMigrationSource) = StartupMutationRouting(requireNotNull(source.importedServerId).value,
            source.sourceProof.envelopeDigest, requireNotNull(source.originalOwner), source.originalIncarnation)
    }
}

/** Remove only exact copied mapped source rows after the adopted encrypted authority read-back. */
internal fun cleanupStartupMutationPreference(
    preferences: SharedPreferences, key: String, cipher: SecretCipher, json: Json,
    copied: Map<String, List<kotlinx.serialization.json.JsonElement>>,
) {
    if (copied.values.all { it.isEmpty() }) return
    val original = preferences.getString(key, null)
    if (original == null) {
        // Even cached absence after a failed write needs a fresh durable acknowledgement.
        check(preferences.edit().remove(key).commit()) { "Mutation source absence requires recovery" }
        check(preferences.getString(key, null) == null)
        return
    }
    require(original.length <= 2 * 1024 * 1024)
    val envelope = json.parseToJsonElement(original) as kotlinx.serialization.json.JsonObject
    val iv = (envelope.getValue("iv") as kotlinx.serialization.json.JsonPrimitive).content
    val body = (envelope.getValue("ciphertext") as kotlinx.serialization.json.JsonPrimitive).content
    val clear = cipher.decrypt(CipherEnvelope(Base64.decode(iv, Base64.NO_WRAP), Base64.decode(body, Base64.NO_WRAP)))
    val payload = try { json.parseToJsonElement(clear.decodeToString(throwOnInvalidSequence = true)) as kotlinx.serialization.json.JsonObject }
        finally { clear.fill(0) }
    fun normalized(element: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement = when (element) {
        is kotlinx.serialization.json.JsonObject -> kotlinx.serialization.json.JsonObject(element.filterKeys {
            it !in setOf("savedServerRoute", "startupRouting")
        }.mapValues { (name, value) ->
            if (name == "state" && value == kotlinx.serialization.json.JsonPrimitive("pending")) kotlinx.serialization.json.JsonPrimitive("unknown") else normalized(value)
        } + if (("actionJson" in element || "attemptId" in element) && "state" !in element)
            mapOf("state" to kotlinx.serialization.json.JsonPrimitive("unknown")) else emptyMap())
        is kotlinx.serialization.json.JsonArray -> kotlinx.serialization.json.JsonArray(element.map(::normalized))
        else -> element
    }
    fun compatible(old: kotlinx.serialization.json.JsonElement, target: kotlinx.serialization.json.JsonElement): Boolean {
        if (old !is kotlinx.serialization.json.JsonObject || target !is kotlinx.serialization.json.JsonObject) return true
        val oldRoute = old["savedServerRoute"]
        if (oldRoute != null && oldRoute != kotlinx.serialization.json.JsonNull && oldRoute != target["savedServerRoute"]) return false
        return old.entries.all { (name, value) -> target[name]?.let { compatible(value, it) } ?: true }
    }
    val next = kotlinx.serialization.json.JsonObject(payload.mapValues { (name, value) ->
        val targets = copied[name] ?: return@mapValues value
        val array = value as kotlinx.serialization.json.JsonArray
        kotlinx.serialization.json.JsonArray(array.filterNot { old -> targets.any { compatible(old, it) && normalized(old) == normalized(it) } })
    })
    val sealed = cipher.encrypt(next.toString().encodeToByteArray())
    val replacement = kotlinx.serialization.json.JsonObject(envelope + mapOf(
        "iv" to kotlinx.serialization.json.JsonPrimitive(Base64.encodeToString(sealed.iv, Base64.NO_WRAP)),
        "ciphertext" to kotlinx.serialization.json.JsonPrimitive(Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP)),
    )).toString()
    check(preferences.getString(key, null) == original) { "Mutation source changed before cleanup" }
    val committed = try { preferences.edit().putString(key, replacement).commit() } catch (_: Exception) { false }
    if (!committed) {
        // Android may mutate its read cache before a false/throw. Restore only the exact attempted
        // value; a concurrently changed successor is independent evidence and must survive.
        val current = preferences.getString(key, null)
        if (current == replacement) {
            val restored = try { preferences.edit().putString(key, original).commit() } catch (_: Exception) { false }
            check(restored && preferences.getString(key, null) == original) { "Mutation source rollback requires recovery" }
        }
        error("Mutation source cleanup requires recovery")
    }
    check(preferences.getString(key, null) == replacement)
}
