package com.lateapex.collie.ui

import android.content.Context
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.data.SavedServerCustodyRoute
import com.lateapex.collie.data.ScopedCustodyOwner
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.data.StartupMigrationSource
import com.lateapex.collie.data.StartupMigrationStep
import com.lateapex.collie.data.StartupMigrationStepReceipt
import com.lateapex.collie.data.StartupMigrationStepResult
import com.lateapex.collie.data.migrationDigest
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.VerifiedEncryptedStateFile
import com.lateapex.collie.network.PaneSummary
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.serialization.Serializable

/** Device-local places, matching official web pins.ts: row + workspace name, never status.
 * Missing panes remain dormant. Only an explicit operator action writes or evicts a record.
 * The original paired actor fences each action; no bridge request or bearer is stored here.
 */
class NativePanePins(
    context: Context,
    migrationCipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.pane-pins-migration.v1", "collie-pane-pins-migration-v1".encodeToByteArray()),
) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val migrationJournal = VerifiedEncryptedStateFile(context, "pane-pins-startup-migration-v1", migrationCipher,
        PinMigrationJournal.serializer()) { journal ->
        require(journal.receipts.size <= 128 && journal.receipts.distinctBy { it.migrationId }.size == journal.receipts.size)
        require(journal.receipts.all { it.valid() })
    }
    val changes: StateFlow<Long> get() = revision.asStateFlow()

    internal fun startupMigrationStep() = StartupMigrationStep("pane-pins", ::reconcileStartup)

    fun matcher(actor: ScopedReadContext, actorCurrent: (ScopedReadContext) -> Boolean): (PaneSummary) -> Boolean {
        val owner = ownerKey(actor)
        val ids = synchronized(lock) { read().filter { it.owner == owner }.map { it.id }.toSet() }
        return { pane -> owner != null && actorCurrent(actor) && inScope(pane, actor) && id(pane, actor) in ids }
    }

    fun isPinned(pane: PaneSummary, actor: ScopedReadContext, actorCurrent: (ScopedReadContext) -> Boolean): Boolean =
        matcher(actor, actorCurrent)(pane)

    fun setPinned(pane: PaneSummary, on: Boolean, herd: List<PaneSummary>, actor: ScopedReadContext,
        actorCurrent: (ScopedReadContext) -> Boolean): Boolean = synchronized(lock) {
        val owner = ownerKey(actor) ?: return@synchronized false
        if (!actorCurrent(actor) || !admitted(pane, actor)) return@synchronized false
        val target = id(pane, actor)
        val live = (herd + pane).filter { inScope(it, actor) }.associate { id(it, actor).let { key -> key.row to key.space } }
        val next = read().filterNot { it.owner == owner && it.id == target }.toMutableList()
        val keep = if (on) Pin(owner, target, System.currentTimeMillis().coerceAtLeast(0)).also { next.add(it) } else null
        // A currently reused row in this owner cannot inherit an older workspace's pin.
        next.removeAll { it.owner == owner && live[it.id.row]?.let { space -> space != it.id.space } == true }
        if (next.size > MAX_PINS) {
            val victims = next.filter { it !== keep }.sortedWith(
                compareBy<Pin> { if (it.owner == owner && live[it.id.row] == it.id.space) 1 else 0 }.thenBy { it.at }
            ).take(next.size - MAX_PINS).toSet()
            next.removeAll(victims)
        }
        if (!actorCurrent(actor)) return@synchronized false
        save(next) { actorCurrent(actor) }
    }

    /** Call only after a close of this captured pane was positively confirmed by the native action. */
    fun dropAfterConfirmedClose(pane: PaneSummary, actor: ScopedReadContext,
        actorCurrent: (ScopedReadContext) -> Boolean): Boolean = synchronized(lock) {
        val owner = ownerKey(actor) ?: return@synchronized false
        if (!actorCurrent(actor) || !admitted(pane, actor)) return@synchronized false
        val before = read()
        val next = before.filterNot { it.owner == owner && it.id == id(pane, actor) }
        if (!actorCurrent(actor)) return@synchronized false
        if (next.size == before.size) true else save(next) { actorCurrent(actor) }
    }

    /** Cold exact-owner cleanup. Untagged pins and sibling namespaces remain unchanged. */
    internal fun retireSavedServer(route: SavedServerCustodyRoute): Boolean = synchronized(lock) {
        try {
            if (preferences.getString(MIGRATION_STAGE, null) != null) return@synchronized false
            val next = read().filterNot { it.owner == savedOwnerKey(route) }
            val encoded = encode(next)
            if (!preferences.edit().putString(RECORDS, encoded).commit()) return@synchronized false
            if (preferences.getString(RECORDS, null) != encoded) return@synchronized false
            revision.value += 1
            true
        } catch (_: Exception) { false }
    }

    /** Reserved for the existing explicit Clear phone data action, never a poll or retirement. */
    fun clear(): Boolean = synchronized(lock) {
        if (!preferences.edit().remove(RECORDS).remove(MIGRATION_STAGE).commit()) false
        else { revision.value += 1; true }
    }

    private data class Row(val host: String, val session: String, val pane: String)
    private data class Id(val row: Row, val space: String)
    private data class Pin(val owner: String, val id: Id, val at: Long)

    private fun id(pane: PaneSummary, actor: ScopedReadContext): Id = Id(
        Row(pane.host ?: actor.key.host.orEmpty(), pane.session ?: actor.key.session.orEmpty(), pane.paneId),
        pane.workspaceLabel.ifEmpty { pane.workspaceId },
    )

    private fun admitted(pane: PaneSummary, actor: ScopedReadContext): Boolean = inScope(pane, actor) &&
        (actor.key.subjectIdentity == null || actor.key.subjectIdentity == pane.paneId)

    private fun inScope(pane: PaneSummary, actor: ScopedReadContext): Boolean {
        val key = id(pane, actor)
        return valid(key.row.host, empty = true) && valid(key.row.session, empty = true) &&
            valid(key.row.pane) && valid(key.space) &&
            (actor.key.host == null || key.row.host == actor.key.host) &&
            (actor.key.session == null || key.row.session == actor.key.session)
    }

    private fun ownerKey(actor: ScopedReadContext): String? {
        val incarnation = actor.connectionIncarnation ?: return null
        if (!actor.committedStore || !actor.connection.isPaired || incarnation.isBlank()) return null
        if (actor.committedServerId != null) {
            if (actor.publicationLease() == null) return null
            val route = runCatching { actor.savedServerCustodyRoute() }.getOrNull() ?: return null
            return savedOwnerKey(route)
        }
        return legacyOwnerKey(actor.custodyOwner, incarnation)
    }

    /** Dormant MS-027 seam. The importer supplies the exact original committed owner/incarnation
     * and its proven imported route; this never infers a route from selection or a matching URL.
     * A staged target is durably read back before replacing the original legacy rows. No startup
     * consumer adopts a stage, so interruption leaves either original rows or the mapped result. */
    internal fun reconcileLegacyPins(originalOwner: ScopedCustodyOwner, originalIncarnation: String?,
        importedRoute: SavedServerCustodyRoute): Boolean = runCatching {
            reconcileLegacyPinsInternal(originalOwner, originalIncarnation, importedRoute, null) != null
        }.getOrDefault(false)

    internal fun reconcileStartup(source: StartupMigrationSource): StartupMigrationStepResult = synchronized(lock) {
        try { reconcileStartupLocked(source) } catch (_: Exception) { StartupMigrationStepResult.Unavailable }
    }

    private fun reconcileStartupLocked(source: StartupMigrationSource): StartupMigrationStepResult {
        val route = source.importedRoute
        val owner = source.originalOwner
        if (source.sourceProof.incarnation != source.originalIncarnation ||
            (source.importedServerId == null) != (owner == null)) return StartupMigrationStepResult.Unavailable
        if (route == null) {
            return synchronized(lock) {
                val sourceRaw = preferences.getString(RECORDS, null)
                val receipt = pinReceipt(source, sourceRaw, sourceRaw, read().size, 0, "quarantined")
                val complete = receipt.copy(state = "complete")
                val prior = readPinReceipt(source.migrationId)
                if (prior != null) return@synchronized if (prior == complete) StartupMigrationStepResult.Reconciled(prior.stepReceipt()) else StartupMigrationStepResult.Unavailable
                if (!writePinReceipt(complete)) return@synchronized StartupMigrationStepResult.Unavailable
                StartupMigrationStepResult.Reconciled(complete.stepReceipt())
            }
        }
        if (owner == null || source.originalIncarnation == null || route.originalScopedCustodyOwner != owner ||
            route.credentialIncarnation != source.originalIncarnation || route.serverId != source.importedServerId) return StartupMigrationStepResult.Unavailable
        val prior = readPinReceipt(source.migrationId)
        if (prior?.state == "prepared" && preferences.getString(MIGRATION_STAGE, null) == null &&
            prior.sourceEnvelopeDigest == source.sourceProof.envelopeDigest && prior.originalOwnerDigest == migrationDigest(owner.storageIdentity) &&
            prior.originalIncarnation == source.originalIncarnation && prior.routeDigest == routeDigest(route) &&
            prior.targetDigest == targetDigest(preferences.getString(RECORDS, null))) {
            // A failed/throwing cleanup can remove the stage only in SharedPreferences RAM.
            // Prove a fresh synchronous mapped-image and cleanup commit before completing it.
            val mapped = preferences.getString(RECORDS, null)
            val cleanup = preferences.edit()
            if (mapped == null) cleanup.remove(RECORDS) else cleanup.putString(RECORDS, mapped)
            if (!cleanup.remove(MIGRATION_STAGE).commit() ||
                preferences.getString(RECORDS, null) != mapped || preferences.getString(MIGRATION_STAGE, null) != null)
                return StartupMigrationStepResult.Unavailable
            val complete = prior.copy(state = "complete")
            if (!writePinReceipt(complete)) return StartupMigrationStepResult.Unavailable
            return StartupMigrationStepResult.Reconciled(complete.stepReceipt())
        }
        if (prior?.state == "complete") return if (prior.sourceEnvelopeDigest == source.sourceProof.envelopeDigest && prior.originalOwnerDigest == migrationDigest(owner.storageIdentity) &&
            prior.originalIncarnation == source.originalIncarnation && prior.routeDigest == routeDigest(route) &&
            prior.targetDigest == targetDigest(preferences.getString(RECORDS, null))) StartupMigrationStepResult.Reconciled(prior.stepReceipt())
            else StartupMigrationStepResult.Unavailable
        val result = reconcileLegacyPinsInternal(owner, source.originalIncarnation, route, source)
        return result?.let { StartupMigrationStepResult.Reconciled(it) } ?: StartupMigrationStepResult.Unavailable
    }

    private fun reconcileLegacyPinsInternal(originalOwner: ScopedCustodyOwner, originalIncarnation: String?,
        importedRoute: SavedServerCustodyRoute, source: StartupMigrationSource?): StartupMigrationStepReceipt? = synchronized(lock) {
        if (originalIncarnation == null || importedRoute.originalScopedCustodyOwner != originalOwner ||
            importedRoute.credentialIncarnation != originalIncarnation) return@synchronized null
        val markerKey = source?.migrationId
        if (markerKey != null) {
            val prior = readPinReceipt(source.migrationId)
            if (prior?.state == "complete") return@synchronized if (prior.sourceEnvelopeDigest == source.sourceProof.envelopeDigest &&
                prior.originalOwnerDigest == migrationDigest(originalOwner.storageIdentity) && prior.originalIncarnation == originalIncarnation && prior.routeDigest == routeDigest(importedRoute))
                prior.stepReceipt() else null
        }
        val originalKey = legacyOwnerKey(originalOwner, originalIncarnation)
        val importedKey = savedOwnerKey(importedRoute)
        val pendingRaw = preferences.getString(MIGRATION_STAGE, null)
        val pending = pendingRaw?.let(::mappingStage)
        if (pendingRaw != null && (pending == null || pending.originalOwner != originalKey || pending.importedOwner != importedKey)) return@synchronized null
        val actual = preferences.getString(RECORDS, null)
        if (pending != null && actual != pending.before && actual != pending.mapped) return@synchronized null
        val before = pending?.before ?: actual
        val held = read()
        if (before != null && (before.length > MAX_STORAGE_CHARS || runCatching {
                JSONArray(before).length().let { it > MAX_PINS || it != held.size }
            }.getOrDefault(true))) return@synchronized null
        val copies = held.filter { it.owner == originalKey }
        if (copies.isEmpty() && source == null) return@synchronized if (pendingRaw == null) StartupMigrationStepReceipt(
            "pane-pins", 0, 0, migrationDigest("pane-pins-noop"), migrationDigest("pane-pins-noop-target")) else null
        val next = LinkedHashMap<Pair<String, Id>, Pin>()
        (held.filterNot { it.owner == originalKey } + copies.map { it.copy(owner = importedKey) }).forEach {
            next.putIfAbsent(it.owner to it.id, it)
        }
        val mapped = if (copies.isEmpty() && source != null) before else encode(next.values.toList())
        if (pending != null && pending.mapped != mapped) return@synchronized null
        val receipt = source?.let { pinReceipt(it, before, mapped, held.size - copies.size, copies.size, "prepared") }
        if (copies.isEmpty() && source != null) {
            val completed = receipt?.copy(state = "complete") ?: return@synchronized null
            if (!writePinReceipt(completed)) return@synchronized null
            return@synchronized completed.stepReceipt()
        }
        if (receipt != null && !writePinReceipt(receipt)) return@synchronized null
        val staged = pendingRaw ?: JSONObject().put("schema", 1).put("before", before ?: JSONObject.NULL)
            .put("mapped", mapped).put("originalOwner", originalKey).put("importedOwner", importedKey)
            .toString()
        // Keep the source and target journal until a *successful* mapped-record commit. A
        // SharedPreferences false result may already have applied changes to its visible RAM.
        if (!preferences.edit().putString(MIGRATION_STAGE, staged).commit() ||
            preferences.getString(MIGRATION_STAGE, null) != staged) return@synchronized null
        fun rollback(): Boolean {
            // Even rollback may fail or throw after changing RAM. Keep the PREPARED receipt;
            // retry must acknowledge a fresh mapped-image commit rather than adopt that RAM.
            runCatching {
                val restore = preferences.edit().putString(MIGRATION_STAGE, staged)
                if (before == null) restore.remove(RECORDS) else restore.putString(RECORDS, before)
                restore.commit()
            }
            return false
        }
        val mappedAndCleaned = try {
            if (!preferences.edit().putString(RECORDS, mapped).commit() ||
                preferences.getString(RECORDS, null) != mapped || preferences.getString(MIGRATION_STAGE, null) != staged) false
            else {
                // Read-back of a successful target commit precedes legacy/stage cleanup.
                val cleanup = preferences.edit().putString(RECORDS, mapped)
                cleanup.remove(MIGRATION_STAGE).commit() && preferences.getString(RECORDS, null) == mapped &&
                    preferences.getString(MIGRATION_STAGE, null) == null
            }
        } catch (_: Exception) { false }
        if (!mappedAndCleaned) { rollback(); return@synchronized null }
        revision.value += 1
        val completedReceipt = receipt?.copy(state = "complete")
        if (completedReceipt != null && !writePinReceipt(completedReceipt)) return@synchronized null
        completedReceipt?.stepReceipt() ?: StartupMigrationStepReceipt("pane-pins", copies.size, 0,
            migrationDigest("pane-pins-legacy-source", before.orEmpty()), migrationDigest("pane-pins-legacy-target", mapped.orEmpty()))
    }

    private fun legacyOwnerKey(owner: ScopedCustodyOwner, incarnation: String): String = hash(owner.storageIdentity + "\u0000" + incarnation)
    private fun savedOwnerKey(route: SavedServerCustodyRoute): String = hash("saved-pane-pins-v2\u0000" + route.routeHash + "\u0000" + route.ownerHash)
    private fun hash(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun pinReceipt(source: StartupMigrationSource, before: String?, target: String?, quarantined: Int, mapped: Int, state: String): PinMigrationReceipt =
        PinMigrationReceipt(source.migrationId, source.sourceProof.envelopeDigest,
            source.originalOwner?.let { migrationDigest(it.storageIdentity) }, source.originalIncarnation,
            source.importedRoute?.let(::routeDigest), migrationDigest("pane-pins-source-v1", source.sourceProof.envelopeDigest,
                if (before == null) "absent" else "present", before.orEmpty()),
            migrationDigest("pane-pins-target-v1", if (target == null) "absent" else "present", target.orEmpty()),
            quarantined, mapped, state)

    private fun readPinReceipt(migrationId: String): PinMigrationReceipt? = migrationJournal.read()?.receipts?.singleOrNull { it.migrationId == migrationId }

    private fun writePinReceipt(receipt: PinMigrationReceipt): Boolean {
        val current = migrationJournal.read() ?: PinMigrationJournal()
        val prior = current.receipts.singleOrNull { it.migrationId == receipt.migrationId }
        if (prior != null && prior == receipt) return true
        if (prior != null && (prior.state != "prepared" || receipt != prior.copy(state = "complete"))) return false
        migrationJournal.write(current.copy(receipts = current.receipts.filterNot { it.migrationId == receipt.migrationId } + receipt))
        return migrationJournal.read()?.receipts?.singleOrNull { it.migrationId == receipt.migrationId } == receipt
    }
    private fun targetDigest(raw: String?) = migrationDigest("pane-pins-target-v1", if (raw == null) "absent" else "present", raw.orEmpty())

    private fun routeDigest(route: SavedServerCustodyRoute) = migrationDigest("pane-pins-route-v1", route.serverId.value,
        route.credentialIncarnation, route.ownerHash, route.routeHash, route.originalScopedCustodyOwner.storageIdentity)

    private fun read(): List<Pin> {
        val pending = preferences.getString(MIGRATION_STAGE, null)
        // An incomplete mapping exposes only the original namespace, even if a failed commit
        // changed RECORDS in RAM (or reached disk). No consumer automatically adopts its target.
        val raw = (if (pending == null) preferences.getString(RECORDS, null)
            else mappingStage(pending)?.before) ?: return emptyList()
        if (raw.length > MAX_STORAGE_CHARS) return emptyList()
        return try {
            val array = JSONArray(raw)
            val rows = LinkedHashMap<Pair<String, Id>, Pin>()
            for (index in 0 until minOf(array.length(), MAX_PINS)) {
                val item = array.optJSONObject(index) ?: continue
                val owner = item.opt("owner") as? String ?: continue
                val host = item.opt("host") as? String ?: continue
                val session = item.opt("session") as? String ?: continue
                val pane = item.opt("pane") as? String ?: continue
                val space = item.opt("space") as? String ?: continue
                val at = item.opt("at") as? Long ?: (item.opt("at") as? Int)?.toLong() ?: continue
                if (!owner.matches(OWNER_PATTERN) || !valid(host, true) || !valid(session, true) ||
                    !valid(pane) || !valid(space) || at < 0) continue
                val id = Id(Row(host, session, pane), space)
                rows.putIfAbsent(owner to id, Pin(owner, id, at))
            }
            rows.values.toList()
        } catch (_: org.json.JSONException) { emptyList() }
    }

    private fun save(rows: List<Pin>, current: () -> Boolean): Boolean {
        if (preferences.getString(MIGRATION_STAGE, null) != null) return false
        val previous = preferences.getString(RECORDS, null)
        val committed = preferences.edit().putString(RECORDS, encode(rows)).commit()
        if (!committed || !current()) {
            // A synchronous preferences write may overlap actor retirement. Do not publish or
            // acknowledge it; restore the exact prior local value under the same surface lock.
            val restore = preferences.edit()
            if (previous == null) restore.remove(RECORDS) else restore.putString(RECORDS, previous)
            restore.commit()
            return false
        }
        revision.value += 1
        return true
    }

    private fun encode(rows: List<Pin>): String = JSONArray().also { array -> rows.forEach { pin ->
        array.put(JSONObject().put("owner", pin.owner).put("host", pin.id.row.host).put("session", pin.id.row.session)
            .put("pane", pin.id.row.pane).put("space", pin.id.space).put("at", pin.at))
    } }.toString()

    private data class PinMappingStage(val before: String?, val mapped: String, val originalOwner: String, val importedOwner: String)
    @Serializable
    private data class PinMigrationJournal(val receipts: List<PinMigrationReceipt> = emptyList())
    @Serializable
    private data class PinMigrationReceipt(
        val migrationId: String, val sourceEnvelopeDigest: String, val originalOwnerDigest: String?,
        val originalIncarnation: String?, val routeDigest: String?, val sourceDigest: String, val targetDigest: String,
        val quarantinedCount: Int, val mappedCount: Int, val state: String,
    ) {
        fun valid() = migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) &&
            sourceEnvelopeDigest.matches(Regex("[a-f0-9]{64}")) && sourceDigest.matches(Regex("[a-f0-9]{64}")) &&
            targetDigest.matches(Regex("[a-f0-9]{64}")) && (routeDigest == null || routeDigest.matches(Regex("[a-f0-9]{64}"))) &&
            (originalOwnerDigest == null || originalOwnerDigest.matches(Regex("[a-f0-9]{64}"))) &&
            (originalIncarnation == null || runCatching { java.util.UUID.fromString(originalIncarnation).toString() == originalIncarnation }.getOrDefault(false)) &&
            quarantinedCount in 0..MAX_PINS && mappedCount in 0..MAX_PINS && state in setOf("prepared", "complete", "quarantined")
        fun stepReceipt() = StartupMigrationStepReceipt("pane-pins", mappedCount, quarantinedCount,
            sourceDigest, migrationDigest("pane-pins-receipt-v1", migrationId, sourceEnvelopeDigest, targetDigest, routeDigest.orEmpty(), state))
    }
    private fun mappingStage(raw: String): PinMappingStage? = runCatching {
        require(raw.length <= MAX_STORAGE_CHARS * 2 + 4096)
        val value = JSONObject(raw)
        require(value.getInt("schema") == 1)
        val before = if (value.isNull("before")) null else value.getString("before")
        val mapped = value.getString("mapped")
        val originalOwner = value.getString("originalOwner")
        val importedOwner = value.getString("importedOwner")
        require((before?.length ?: 0) <= MAX_STORAGE_CHARS && mapped.length <= MAX_STORAGE_CHARS &&
            OWNER_PATTERN.matches(originalOwner) && OWNER_PATTERN.matches(importedOwner))
        PinMappingStage(before, mapped, originalOwner, importedOwner)
    }.getOrNull()

    private fun valid(value: String, empty: Boolean = false): Boolean = value.length <= MAX_FIELD_CHARS &&
        (empty || value.isNotBlank()) && value.none { it.code < 32 || it.code in 127..159 }

    companion object {
        const val MAX_PINS = 32
        internal const val PREFERENCES = "collie_native_pane_pins_v1"
        internal const val RECORDS = "pins"
        internal const val MIGRATION_STAGE = "pending_saved_pin_mapping_v2"
        private const val MAX_FIELD_CHARS = 1024
        private const val MAX_STORAGE_CHARS = 512 * 1024
        private val OWNER_PATTERN = Regex("[a-f0-9]{64}")
        private val lock = Any()
        private val revision = MutableStateFlow(0L)
    }
}
