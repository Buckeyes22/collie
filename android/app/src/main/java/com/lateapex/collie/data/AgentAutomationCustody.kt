package com.lateapex.collie.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import com.lateapex.collie.domain.PaneAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

@Serializable
data class StoredAgentAction(
    val id: String, val owner: ScopedCustodyVersion, val host: String?, val session: String?, val paneId: String,
    val terminalId: String, val runtimeIdentity: String, val witness: String, val bodyHash: String,
    val verb: String, val state: String, val savedServerRoute: SavedServerCustodyRoute? = null,
) {
    override fun toString() = "StoredAgentAction(id=$id, verb=$verb, state=$state, privateCustody=<redacted>)"
}
@Serializable private data class AgentRetirementFence(
    val version: ScopedCustodyVersion,
    val wholeIncarnation: Boolean,
    val savedServerRoute: SavedServerCustodyRoute? = null,
)
@Serializable private data class AgentCustodyJournal(val schema: Int = 1, val rows: List<StoredAgentAction>, val retired: List<AgentRetirementFence>, val retiredRoutes: List<String> = emptyList())
@Serializable private data class AgentCustodyEnvelope(val schema: Int = 1, val iv: String, val ciphertext: String)

/** Opaque one-shot intent custody only. Prompt/argv/output/bearers never enter this journal or Bundle.
 * Original repository admission is outermost; this monitor never calls repositories or listeners.
 * Retired actors cannot reserve, so ordinary lane disposal needs no accumulated UUID history. */
