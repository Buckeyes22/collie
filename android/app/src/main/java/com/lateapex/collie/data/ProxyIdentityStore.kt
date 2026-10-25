package com.lateapex.collie.data

import android.content.Context
import android.util.Base64
import com.lateapex.collie.auth.ProxyProfile
import com.lateapex.collie.auth.ProxyBindingRetirement
import com.lateapex.collie.domain.ServerId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
class ProxyTokens(val accessToken: String, val refreshToken: String?, val subject: String, val expiresAt: Long,
    val thumbprint: String, val nonce: String, val bindingId: String? = null, val bindingRevision: Long? = null) {
    override fun toString() = "ProxyTokens(<redacted>)"
}
@Serializable
class ProxyTransaction(val state: String, val nonce: String, val verifier: String, val expiresAt: Long,
    val connectionIdentity: String, val connectionGeneration: Long, val processIdentity: String, val custody: ScopedCustodyVersion? = null) {
    override fun toString() = "ProxyTransaction(<redacted>)"
}
/** The enrollment witness survives access-token expiry and same-identity refresh. */
@Serializable
internal data class ProxyBindingWitness(val issuer: String, val subject: String, val thumbprint: String,
    val bindingId: String, val revision: Long)
internal class ProxyCustodyLease internal constructor(internal val epoch: Long, internal val revision: String?,
    internal val lane: LaneId? = null, internal val publication: ScopedCustodyVersion? = null,
    internal val publicationId: String? = null, internal val slot: String = "legacy")
@Serializable
internal class ProxyRecord(val schema: Int = 1, val origin: String, val connectionIdentity: String, val profile: String,
    val tokens: ProxyTokens? = null, val transaction: ProxyTransaction? = null, val revision: String = java.util.UUID.randomUUID().toString(), val binding: ProxyBindingWitness? = null, val custody: ScopedCustodyVersion? = null,
    val serverId: String? = null, val credentialIncarnation: String? = null) {
    override fun toString() = "ProxyRecord(<redacted>)"
}
@Serializable
private data class ProxyEnvelope(val version: Int = 1, val iv: String, val ciphertext: String)
@Serializable
private data class ProxyMigrationProof(val schema: Int = 2, val migrationId: String,
    val envelopeDigest: String, val route: SavedServerCustodyRoute?, val receipt: StartupMigrationStepReceipt,
    val legacyRecordDigest: String, val legacyOutboxDigest: String, val remainingOutboxDigest: String)

/** Identity credentials never share pairing ciphertext or the pairing key. Synchronous commit is
 * the consume-before-exchange boundary; no callbacks/network/view work occur under this monitor. */