class AgentAutomationCustody(
    context: Context,
    private val cipher: SecretCipher = AndroidKeystoreCipher(alias = "com.lateapex.collie.agent-actions.v1", associatedData = "com.lateapex.collie.agent-actions.v1".toByteArray()),
    private val json: Json = Json,
    preferencesOverride: SharedPreferences? = null,
) {
    private val preferences = preferencesOverride ?: context.getSharedPreferences("agent-actions-v1", Context.MODE_PRIVATE)
    private val migration = StartupMutationState(context, "agent-custody", cipher)
    internal val startupMigrationStateForTesting get() = migration
    private val rows = linkedMapOf<String, StoredAgentAction>()
    private val retiredRoutes = linkedSetOf<String>()
    // Only actual startup-mapped UNKNOWN custody spans the absent-route namespace. Ordinary
    // saved records remain isolated from native compatibility rows, including equal pane IDs.
    private val mappedLegacyBarriers = linkedSetOf<String>()
    private var unavailable = false
    init {
        try {
            migration.read("mapped-legacy-barriers") { null }?.let { encoded ->
                require(encoded.length <= 32_768)
                val keys = (json.parseToJsonElement(encoded) as kotlinx.serialization.json.JsonArray).map {
                    (it as kotlinx.serialization.json.JsonPrimitive).content
                }
                require(keys.size <= 64 && keys.distinct().size == keys.size && keys.all {
                    it.matches(Regex("route:[a-f0-9]{64}:[a-f0-9]{64}:[A-Za-z0-9_-]{1,128}"))
                })
                mappedLegacyBarriers.addAll(keys)
            }
            migration.read("sealed") { preferences.getString("sealed", null) }?.let { encoded ->
                require(encoded.length <= 100_000)
                val envelope = json.decodeFromString(AgentCustodyEnvelope.serializer(), encoded)
                require(envelope.schema == 1 && envelope.iv.length == 16 && envelope.ciphertext.length in 24..90_000)
                val iv = Base64.decode(envelope.iv, Base64.NO_WRAP); val ciphertext = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
                require(iv.size == 12 && ciphertext.size >= 16 && Base64.encodeToString(iv, Base64.NO_WRAP) == envelope.iv && Base64.encodeToString(ciphertext, Base64.NO_WRAP) == envelope.ciphertext)
                val clear = cipher.decrypt(CipherEnvelope(iv, ciphertext)); require(clear.size <= 65_536)
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(clear)).toString()
                val journal = json.decodeFromString(AgentCustodyJournal.serializer(), text)
                require(journal.schema == 1 && journal.rows.size <= 64 && journal.retired.size <= 128 && journal.retiredRoutes.size <= 128 &&
                    journal.retiredRoutes.all { it.matches(Regex("[a-f0-9]{64}")) } && journal.retiredRoutes.distinct().size == journal.retiredRoutes.size)
                retiredRoutes.addAll(journal.retiredRoutes)
                for (record in journal.rows) { require(valid(record)); if (!isRouteRetired(record.savedServerRoute)) require(rows.put(recordKey(record.id, record.savedServerRoute), if (record.state == "pending") record.copy(state = "unknown") else record) == null) }
                require(mappedLegacyBarriers.all { key -> journal.rows.any {
                    it.savedServerRoute != null && recordKey(it.id, it.savedServerRoute) == key && it.state in setOf("pending", "unknown")
                } })
                require(journal.retired.all { routeMatchesVersion(it.savedServerRoute, it.version) })
                require(journal.retired.distinct().size == journal.retired.size)
                // Historical fences are decoded for compatibility, not restored as authority.
                // Pending rows stay quarantined UNKNOWN; new reserves require a live actor.
                persist(rows.values.toList())
            }
        } catch (_: Exception) { unavailable = true; rows.clear() }
    }
    @Synchronized fun get(id: String, route: SavedServerCustodyRoute? = null): StoredAgentAction? { check(!unavailable) { "Agent action custody is unreadable; original encrypted bytes were preserved" }; return rows[recordKey(id, route)] }
    @Synchronized fun owned(context: ScopedReadContext, address: PaneAddress, route: SavedServerCustodyRoute? = null): List<StoredAgentAction> {
        check(!unavailable) { "Agent action custody is unreadable" }
        if (!routeMatchesContext(route, context)) return emptyList()
        return rows.values.filter { matches(it, context, address, route) }
    }
    /** The caller cannot turn inert restored row/version fields into request authority. */
    fun reserve(repository: CollieRepository, original: ScopedReadContext, record: StoredAgentAction): Boolean =
        repository.acknowledgeLocalCustody(original) {
            record.owner == original.custodyVersion && admittedRecord(record, original) && reserveAdmitted(record)
        }

    @Synchronized private fun reserveAdmitted(record: StoredAgentAction): Boolean {
        if (unavailable || !valid(record) || record.state != "pending") return false
        val key = recordKey(record.id, record.savedServerRoute)
        if (rows.containsKey(key) || isRouteRetired(record.savedServerRoute) ||
            rows.values.any { ((record.savedServerRoute != null && it.savedServerRoute == null) ||
                (record.savedServerRoute == null && it.savedServerRoute != null && recordKey(it.id, it.savedServerRoute) in mappedLegacyBarriers)) && it.owner.owner == record.owner.owner &&
                it.owner.connectionIncarnation == record.owner.connectionIncarnation && it.host == record.host && it.session == record.session &&
                it.paneId == record.paneId && it.state in setOf("pending", "unknown") } ||
            rows.values.any { it.owner.owner == record.owner.owner && it.owner.connectionIncarnation == record.owner.connectionIncarnation &&
                it.host == record.host && it.session == record.session && it.paneId == record.paneId && it.savedServerRoute == record.savedServerRoute &&
                it.state in setOf("pending", "unknown") }) return false
        if (rows.size >= 64) return false
        return commit(rows.values.toList() + record).also { if (it) rows[key] = record }
    }

    /** Current original-owner admission is required to acknowledge a correlated terminal receipt
     * or deliberate abandonment. A new read actor may reconcile the same exact opaque record;
     * the caller still proves terminal/runtime/witness correlation before this bounded ACK. */
    fun finish(repository: CollieRepository, actor: ScopedReadContext, original: StoredAgentAction, state: String): Boolean {
        require(state in setOf("succeeded", "refused", "abandoned"))
        return repository.acknowledgeLocalCustody(actor) { admittedRecord(original, actor) && finishAdmitted(original, state) }
    }

    /** Disarming an exact existing row never grants authority or acknowledges a terminal effect. */
    @Synchronized fun markUnknown(original: StoredAgentAction): Boolean = finishAdmitted(original, "unknown")

    @Synchronized private fun finishAdmitted(original: StoredAgentAction, state: String): Boolean {
        if (unavailable) return false
        val key = recordKey(original.id, original.savedServerRoute)
        val held = rows[key] ?: return false
        if (held.copy(state = original.state) != original || held.state !in setOf("pending", "unknown")) return false
        if (held.state == state) return true
        val next = held.copy(state = state)
        return commit(rows.values.map { if (recordKey(it.id, it.savedServerRoute) == key) next else it }).also { if (it) rows[key] = next }
    }
    /** Compatibility cleanup owns only untagged legacy custody. */
    @Synchronized fun retire(event: AuthorityRetirement) { retire(event, null) }

    /** The route is captured from the original runtime/event, never a replacement actor. */
    @Synchronized fun retire(event: AuthorityRetirement, route: SavedServerCustodyRoute?): Boolean {
        if (unavailable) return false
        val original = event.custodyVersion ?: return false
        if (!routeMatchesVersion(route, original)) return false
        if (event.reason == AuthorityInvalidation.ACCESS_FROZEN && !event.retiresReadActor) return true
        val affected = rows.values.filter { it.savedServerRoute == route && event.affectsCustody(it.owner) }
        // Authority retirement disarms the owner; it never proves that accepted bytes had no effect.
        val next = rows.values.map { if (it in affected && it.state in setOf("pending", "unknown")) it.copy(state = "unknown") else it }
        // Repository admission rejects late original actors, including zero-row and prior-
        // process attempts. Do not persist one tombstone for every ordinary destination lane.
        if (next == rows.values.toList()) return true
        if (!commit(next)) return false
        rows.clear(); next.forEach { rows[recordKey(it.id, it.savedServerRoute)] = it }
        return true
    }
    fun track(repository: CollieRepository, context: ScopedReadContext, route: SavedServerCustodyRoute? = null): Boolean =
        repository.acknowledgeLocalCustody(context) { trackAdmitted(context, route) }
    @Synchronized private fun trackAdmitted(context: ScopedReadContext, route: SavedServerCustodyRoute?): Boolean =
        !unavailable && routeMatchesContext(route, context) && !isRouteRetired(route)

    fun clearSettled(repository: CollieRepository, context: ScopedReadContext, address: PaneAddress, route: SavedServerCustodyRoute? = null): Boolean =
        repository.acknowledgeLocalCustody(context) { clearSettledAdmitted(context, address, route) }
    @Synchronized private fun clearSettledAdmitted(context: ScopedReadContext, address: PaneAddress, route: SavedServerCustodyRoute?): Boolean {
        if (unavailable || !routeMatchesContext(route, context) || context.requestScope != address.scope || context.key.subjectIdentity != address.paneId) return false
        val next = rows.values.filterNot { matches(it, context, address, route) && it.state in setOf("succeeded", "refused", "abandoned", "retired") }
        if (!commit(next)) return false
        rows.clear(); next.forEach { rows[recordKey(it.id, it.savedServerRoute)] = it }
        return true
    }
    @Synchronized fun retireSavedServer(route: SavedServerCustodyRoute): Boolean {
        try {
            val refreshed = migration.retireFromCommitted { values ->
                val fresh = values["sealed"]?.let(::decodeRetirement) ?: AgentCustodyJournal(rows = emptyList(), retired = emptyList())
                val barriers = decodeRetirementBarriers(values["mapped-legacy-barriers"], fresh)
                val routes = fresh.retiredRoutes.toSet() + routeRetirementKey(route)
                require(routes.size <= 128)
                val next = fresh.copy(rows = fresh.rows.filterNot { it.savedServerRoute == route }, retiredRoutes = routes.toList())
                values.toMutableMap().apply {
                    put("sealed", encodeRetirement(next))
                    val retained = barriers.filter { key -> next.rows.any { recordKey(it.id, it.savedServerRoute) == key } }
                    if (retained.isEmpty()) remove("mapped-legacy-barriers") else put("mapped-legacy-barriers",
                        kotlinx.serialization.json.JsonArray(retained.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }).toString())
                }
            }
            if (refreshed != null) {
                val fresh = decodeRetirement(requireNotNull(refreshed["sealed"]))
                val barriers = decodeRetirementBarriers(refreshed["mapped-legacy-barriers"], fresh)
                rows.clear(); fresh.rows.forEach { rows[recordKey(it.id, it.savedServerRoute)] = it }
                retiredRoutes.clear(); retiredRoutes.addAll(fresh.retiredRoutes)
                mappedLegacyBarriers.clear(); mappedLegacyBarriers.addAll(barriers)
                unavailable = false
                return true
            }
        } catch (_: Exception) { return false }
        if (unavailable) return false
        val marker = routeRetirementKey(route)
        if (marker in retiredRoutes) return true
        if (retiredRoutes.size >= 128) return false
        retiredRoutes += marker
        try { persist(rows.values.toList()) } catch (_: Exception) { unavailable = true; return false }
        val remaining = rows.values.filterNot { it.savedServerRoute == route }
        return try { persist(remaining); rows.clear(); remaining.forEach { rows[recordKey(it.id, it.savedServerRoute)] = it }; true }
        catch (_: Exception) { unavailable = true; false }
    }
    @Synchronized internal fun reconcileStartupMigration(source: StartupMigrationSource): StartupMigrationStepResult {
        if (unavailable) return StartupMigrationStepResult.Unavailable
        return try {
            migration.existing(source)?.let { cleanupMappedMigrationSources(); return StartupMigrationStepResult.Reconciled(it) }
            val route = source.importedRoute
            val original = rows.values.toList()
            val matched = original.filter { it.savedServerRoute == null && route != null &&
                it.owner.owner == route.originalScopedCustodyOwner && it.owner.connectionIncarnation == route.credentialIncarnation }
            val next = original.map { if (it in matched) it.copy(savedServerRoute = route) else it }
            require(next.all(::valid) && next.map { recordKey(it.id, it.savedServerRoute) }.distinct().size == next.size)
            mappedLegacyBarriers.addAll(matched.map { recordKey(it.id, route) })
            val receipt = migration.reconcile(source, matched.size, original.count { it.savedServerRoute == null } - matched.size) { persist(next) }
            rows.clear(); next.forEach { rows[recordKey(it.id, it.savedServerRoute)] = it }
            cleanupMappedMigrationSources()
            StartupMigrationStepResult.Reconciled(receipt)
        } catch (_: Exception) { unavailable = true; StartupMigrationStepResult.Unavailable }
    }

    private fun cleanupMappedMigrationSources() = cleanupStartupMutationPreference(preferences, "sealed", cipher, json,
        mapOf("rows" to rows.values.filter { it.savedServerRoute != null }.map { json.encodeToJsonElement(StoredAgentAction.serializer(), it) }))

    private fun matches(record: StoredAgentAction, context: ScopedReadContext, address: PaneAddress, route: SavedServerCustodyRoute?): Boolean = record.savedServerRoute == route && record.owner.owner == context.custodyOwner && record.owner.connectionIncarnation == context.custodyVersion.connectionIncarnation && (record.owner.connectionIncarnation != null || record.owner.processIdentity == context.custodyVersion.processIdentity) && record.host == address.scope.host && record.session == address.scope.session && record.paneId == address.paneId
    private fun valid(record: StoredAgentAction): Boolean = record.id.matches(Regex("[A-Za-z0-9_-]{1,128}")) && record.paneId.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) && record.terminalId.matches(Regex("[A-Za-z0-9_.:-]{1,128}")) && record.runtimeIdentity.length in 1..128 && listOf(record.witness, record.bodyHash).all { it.matches(Regex("[a-f0-9]{64}")) } && record.verb in setOf("start", "rename", "prompt", "focus", "keys", "input") && record.state in setOf("pending", "unknown", "succeeded", "refused", "abandoned", "retired") && listOf(record.host, record.session).all { it == null || it.length in 1..256 && it.none { char -> char.code < 32 } } && (record.savedServerRoute == null || record.savedServerRoute.originalScopedCustodyOwner == record.owner.owner && record.savedServerRoute.credentialIncarnation == record.owner.connectionIncarnation)
    private fun routeMatchesVersion(route: SavedServerCustodyRoute?, version: ScopedCustodyVersion): Boolean = route == null ||
        (route.originalScopedCustodyOwner == version.owner && route.credentialIncarnation == version.connectionIncarnation)
    private fun routeMatchesContext(route: SavedServerCustodyRoute?, context: ScopedReadContext): Boolean {
        if (context.custodyProcessIdentity != currentReadCustodyProcessIdentity || !context.committedStore || context.connectionIncarnation == null ||
            context.committedSnapshot?.connection !== context.connection || context.committedSnapshot?.incarnationId != context.connectionIncarnation) return false
        return if (context.committedServerId == null) route == null else context.publicationLease() != null && route != null &&
            context.savedServerCustodyRoute() == route
    }
    private fun admittedRecord(record: StoredAgentAction, actor: ScopedReadContext): Boolean =
        routeMatchesContext(record.savedServerRoute, actor) && record.owner.owner == actor.custodyOwner &&
            record.owner.connectionIncarnation == actor.connectionIncarnation && !actor.requestScope.viewAll &&
            record.host == actor.requestScope.host && record.session == actor.requestScope.session && record.paneId == actor.key.subjectIdentity
    private fun recordKey(id: String, route: SavedServerCustodyRoute?): String = if (route == null) "legacy:$id" else "route:${route.routeHash}:${route.ownerHash}:$id"
    private fun isRouteRetired(route: SavedServerCustodyRoute?): Boolean = route != null && routeRetirementKey(route) in retiredRoutes
    private fun routeRetirementKey(route: SavedServerCustodyRoute): String = digest("saved-server-agent-custody-retirement-v1", route.routeHash, route.ownerHash)
    private fun digest(vararg parts: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        parts.forEach { part -> val bytes = part.encodeToByteArray(); digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes) }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun commit(next: List<StoredAgentAction>): Boolean = try { persist(next); true } catch (_: Exception) { unavailable = true; false }
    private fun decodeRetirement(encoded: String): AgentCustodyJournal {
        require(encoded.length <= 100_000)
        val envelope = json.decodeFromString(AgentCustodyEnvelope.serializer(), encoded)
        require(envelope.schema == 1 && envelope.iv.length == 16 && envelope.ciphertext.length in 24..90_000)
        val iv = Base64.decode(envelope.iv, Base64.NO_WRAP); val ciphertext = Base64.decode(envelope.ciphertext, Base64.NO_WRAP)
        require(iv.size == 12 && ciphertext.size >= 16 && Base64.encodeToString(iv, Base64.NO_WRAP) == envelope.iv && Base64.encodeToString(ciphertext, Base64.NO_WRAP) == envelope.ciphertext)
        val clear = cipher.decrypt(CipherEnvelope(iv, ciphertext))
        return try {
            require(clear.size <= 65_536)
            json.decodeFromString(AgentCustodyJournal.serializer(), clear.decodeToString(throwOnInvalidSequence = true)).also {
                require(it.schema == 1 && it.rows.size <= 64 && it.rows.all(::valid) && it.rows.distinctBy { row -> recordKey(row.id, row.savedServerRoute) }.size == it.rows.size)
                require(it.retired.size <= 128 && it.retired.all { fence -> routeMatchesVersion(fence.savedServerRoute, fence.version) } && it.retired.distinct().size == it.retired.size)
                require(it.retiredRoutes.size <= 128 && it.retiredRoutes.distinct().size == it.retiredRoutes.size && it.retiredRoutes.all { key -> key.matches(Regex("[a-f0-9]{64}")) })
            }
        } finally { clear.fill(0) }
    }
    private fun decodeRetirementBarriers(encoded: String?, journal: AgentCustodyJournal): Set<String> {
        if (encoded == null) return emptySet()
        require(encoded.length <= 32_768)
        val keys = (json.parseToJsonElement(encoded) as kotlinx.serialization.json.JsonArray).map { (it as kotlinx.serialization.json.JsonPrimitive).content }
        require(keys.size <= 64 && keys.distinct().size == keys.size && keys.all { key ->
            key.matches(Regex("route:[a-f0-9]{64}:[a-f0-9]{64}:[A-Za-z0-9_-]{1,128}")) && journal.rows.any {
                it.savedServerRoute != null && recordKey(it.id, it.savedServerRoute) == key && it.state in setOf("pending", "unknown")
            }
        })
        return keys.toSet()
    }
    private fun encodeRetirement(value: AgentCustodyJournal): String {
        val clear = json.encodeToString(AgentCustodyJournal.serializer(), value).encodeToByteArray()
        require(clear.size <= 65_536)
        val encrypted = try { cipher.encrypt(clear) } finally { clear.fill(0) }
        require(encrypted.iv.size == 12 && encrypted.ciphertext.size >= 16)
        return json.encodeToString(AgentCustodyEnvelope.serializer(), AgentCustodyEnvelope(iv = Base64.encodeToString(encrypted.iv, Base64.NO_WRAP),
            ciphertext = Base64.encodeToString(encrypted.ciphertext, Base64.NO_WRAP))).also { require(it.length <= 100_000) }
    }

    private fun persist(next: List<StoredAgentAction>) {
        val clear = json.encodeToString(AgentCustodyJournal.serializer(), AgentCustodyJournal(rows = next, retired = emptyList(), retiredRoutes = retiredRoutes.toList())).toByteArray(Charsets.UTF_8)
        require(clear.size <= 65_536)
        val sealed = cipher.encrypt(clear); require(sealed.iv.size == 12 && sealed.ciphertext.size >= 16)
        val envelope = AgentCustodyEnvelope(iv = Base64.encodeToString(sealed.iv, Base64.NO_WRAP), ciphertext = Base64.encodeToString(sealed.ciphertext, Base64.NO_WRAP))
        val encoded = json.encodeToString(AgentCustodyEnvelope.serializer(), envelope); require(encoded.length <= 100_000)
        val nextBarriers = next.filter { recordKey(it.id, it.savedServerRoute) in mappedLegacyBarriers &&
            it.savedServerRoute != null && it.state in setOf("pending", "unknown") }.map { recordKey(it.id, it.savedServerRoute) }.toSet()
        val values = linkedMapOf("sealed" to encoded)
        if (nextBarriers.isNotEmpty()) values["mapped-legacy-barriers"] = kotlinx.serialization.json.JsonArray(
            nextBarriers.sorted().map { kotlinx.serialization.json.JsonPrimitive(it) }).toString()
        check(migration.write(values) { preferences.edit().putString("sealed", encoded).commit() }) { "Agent action custody did not commit" }
        mappedLegacyBarriers.retainAll(nextBarriers)
    }
}