class ProxyIdentityStore(context: Context, private val cipher: SecretCipher, private val json: Json,
    preferencesOverride: android.content.SharedPreferences? = null) {
    private val prefs = preferencesOverride ?: context.applicationContext.getSharedPreferences("collie_proxy_identity_v1", Context.MODE_PRIVATE)
    private val custodyLock = synchronized(custodyLocks) { custodyLocks.getOrPut(prefs) { Any() } }
    private val migrationProof = VerifiedEncryptedStateFile(context, "proxy-startup-migration-v1", cipher,
        ProxyMigrationProof.serializer()) { require(it.schema == 2) }
    private val epochs = mutableMapOf<String, Long>()
    // Live publication custody is independent for each lane. Never persisted or restored.
    private data class LivePublication(val version: ScopedCustodyVersion, val id: String = java.util.UUID.randomUUID().toString())
    private val lanePublications = mutableMapOf<Pair<String, LaneId>, LivePublication>()
    private val unavailable = mutableSetOf<String>()
    private val ownerTuples = mutableMapOf<String, Pair<String, String>>()
    @Volatile internal var afterMigrationTargetReadbackForTesting: () -> Unit = {}
    @Volatile internal var afterMigrationProofReadbackForTesting: () -> Unit = {}
    @Volatile internal var afterMigrationCleanupForTesting: () -> Unit = {}
    /** Local copying only. Historical transaction custody is preserved, never renewed. */
    @Synchronized internal fun reconcileLegacyExact(source: StartupMigrationSource): StartupMigrationStepResult { return synchronized(custodyLock) {
        return try {
        migrationProof.read()?.let { return verifyAndFinishMigration(source, it) }
        val old = record()
        val outbox = pendingRetirements(LEGACY_PROXY_SLOT)
        val sourceText = listOf(old?.let { json.encodeToString(ProxyRecord.serializer(), it) }.orEmpty(),
            json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), outbox))
        val sourceDigest = migrationDigest(*sourceText.toTypedArray())
        val route = source.importedRoute
        val eligible = old != null && route != null && old.serverId == null && old.credentialIncarnation == null &&
            old.origin == route.originalScopedCustodyOwner.origin && old.connectionIdentity == route.originalScopedCustodyOwner.pairedDeviceIdentity &&
            listOfNotNull(old.custody, old.transaction?.custody).all {
                it.owner == route.originalScopedCustodyOwner && it.connectionIncarnation == route.credentialIncarnation
            }
        val mapped = if (eligible) old!!.let { ProxyRecord(it.schema, it.origin, it.connectionIdentity,
            it.profile, it.tokens, it.transaction, it.revision, it.binding, it.custody,
            route!!.serverId.value, route.credentialIncarnation) } else null
        // Legacy outbox rows have only binding IDs/revisions. Only the matching encrypted
        // binding supplies an independent owner witness; the others remain quarantined.
        val bindingId = old?.binding?.bindingId ?: old?.tokens?.bindingId
        val bindingRevision = old?.binding?.revision ?: old?.tokens?.bindingRevision
        val mappedOutbox = if (mapped == null) emptyList() else outbox.filter {
            it.bindingId == bindingId && it.revision == bindingRevision
        }.map { ProxyBindingRetirement(it.bindingId, it.revision, mapped.serverId, mapped.credentialIncarnation) }
        val canonicalRecord = mapped?.let { json.encodeToString(ProxyRecord.serializer(), it) }.orEmpty()
        val canonicalOutbox = json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), mappedOutbox)
        val receipt = StartupMigrationStepReceipt("proxy-identity", (if (mapped != null) 1 else 0) + mappedOutbox.size,
            (if (old != null && mapped == null) 1 else 0) + outbox.size - mappedOutbox.size,
            sourceDigest, migrationDigest(canonicalRecord, canonicalOutbox))
        val remainingOutbox = outbox.filterNot { oldEvent -> mappedOutbox.any { it.bindingId == oldEvent.bindingId && it.revision == oldEvent.revision } }
        val proof = ProxyMigrationProof(migrationId = source.migrationId, envelopeDigest = source.sourceProof.envelopeDigest,
            route = if (mapped != null) route else null, receipt = receipt,
            legacyRecordDigest = migrationDigest(sourceText[0]), legacyOutboxDigest = migrationDigest(sourceText[1]),
            remainingOutboxDigest = migrationDigest(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), remainingOutbox)))
        if (mapped != null) {
            val slot = slotFor(mapped.serverId!!, mapped.credentialIncarnation!!)
            val existing = record(slot)
            val existingOutbox = pendingRetirements(slot)
            check(existing == null || json.encodeToString(ProxyRecord.serializer(), existing) == canonicalRecord)
            check(existingOutbox.isEmpty() || existingOutbox == mappedOutbox)
            run {
                val keys = listOf(recordKey(slot), retirementKey(slot))
                val before = keys.associateWith { prefs.getString(it, null) }
                val editor = prefs.edit().putString(keys[0], seal(canonicalRecord)).putString(keys[1], seal(canonicalOutbox))
                val committed = try { editor.commit() } catch (_: Exception) { false }
                if (!committed) {
                    val restore = prefs.edit()
                    before.forEach { (key, value) -> if (value == null) restore.remove(key) else restore.putString(key, value) }
                    try { restore.commit() } catch (_: Exception) { /* Keep the failed step unavailable. */ }
                    error("Proxy migration persistence refused")
                }
            }
            check(json.encodeToString(ProxyRecord.serializer(), requireNotNull(record(slot))) == canonicalRecord)
            check(pendingRetirements(slot) == mappedOutbox)
        }
        afterMigrationTargetReadbackForTesting()
        migrationProof.write(proof)
        check(migrationProof.read() == proof)
        afterMigrationProofReadbackForTesting()
        verifyAndFinishMigration(source, proof)
        } catch (_: Exception) { StartupMigrationStepResult.Unavailable }

    } }

    /** Only fingerprints survive in the receipt; copied access/refresh tokens are not retained
     * in a migration sidecar after explicit owner cleanup. */
    private fun verifyAndFinishMigration(source: StartupMigrationSource, proof: ProxyMigrationProof): StartupMigrationStepResult {
        require(proof.migrationId == source.migrationId && proof.envelopeDigest == source.sourceProof.envelopeDigest)
        val listSerializer = kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer())
        val route = proof.route
        if (route == null) {
            val original = record()?.let { json.encodeToString(ProxyRecord.serializer(), it) }.orEmpty()
            val outbox = json.encodeToString(listSerializer, pendingRetirements(LEGACY_PROXY_SLOT))
            require(migrationDigest(original, outbox) == proof.receipt.sourceDigest)
            return StartupMigrationStepResult.Reconciled(proof.receipt)
        }
        require(route == source.importedRoute)
        val slot = slotFor(route.serverId.value, route.credentialIncarnation)
        val mapped = requireNotNull(record(slot))
        val targetOutbox = pendingRetirements(slot)
        require(migrationDigest(json.encodeToString(ProxyRecord.serializer(), mapped), json.encodeToString(listSerializer, targetOutbox)) == proof.receipt.targetDigest)
        val old = record()
        if (old != null) require(migrationDigest(json.encodeToString(ProxyRecord.serializer(), old)) == proof.legacyRecordDigest)
        val oldOutbox = pendingRetirements(LEGACY_PROXY_SLOT)
        val currentDigest = migrationDigest(json.encodeToString(listSerializer, oldOutbox))
        require(currentDigest == proof.legacyOutboxDigest || currentDigest == proof.remainingOutboxDigest)
        val remaining = oldOutbox.filterNot { event -> targetOutbox.any { it.bindingId == event.bindingId && it.revision == event.revision } }
        require(migrationDigest(json.encodeToString(listSerializer, remaining)) == proof.remainingOutboxDigest)
        run {
            val oldRecordRaw = prefs.getString(recordKey(LEGACY_PROXY_SLOT), null)
            val oldOutboxRaw = prefs.getString(retirementKey(LEGACY_PROXY_SLOT), null)
            val editor = prefs.edit().remove(recordKey(LEGACY_PROXY_SLOT)).putString(retirementKey(LEGACY_PROXY_SLOT), seal(json.encodeToString(listSerializer, remaining)))
            val committed = try { editor.commit() } catch (_: Exception) { false }
            if (!committed) {
                val restore = prefs.edit()
                if (oldRecordRaw == null) restore.remove(recordKey(LEGACY_PROXY_SLOT)) else restore.putString(recordKey(LEGACY_PROXY_SLOT), oldRecordRaw)
                if (oldOutboxRaw == null) restore.remove(retirementKey(LEGACY_PROXY_SLOT)) else restore.putString(retirementKey(LEGACY_PROXY_SLOT), oldOutboxRaw)
                try { restore.commit() } catch (_: Exception) { /* A later retry requires another commit. */ }
                error("Proxy migration cleanup refused")
            }
        }
        require(record() == null && migrationDigest(json.encodeToString(listSerializer, pendingRetirements(LEGACY_PROXY_SLOT))) == proof.remainingOutboxDigest)
        afterMigrationCleanupForTesting()
        return StartupMigrationStepResult.Reconciled(proof.receipt)
    }
    private fun checkAvailable(slot: String = LEGACY_PROXY_SLOT) { check(slot !in unavailable) { "Identity custody unavailable" } }
    @Synchronized internal fun capture(): Pair<ProxyCustodyLease, ProxyRecord?> {
        val record = record(); return ProxyCustodyLease(epoch(LEGACY_PROXY_SLOT), record?.revision) to record
    }
    @Synchronized internal fun current(lease: ProxyCustodyLease): Boolean = lease.slot !in unavailable && epoch(lease.slot) == lease.epoch && record(lease.slot)?.revision == lease.revision &&
        (lease.lane == null || lanePublications[lease.slot to lease.lane]?.let { it.version == lease.publication && it.id == lease.publicationId } == true)
    /** Called after outside-lock original actor admission. Version adoption changes only a record
     * whose origin/incarnation-bound identity already matches; no foreign profile/token is borrowed. */
    @Synchronized internal fun captureOwned(actor: ScopedReadContext): Pair<ProxyCustodyLease, ProxyRecord?> {
        val slot = ownerSlot(actor)
        checkAvailable(slot)
        var record = record(slot)
        val proposed = actor.custodyVersion
        val laneKey = slot to actor.laneId
        val livePrevious = lanePublications[laneKey]?.version
        check(livePrevious == null || proposed.connectionGeneration > livePrevious.connectionGeneration ||
            livePrevious.connectionIncarnation == proposed.connectionIncarnation &&
                proposed.connectionGeneration == livePrevious.connectionGeneration && proposed.navigationGeneration >= livePrevious.navigationGeneration) {
            "Identity actor retired"
        }
        if (record != null && record.origin == actor.key.origin && record.connectionIdentity == actor.key.pairedDeviceIdentity && record.custody != proposed) {
            val previous = record.custody
            // Reopening in a new process may adopt inert provenance after original actor admission.
            // In one process a sibling lane never replaces or orders the binding's copied stamp.
            // Navigation only changes this lane's in-memory lease, even when this lane originally
            // stamped the record. Rotating shared revision here would retire a sibling's lease.
            if (previous == null || previous.processIdentity != proposed.processIdentity) {
                check(previous == null || previous.connectionIncarnation == proposed.connectionIncarnation) { "Identity actor retired" }
                val next = record.copyCustody(custody = proposed)
                write(slot, next)
                record = next
            }
        }
        val live = lanePublications[laneKey]?.takeIf { it.version == proposed } ?: LivePublication(proposed)
        lanePublications[laneKey] = live
        return ProxyCustodyLease(epoch(slot), record?.revision, actor.laneId, proposed, live.id, slot) to record
    }
    /** Pure copied-owner comparison under this journal's monitor. Commit precedes lease retirement.
     * Unstamped legacy records cannot prove process/incarnation/lane. An admitted original actor
     * must first adopt exact provenance through captureOwned; retirement never invents it. */
    @Synchronized internal fun retireOwned(event: AuthorityRetirement, removeRecord: Boolean = false): Boolean {
        val slot = ownerSlot(event) ?: return false
        return retireOwnedInSlot(event, slot, removeRecord)
    }
    /** The singleton compatibility runtime has no authority over indexed owner records. */
    @Synchronized internal fun retireLegacy(event: AuthorityRetirement, removeRecord: Boolean = false): Boolean =
        retireOwnedInSlot(event, LEGACY_PROXY_SLOT, removeRecord)
    /** Explicit original owner route for callers that captured it with the retirement. */
    @Synchronized internal fun retireOwned(event: AuthorityRetirement, owner: LaneOwner, removeRecord: Boolean = false): Boolean {
        val slot = ownerSlot(event, owner) ?: return false
        return retireOwnedInSlot(event, slot, removeRecord)
    }
    private fun retireOwnedInSlot(event: AuthorityRetirement, slot: String, removeRecord: Boolean): Boolean { return synchronized(custodyLock) {
        checkAvailable(slot)
        val affectedLanes = lanePublications.filter { (key, publication) -> key.first == slot && event.affectsCustody(publication.version) }.keys.toList()
        affectedLanes.forEach(lanePublications::remove)
        val record = record(slot) ?: return affectedLanes.isNotEmpty()
        val copiedMatches = if (event.ownerWide) listOfNotNull(record.custody, record.transaction?.custody).any(event::affectsCustody)
            else (if (record.transaction != null) record.transaction.custody else record.custody)?.let(event::affectsCustody) == true
        val matches = recordMatchesEvent(record, event) && copiedMatches
        if (!matches) return affectedLanes.isNotEmpty()
        // A view-local cleanup never deletes a shared binding or retires another lane's transaction.
        if (!event.ownerWide && record.transaction == null) return affectedLanes.isNotEmpty()
        try {
            if (removeRecord && event.ownerWide) {
                val editor = prefs.edit().remove(recordKey(slot))
                val bindingId = record.binding?.bindingId ?: record.tokens?.bindingId
                val bindingRevision = record.binding?.revision ?: record.tokens?.bindingRevision
                if (bindingId != null && bindingRevision != null) {
                    require(bindingId.matches(Regex("[A-Za-z0-9_-]{16,64}")) && bindingRevision > 0)
                    val pending = pendingRetirements(slot).toMutableList()
                    val retirement = retirement(slot, bindingId, bindingRevision)
                    if (retirement !in pending) pending.add(retirement)
                    require(pending.size <= 256) { "Binding retirement acknowledgement required" }
                    editor.putString(retirementKey(slot), seal(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), pending)))
                }
                check(editor.commit()) { "Identity retirement persistence refused" }
            } else write(slot, record.copyCustody(transaction = null))
        } catch (failure: Exception) { unavailable.add(slot); throw failure }
        if (event.ownerWide) epochs[slot] = Math.addExact(epoch(slot), 1L)
        return true

    } }
    /** Cold exact route deletion. Missing/unproven copied ownership is preserved inert. */
    @Synchronized internal fun retireSavedServer(route: SavedServerCustodyRoute): Boolean = synchronized(custodyLock) { try {
        val slot = slotFor(route.serverId.value, route.credentialIncarnation)
        val originalRaw = prefs.getString(recordKey(slot), null)
        val original = readRecord(slot, originalRaw)
        val proved = original != null && original.serverId == route.serverId.value &&
            original.credentialIncarnation == route.credentialIncarnation && original.origin == route.originalScopedCustodyOwner.origin &&
            original.connectionIdentity == route.originalScopedCustodyOwner.pairedDeviceIdentity
        val pending = pendingRetirements(slot).toMutableList()
        if (proved) {
            val bindingId = original?.binding?.bindingId ?: original?.tokens?.bindingId
            val bindingRevision = original?.binding?.revision ?: original?.tokens?.bindingRevision
            if (bindingId != null && bindingRevision != null) {
                val event = ProxyBindingRetirement(bindingId, bindingRevision, route.serverId.value, route.credentialIncarnation)
                if (event !in pending) pending += event
            }
        }
        require(pending.size <= 256)
        val nonceKey = "retirement-ack:$slot"
        val nonce = java.util.UUID.randomUUID().toString()
        val editor = prefs.edit().putString(nonceKey, nonce).putString(retirementKey(slot),
            seal(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), pending)))
        if (proved || originalRaw == null) editor.remove(recordKey(slot)) else editor.putString(recordKey(slot), originalRaw)
        if (!editor.commit()) false else {
            val expectedRaw = if (proved) null else originalRaw
            val acknowledged = prefs.getString(nonceKey, null) == nonce && prefs.getString(recordKey(slot), null) == expectedRaw &&
                pendingRetirements(slot) == pending
            if (acknowledged) {
                lanePublications.keys.filter { it.first == slot }.forEach(lanePublications::remove)
                bumpEpoch(slot)
                unavailable.remove(slot)
            }
            acknowledged
        }
    } catch (_: Exception) { false } }

    @Synchronized internal fun suspendPresentation(actor: ScopedReadContext) {
        val slot = ownerSlot(actor)
        checkAvailable(slot)
        val key = slot to actor.laneId
        if (lanePublications[key]?.version == actor.custodyVersion) lanePublications.remove(key)
        // Opening the browser stops its Activity. End only the live presentation lease: the
        // one-shot transaction must survive that handoff for a freshly admitted callback.
    }
    @Synchronized internal fun suspendPresentation() { bumpEpoch(LEGACY_PROXY_SLOT); record()?.let { write(it.copyCustody()) } }
    /** Retirement changes the publication revision even after a callback consumed its transaction. */
    @Synchronized internal fun retire() {
        bumpEpoch(LEGACY_PROXY_SLOT)
        record()?.let { write(it.copyCustody(transaction = null)) }
    }
    @Synchronized internal fun commit(lease: ProxyCustodyLease, next: ProxyRecord, retirement: ProxyBindingRetirement? = null): Boolean { return synchronized(custodyLock) {
        if (!current(lease)) return false
        val ownedNext = if (lease.slot == LEGACY_PROXY_SLOT) next else {
            val owner = ownerTuples[lease.slot] ?: return false
            ProxyRecord(schema = next.schema, origin = next.origin, connectionIdentity = next.connectionIdentity,
                profile = next.profile, tokens = next.tokens, transaction = next.transaction, revision = next.revision,
                binding = next.binding, custody = next.custody,
                serverId = owner.first, credentialIncarnation = owner.second)
        }
        val editor = prefs.edit().putString(recordKey(lease.slot), seal(json.encodeToString(ProxyRecord.serializer(), ownedNext)))
        if (retirement != null) {
            val pending = pendingRetirements(lease.slot).toMutableList()
            val owner = ownerTuples[lease.slot]
            if (owner != null) require(retirement.serverId == owner.first && retirement.credentialIncarnation == owner.second)
            else require(retirement.serverId == null && retirement.credentialIncarnation == null)
            if (retirement !in pending) pending.add(retirement)
            require(pending.size <= 256) { "Binding retirement acknowledgement required" }
            editor.putString(retirementKey(lease.slot), seal(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), pending)))
        }
        try { check(editor.commit()) { "Identity custody commit refused" }; return true }
        catch (failure: Exception) { unavailable.add(lease.slot); throw failure }

    } }
    @Synchronized internal fun pendingRetirements(): List<ProxyBindingRetirement> {
        val slots = prefs.all.keys.mapNotNull { key -> when {
            key == "retirements" -> LEGACY_PROXY_SLOT
            key.startsWith("retirements:") -> key.removePrefix("retirements:")
            else -> null
        } }.distinct()
        return slots.flatMap(::pendingRetirements)
    }
    /** Exact compatibility lookup: indexed owner outboxes cannot block legacy recovery. */
    @Synchronized internal fun pendingLegacyRetirements(): List<ProxyBindingRetirement> =
        pendingRetirements(LEGACY_PROXY_SLOT)
    /** Exact captured owner lookup: another owner's corrupt outbox cannot block this recovery. */
    @Synchronized internal fun pendingRetirements(owner: LaneOwner): List<ProxyBindingRetirement> =
        pendingRetirements(slotFor(owner.serverId.value, owner.credentialIncarnation))
    @Synchronized private fun pendingRetirements(slot: String): List<ProxyBindingRetirement> = prefs.getString(retirementKey(slot), null)?.let { encoded ->
        // Corrupt encrypted retirement custody fails closed; never silently acknowledge it.
        json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), open(encoded))
            .also {
                require(it.size <= 256)
                if (slot != LEGACY_PROXY_SLOT) require(it.all { event -> ownerSlot(event) == slot })
                else require(it.all { event -> event.serverId == null && event.credentialIncarnation == null })
            }
    } ?: emptyList()
    @Synchronized internal fun acknowledgeRetirement(event: ProxyBindingRetirement) { return synchronized(custodyLock) {
        val slot = ownerSlot(event)
        val pending = pendingRetirements(slot).filterNot { it == event }
        try {
            check(prefs.edit().putString(retirementKey(slot), seal(json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ProxyBindingRetirement.serializer()), pending))).commit())
        } catch (failure: Exception) { unavailable.add(slot); throw failure }

    } }
    private fun seal(text: String): String {
        val clear = text.encodeToByteArray(); require(clear.size <= 128_000)
        val encrypted = try { cipher.encrypt(clear) } finally { clear.fill(0) }
        return json.encodeToString(ProxyEnvelope.serializer(), ProxyEnvelope(iv = Base64.encodeToString(encrypted.iv, Base64.NO_WRAP), ciphertext = Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP)))
    }
    private fun open(encoded: String): String {
        require(encoded.length <= 192_000)
        val envelope = json.decodeFromString(ProxyEnvelope.serializer(), encoded); require(envelope.version == 1)
        val clear = cipher.decrypt(CipherEnvelope(Base64.decode(envelope.iv, Base64.NO_WRAP), Base64.decode(envelope.ciphertext, Base64.NO_WRAP)))
        return try { require(clear.size <= 128_000); clear.toString(Charsets.UTF_8) } finally { clear.fill(0) }
    }
    @Synchronized fun hasCustody(): Boolean = prefs.contains(recordKey(LEGACY_PROXY_SLOT))
    @Synchronized internal fun hasCustody(actor: ScopedReadContext): Boolean = prefs.contains(recordKey(ownerSlot(actor)))
    @Synchronized internal fun record(): ProxyRecord? {
        return record(LEGACY_PROXY_SLOT)
    }
    @Synchronized internal fun record(actor: ScopedReadContext): ProxyRecord? = record(ownerSlot(actor))
    @Synchronized private fun record(slot: String): ProxyRecord? {
        checkAvailable(slot)
        return readRecord(slot, prefs.getString(recordKey(slot), null))
    }
    /** A fresh authenticated read is permitted only for exact durable-route cleanup recovery. */
    private fun readRecord(slot: String, encoded: String?): ProxyRecord? {
        if (encoded == null) return null
        if (encoded.length > 192_000) { unavailable.add(slot); error("Identity custody unavailable") }
        return try {
            val e = json.decodeFromString(ProxyEnvelope.serializer(), encoded); require(e.version == 1)
            val clear = cipher.decrypt(CipherEnvelope(Base64.decode(e.iv, Base64.NO_WRAP), Base64.decode(e.ciphertext, Base64.NO_WRAP)))
            try { require(clear.size <= 128_000); json.decodeFromString(ProxyRecord.serializer(), clear.toString(Charsets.UTF_8)).also {
                require(it.schema == 1); ProxyProfile.parse(it.profile)
                if (slot != LEGACY_PROXY_SLOT) require(it.serverId != null && it.credentialIncarnation != null && slotFor(it.serverId, it.credentialIncarnation) == slot)
            } }
            finally { clear.fill(0) }
        } catch (failure: Exception) { unavailable.add(slot); throw IllegalStateException("Identity custody unavailable", failure) }
    }
    @Synchronized internal fun write(record: ProxyRecord) {
        write(LEGACY_PROXY_SLOT, record)
    }
    @Synchronized private fun write(slot: String, record: ProxyRecord) { return synchronized(custodyLock) {
        checkAvailable(slot)
        if (slot != LEGACY_PROXY_SLOT) require(record.serverId != null && !record.credentialIncarnation.isNullOrBlank() && slotFor(record.serverId, record.credentialIncarnation) == slot)
        try { check(prefs.edit().putString(recordKey(slot), seal(json.encodeToString(ProxyRecord.serializer(), record))).commit()) }
        catch (failure: Exception) { unavailable.add(slot); throw failure }

    } }
    @Synchronized internal fun replace(expected: ProxyRecord, next: ProxyRecord): Boolean { return synchronized(custodyLock) {
        if (record()?.revision != expected.revision) return false
        write(next); return true

    } }
    @Synchronized internal fun clearIdentity(expected: ProxyRecord): Boolean = replace(expected, expected.copyCustody(tokens = null, transaction = null))
    @Synchronized internal fun remove(expected: ProxyRecord) { if (record()?.revision == expected.revision) clear() }
    @Synchronized fun clear() { return synchronized(custodyLock) { bumpEpoch(LEGACY_PROXY_SLOT); check(prefs.edit().remove(recordKey(LEGACY_PROXY_SLOT)).commit())
    } }
    @Synchronized fun clearIdentity() { record()?.let { write(it.copyCustody(tokens = null, transaction = null)) } }
    @Synchronized internal fun consume(state: String, identity: String, generation: Long, process: String, now: Long, custody: ScopedCustodyVersion? = null, actor: ScopedReadContext? = null): Pair<ProxyRecord, ProxyTransaction>? { return synchronized(custodyLock) {
        val slot = actor?.let(::ownerSlot) ?: LEGACY_PROXY_SLOT
        val r = record(slot) ?: return null; val t = r.transaction ?: return null
        if (t.state != state || t.connectionIdentity != identity || t.connectionGeneration != generation || t.processIdentity != process || t.expiresAt <= now || t.expiresAt - now > 5 * 60_000L) return null
        // An owner-indexed callback must prove the exact original copied custody. Missing legacy
        // provenance is inert and cannot become a wildcard for another lane or incarnation.
        if (actor?.committedServerId != null && (custody == null || t.custody == null || t.custody != custody)) return null
        if (custody != null && t.custody != null && t.custody != custody) return null
        val consumed = r.copyCustody(transaction = null)
        write(slot, consumed)
        return consumed to t

    } }

    private fun epoch(slot: String): Long = epochs[slot] ?: 0L
    private fun bumpEpoch(slot: String) { epochs[slot] = Math.addExact(epoch(slot), 1L) }
    private fun recordKey(slot: String): String = if (slot == LEGACY_PROXY_SLOT) "record" else "record:$slot"
    private fun retirementKey(slot: String): String = if (slot == LEGACY_PROXY_SLOT) "retirements" else "retirements:$slot"
    private fun ownerSlot(actor: ScopedReadContext): String {
        val serverId = actor.committedServerId ?: return LEGACY_PROXY_SLOT
        val incarnation = actor.connectionIncarnation ?: error("Committed credential incarnation required")
        val lease = actor.publicationLease() ?: error("Committed owner proof required")
        require(lease.owner.serverId == serverId && lease.owner.credentialIncarnation == incarnation && lease.laneId === actor.laneId)
        return slotFor(serverId.value, incarnation).also { ownerTuples[it] = serverId.value to incarnation }
    }
    private fun ownerSlot(event: AuthorityRetirement): String? = ownerSlot(event, null)
    private fun ownerSlot(event: AuthorityRetirement, capturedOwner: LaneOwner?): String? {
        val version = event.custodyVersion ?: return if (capturedOwner == null) LEGACY_PROXY_SLOT else null
        val incarnation = version.connectionIncarnation
        if (incarnation == null) return if (capturedOwner == null) LEGACY_PROXY_SLOT else null
        if (capturedOwner != null) {
            if (capturedOwner.credentialIncarnation != incarnation || event.owner == null ||
                event.owner.origin != version.owner.origin || event.owner.pairedDeviceIdentity != version.owner.pairedDeviceIdentity) return null
            return slotFor(capturedOwner.serverId.value, incarnation).also {
                ownerTuples[it] = capturedOwner.serverId.value to incarnation
            }
        }

        // A retirement can arrive after presentation suspension or process restart, when there is
        // no live lane to route through. Recover only a unique encrypted record carrying the exact
        // original owner/incarnation/custody proof. Ambiguity and missing proof are safe no-ops.
        val candidates = linkedSetOf<String>()
        lanePublications.forEach { (key, publication) ->
            if (event.affectsCustody(publication.version)) {
                val owner = ownerTuples[key.first]
                if (key.first == LEGACY_PROXY_SLOT || owner != null && owner.second == incarnation) candidates.add(key.first)
            }
        }
        val slots = prefs.all.keys.mapNotNull { key -> when {
            key == "record" -> LEGACY_PROXY_SLOT
            key.startsWith("record:") -> key.removePrefix("record:")
            else -> null
        } }.toSet() + ownerTuples.keys
        for (slot in slots) {
            val stored = record(slot) ?: continue
            if (recordMatchesEvent(stored, event) &&
                listOfNotNull(stored.custody, stored.transaction?.custody).any(event::affectsCustody)) {
                candidates.add(slot)
                if (slot != LEGACY_PROXY_SLOT) ownerTuples[slot] = stored.serverId!! to stored.credentialIncarnation!!
            }
        }
        return candidates.singleOrNull()
    }
    private fun recordMatchesEvent(record: ProxyRecord, event: AuthorityRetirement): Boolean {
        val owner = event.owner ?: return false
        if (record.origin != owner.origin || record.connectionIdentity != owner.pairedDeviceIdentity) return false
        return if (record.serverId == null) record.credentialIncarnation == null
        else record.credentialIncarnation == event.custodyVersion?.connectionIncarnation
    }
    private fun ownerSlot(event: ProxyBindingRetirement): String {
        val serverId = event.serverId ?: return LEGACY_PROXY_SLOT
        val incarnation = requireNotNull(event.credentialIncarnation)
        return slotFor(serverId, incarnation).also { ownerTuples[it] = serverId to incarnation }
    }
    private fun retirement(slot: String, bindingId: String, revision: Long): ProxyBindingRetirement {
        val owner = ownerTuples[slot]
        return if (owner == null) ProxyBindingRetirement(bindingId, revision)
        else ProxyBindingRetirement(bindingId, revision, owner.first, owner.second)
    }
    private fun slotFor(serverId: String, incarnation: String): String {
        val bytes = (serverId.length.toString() + ":" + serverId + incarnation.length + ":" + incarnation).encodeToByteArray()
        return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object {
        private const val LEGACY_PROXY_SLOT = "legacy"
        private val custodyLocks = java.util.WeakHashMap<android.content.SharedPreferences, Any>()
    }
}

/** Actor-qualified facade used by proxy runtimes. It never accepts a selected-server value. */
internal class OwnerIndexedProxyIdentityStore(private val backing: ProxyIdentityStore) {
    fun hasCustody(actor: ScopedReadContext): Boolean = backing.hasCustody(actor)
    fun capture(actor: ScopedReadContext): Pair<ProxyCustodyLease, ProxyRecord?> = backing.captureOwned(actor)
    fun record(actor: ScopedReadContext): ProxyRecord? = backing.record(actor)
    fun consume(
        state: String,
        identity: String,
        generation: Long,
        process: String,
        now: Long,
        custody: ScopedCustodyVersion,
        actor: ScopedReadContext,
    ): Pair<ProxyRecord, ProxyTransaction>? = backing.consume(state, identity, generation, process, now, custody, actor)
    fun current(lease: ProxyCustodyLease): Boolean = backing.current(lease)
    fun commit(lease: ProxyCustodyLease, next: ProxyRecord, retirement: ProxyBindingRetirement? = null): Boolean =
        backing.commit(lease, next, retirement)
    fun retire(event: AuthorityRetirement, owner: LaneOwner, removeRecord: Boolean = false): Boolean =
        backing.retireOwned(event, owner, removeRecord)
}

internal fun ProxyRecord.copyCustody(tokens: ProxyTokens? = this.tokens, transaction: ProxyTransaction? = this.transaction,
    binding: ProxyBindingWitness? = this.binding, custody: ScopedCustodyVersion? = this.custody) = ProxyRecord(origin = origin, connectionIdentity = connectionIdentity,
        profile = profile, tokens = tokens, transaction = transaction, binding = binding, custody = custody,
        serverId = serverId, credentialIncarnation = credentialIncarnation)
