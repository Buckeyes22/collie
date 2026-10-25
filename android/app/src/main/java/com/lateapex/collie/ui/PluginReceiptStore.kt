package com.lateapex.collie.ui

import android.content.Context
import android.content.SharedPreferences
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.SavedServerCustodyRoute
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.data.StartupMigrationSource
import com.lateapex.collie.data.StartupMigrationStep
import com.lateapex.collie.data.StartupMigrationStepReceipt
import com.lateapex.collie.data.StartupMigrationStepResult
import com.lateapex.collie.data.migrationDigest
import com.lateapex.collie.data.SecretCipher
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.VerifiedEncryptedStateFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Non-secret, profile-scoped identity used only to resume owner receipt GETs. */
internal class PluginReceiptOwner private constructor(
    val pairedIdentity: String,
    val scope: Scope,
    val savedServerRoute: SavedServerCustodyRoute? = null,
) {
    fun matches(context: ScopedReadContext, requireCommitted: Boolean): Boolean =
        (!requireCommitted || context.committedStore) &&
            (context.committedServerId == null || savedServerRoute != null && context.publicationLease() != null) &&
            context.key.pairedDeviceIdentity == pairedIdentity &&
            context.key.host == scope.host && context.key.session == scope.session &&
            context.savedServerCustodyRoute() == savedServerRoute

    val storageKey: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
        val fields = listOf(pairedIdentity, scope.host.orEmpty(), scope.session.orEmpty())
        fields.forEach { field ->
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        val profileHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        savedServerRoute?.let { "route_${it.routeHash}_${it.ownerHash}_$profileHash" } ?: profileHash
    }

    override fun toString(): String = "PluginReceiptOwner(<redacted>)"

    companion object {
        fun create(pairedIdentity: String, scope: Scope): PluginReceiptOwner? =
            pairedIdentity.takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let { PluginReceiptOwner(it, scope) }

        fun create(pairedIdentity: String, scope: Scope, route: SavedServerCustodyRoute): PluginReceiptOwner? =
            pairedIdentity.takeIf { it.matches(Regex("[a-f0-9]{64}") ) && it == route.originalScopedCustodyOwner.pairedDeviceIdentity }
                ?.let { PluginReceiptOwner(it, scope, route) }

        fun from(context: ScopedReadContext, scope: Scope): PluginReceiptOwner? {
            if (context.key.host != scope.host || context.key.session != scope.session) return null
            val route = context.savedServerCustodyRoute()
            if (context.committedServerId != null && (route == null || context.publicationLease() == null)) return null
            return if (route == null) create(context.key.pairedDeviceIdentity, scope)
                else create(context.key.pairedDeviceIdentity, scope, route)
        }
    }

    internal fun legacyPeer(): PluginReceiptOwner = PluginReceiptOwner(pairedIdentity, scope)
}

internal enum class PluginReceiptKind(val wireValue: String) {
    OWNER_OPERATION("owner"),
    CONTROL_OPERATION("control"),
    LEGACY_UNKNOWN("legacy");

    companion object {
        fun fromWire(value: String): PluginReceiptKind? = values().firstOrNull { it.wireValue == value }
    }
}

internal data class PendingPluginReceipt(val requestId: String, val kind: PluginReceiptKind) {
    fun encode(): String = "${kind.wireValue}:$requestId"

    companion object {
        fun parse(value: String): PendingPluginReceipt? {
            val separator = value.indexOf(':')
            if (separator < 0) {
                return value.takeIf(REQUEST_ID::matches)?.let { PendingPluginReceipt(it, PluginReceiptKind.LEGACY_UNKNOWN) }
            }
            val kind = PluginReceiptKind.fromWire(value.substring(0, separator)) ?: return null
            val id = value.substring(separator + 1).takeIf(REQUEST_ID::matches) ?: return null
            return PendingPluginReceipt(id, kind)
        }

        private val REQUEST_ID = Regex("[A-Za-z0-9_-]{1,128}")
    }
}

/** Bounded private preferences contain opaque request IDs and finite receipt kinds under a hashed owner key. */
internal class PluginReceiptStore(
    context: Context,
    preferencesName: String = PREFERENCES,
    migrationCipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.plugin-receipts-migration.v1", "collie-plugin-receipts-migration-v1".encodeToByteArray()),
) {
    private val preferences: SharedPreferences = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val migrationJournal = VerifiedEncryptedStateFile(context, "plugin-receipt-migration-${migrationDigest(preferencesName)}", migrationCipher,
        PluginReceiptMigrationJournal.serializer()) { journal ->
        require(journal.migrations.size <= MAX_OWNERS && journal.migrations.distinctBy { it.migrationId }.size == journal.migrations.size)
        require(journal.migrations.all { it.valid() })
    }
    @Volatile internal var beforeSourceCleanupForTesting: () -> Unit = {}
    @Volatile internal var returnFalseAfterNextTargetCommitForTesting: Boolean = false
    internal var beforeMigrationProofCommitForTesting: () -> Unit
        get() = migrationJournal.beforeCommitForTesting
        set(value) { migrationJournal.beforeCommitForTesting = value }

    internal fun startupMigrationStep() = StartupMigrationStep("plugin-receipts", ::reconcileLegacyExact)

    /** Reconcile only exact legacy owner hashes that can be recomputed from the source identity
     * and a scope explicitly captured by startup. Other opaque partitions remain inert barriers. */
    internal fun reconcileLegacyExact(source: StartupMigrationSource): StartupMigrationStepResult = synchronized(LOCK) {
        try {
        val route = source.importedRoute
        val owner = source.originalOwner
        if (source.sourceProof.incarnation != source.originalIncarnation) return@synchronized StartupMigrationStepResult.Unavailable
        if (route == null) {
            val migrationId = source.migrationId
            if (!migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return@synchronized StartupMigrationStepResult.Unavailable
            val legacyOwners = readLegacyOwnerKeys()
            val sourceImage = legacyOwners.sorted().joinToString("\n") { key ->
                sourcePartitionImage(key) }
            val sourceDigest = migrationDigest("plugin-receipts-source-v1", source.sourceProof.envelopeDigest, sourceImage)
            val quarantineRows = legacyOwners.sumOf { readRawSet("${PREFIX}_$it").orEmpty().size }
            val expected = PluginReceiptMigration(migrationId, source.sourceProof.envelopeDigest, owner, source.originalIncarnation,
                source.dashboardScopeHint.host, source.dashboardScopeHint.session, sourceDigest,
                migrationDigest("plugin-receipts-target-v1", ""), quarantineDigest(legacyOwners, emptySet()),
                migrationBinding(source), emptyList(), 0, quarantineRows)
            val existing = migrationReceipt(migrationId)
            if (existing != null) {
                return@synchronized if (existing == expected)
                    StartupMigrationStepResult.Reconciled(existing.stepReceipt()) else StartupMigrationStepResult.Unavailable
            }
            if (!writeMigrationReceipt(expected)) return@synchronized StartupMigrationStepResult.Unavailable
            return@synchronized StartupMigrationStepResult.Reconciled(expected.stepReceipt())
        }
        if (source.importedServerId == null || route == null || owner == null ||
            route.originalScopedCustodyOwner != owner || route.credentialIncarnation != source.originalIncarnation ||
            source.sourceProof.incarnation != source.originalIncarnation) return@synchronized StartupMigrationStepResult.Unavailable
        val migrationId = source.migrationId
        if (!migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) return@synchronized StartupMigrationStepResult.Unavailable
        val prior = migrationReceipt(migrationId)
        if (prior != null) {
            if (prior.sourceBinding != migrationBinding(source) || prior.sourceEnvelopeDigest != source.sourceProof.envelopeDigest ||
                prior.originalOwner != owner || prior.originalIncarnation != source.originalIncarnation ||
                prior.scopeHost != source.dashboardScopeHint.host || prior.scopeSession != source.dashboardScopeHint.session) {
                return@synchronized StartupMigrationStepResult.Unavailable
            }
            if (!verifyTargets(prior)) return@synchronized StartupMigrationStepResult.Unavailable
            if (!cleanupSources(prior)) return@synchronized StartupMigrationStepResult.Unavailable
            if (!verifyTargets(prior) || migrationReceipt(migrationId) != prior) return@synchronized StartupMigrationStepResult.Unavailable
            return@synchronized StartupMigrationStepResult.Reconciled(prior.stepReceipt())
        }

        val legacyOwners = readLegacyOwnerKeys()
        val scopes = linkedSetOf(source.dashboardScopeHint, Scope(null, null, false))
        val candidates = scopes.mapNotNull { scope ->
            PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope)?.let { it.storageKey to (scope to it) }
        }.toMap()
        val matchingKeys = legacyOwners.intersect(candidates.keys)
        val sourceImage = legacyOwners.sorted().joinToString("\n") { key ->
            sourcePartitionImage(key)
        }
        val sourceDigest = migrationDigest("plugin-receipts-source-v1", source.sourceProof.envelopeDigest, sourceImage)
        val mapped = matchingKeys.map { key ->
            val (scope, _) = candidates.getValue(key)
            val target = PluginReceiptOwner.create(owner.pairedDeviceIdentity, scope, route)
                ?: return@synchronized StartupMigrationStepResult.Unavailable
            val sourceValues = readRawSet("${PREFIX}_$key").orEmpty().sorted()
            val rows = sourceValues.mapNotNull(PendingPluginReceipt::parse).map(PendingPluginReceipt::encode).toSortedSet()
            PluginReceiptPartition(key, preferences.all.containsKey("${PREFIX}_$key"), sourceValues,
                sourceValues.filter { PendingPluginReceipt.parse(it) != null }.sorted(),
                target.storageKey, rows.toList())
        }
        val matchedReceipts = mapped.sumOf { it.mappedSourceValues.size }
        val quarantineRows = (legacyOwners.sumOf { readRawSet("${PREFIX}_$it").orEmpty().size } - matchedReceipts).coerceAtLeast(0)
        if (mapped.any { it.targetValues.size > MAX_PENDING }) return@synchronized StartupMigrationStepResult.Unavailable
        val targetDigest = migrationDigest("plugin-receipts-target-v1", mapped.sortedBy { it.sourceKey }.joinToString("\n") {
            "${it.targetKey}:${it.targetValues.joinToString("\u0000") }"
        })
        val expected = PluginReceiptMigration(migrationId, source.sourceProof.envelopeDigest, owner, source.originalIncarnation,
            source.dashboardScopeHint.host, source.dashboardScopeHint.session, sourceDigest, targetDigest,
            quarantineDigest(legacyOwners, matchingKeys), migrationBinding(source), mapped, matchedReceipts, quarantineRows)
        val owners = readOwners()
        // Existing equal target data can be a prior target write whose ACK was lost. Different
        // data is foreign custody and is never overwritten.
        for (partition in mapped) {
            val rawKey = "${PREFIX}_${partition.targetKey}"
            val targetExists = preferences.all.containsKey(rawKey)
            val targetRows = readRawSet(rawKey)
            if (targetExists && targetRows == null) return@synchronized StartupMigrationStepResult.Unavailable
            if (targetRows != null && targetRows.toSortedSet() != partition.targetValues.toSortedSet())
                return@synchronized StartupMigrationStepResult.Unavailable
            if (!targetExists && partition.targetValues.isEmpty() && partition.targetKey in owners)
                return@synchronized StartupMigrationStepResult.Unavailable
        }
        // Keep the legacy owner index intact until the encrypted source/target proof is durable.
        // The routed partitions are not exposed to normal UI before startup reaches READY.
        val editor = preferences.edit().putStringSet(OWNERS, owners)
        mapped.forEach { partition ->
            if (partition.targetValues.isNotEmpty()) editor.putStringSet("${PREFIX}_${partition.targetKey}", partition.targetValues.toSet())
        }
        if (!editor.commit()) return@synchronized StartupMigrationStepResult.Unavailable
        if (returnFalseAfterNextTargetCommitForTesting) {
            returnFalseAfterNextTargetCommitForTesting = false
            return@synchronized StartupMigrationStepResult.Unavailable
        }
        if (!verifyTargets(expected)) {
            return@synchronized StartupMigrationStepResult.Unavailable
        }
        if (!writeMigrationReceipt(expected)) return@synchronized StartupMigrationStepResult.Unavailable
        if (!cleanupSources(expected)) return@synchronized StartupMigrationStepResult.Unavailable
        if (!verifyTargets(expected) || migrationReceipt(migrationId) != expected) return@synchronized StartupMigrationStepResult.Unavailable
        StartupMigrationStepResult.Reconciled(expected.stepReceipt())
        } catch (_: Exception) {
            StartupMigrationStepResult.Unavailable
        }
    }

    fun pending(owner: PluginReceiptOwner): LinkedHashMap<String, PluginReceiptKind> = synchronized(LOCK) {
        if (isRetired(owner.savedServerRoute)) return@synchronized linkedMapOf()
        read(owner).associateTo(linkedMapOf<String, PluginReceiptKind>()) { it.requestId to it.kind }
    }

    fun add(owner: PluginReceiptOwner, requestId: String, kind: PluginReceiptKind): Boolean = synchronized(LOCK) {
        if (!REQUEST_ID.matches(requestId) || kind == PluginReceiptKind.LEGACY_UNKNOWN) return false
        if (isRetired(owner.savedServerRoute)) return false
        if (owner.savedServerRoute != null && read(owner.legacyPeer()).any { it.requestId == requestId }) return false
        val current = read(owner)
        val existing = current.firstOrNull { it.requestId == requestId }
        if (existing != null) return@synchronized existing.kind == kind
        if (current.size >= MAX_PENDING) return@synchronized false
        val owners = readOwners()
        val ownerKey = owner.storageKey
        if (ownerKey !in owners && owners.size >= MAX_OWNERS) return@synchronized false
        preferences.edit()
            .putStringSet(storageKey(owner), (current + PendingPluginReceipt(requestId, kind)).mapTo(linkedSetOf<String>()) { it.encode() })
            .putStringSet(OWNERS, owners + ownerKey)
            .commit()
    }

    fun remove(owner: PluginReceiptOwner, requestId: String): Boolean = synchronized(LOCK) {
        if (isRetired(owner.savedServerRoute)) return@synchronized true
        val current = read(owner)
        val remaining = current.filterNot { it.requestId == requestId }
        if (remaining.size == current.size) return@synchronized true
        val edit = preferences.edit()
        if (remaining.isEmpty()) {
            edit.remove(storageKey(owner)).putStringSet(OWNERS, readOwners() - owner.storageKey)
        } else {
            edit.putStringSet(storageKey(owner), remaining.mapTo(linkedSetOf<String>()) { it.encode() })
        }
        edit.commit()
    }

    /**
     * Tombstone and remove this route's receipt partitions, including when none exist. Call only
     * for explicit committed saved-server/credential removal; lane disposal, navigation/scope
     * changes, and ordinary authentication freezes must preserve pending UNKNOWN receipts.
     */
    fun retireSavedServer(route: SavedServerCustodyRoute): Boolean = synchronized(LOCK) {
        val marker = retiredRouteKey(route)
        val existing = preferences.getString(marker, null)
        if (existing != null && existing != route.ownerHash) return@synchronized false
        if (existing == null) {
            if (preferences.all.keys.count { it.startsWith(RETIRED_ROUTE_PREFIX) } >= MAX_RETIRED_ROUTES) return@synchronized false
            if (!preferences.edit().putString(marker, route.ownerHash).commit()) return@synchronized false
        }
        val routePrefix = "route_${route.routeHash}_${route.ownerHash}_"
        val owners = readOwners()
        val retired = owners.filter { it.startsWith(routePrefix) }.toSet()
        val editor = preferences.edit().putStringSet(OWNERS, owners - retired)
        retired.forEach { editor.remove("${PREFIX}_$it") }
        editor.commit()
    }

    private fun read(owner: PluginReceiptOwner): List<PendingPluginReceipt> = try {
        preferences.getStringSet(storageKey(owner), emptySet()).orEmpty()
            .asSequence().mapNotNull { PendingPluginReceipt.parse(it) }.take(MAX_PENDING).toList()
    } catch (_: ClassCastException) {
        emptyList()
    }

    private fun readRawSet(key: String): Set<String>? = try { preferences.getStringSet(key, null)?.toSet() } catch (_: ClassCastException) { null }
    private fun verifyTargets(migration: PluginReceiptMigration): Boolean {
        val digest = migrationDigest("plugin-receipts-target-v1", migration.partitions.sortedBy { it.sourceKey }.joinToString("\n") {
            "${it.targetKey}:${it.targetValues.joinToString("\u0000") }"
        })
        if (digest != migration.targetDigest) return false
        return migration.partitions.all { partition ->
            val key = "${PREFIX}_${partition.targetKey}"
            val exists = preferences.all.containsKey(key)
            val raw = readRawSet(key)
            if (exists && raw == null) false
            else if (partition.targetValues.isEmpty()) raw == null || raw.isEmpty()
            else raw?.toSortedSet() == partition.targetValues.toSortedSet()
        }
    }

    /** Delete only the exact mapped strings captured before target read-back. A changed source
     * partition is a successor: preserve it and keep startup in recovery rather than erasing it. */
    private fun cleanupSources(migration: PluginReceiptMigration): Boolean {
        beforeSourceCleanupForTesting()
        val owners = readOwners()
        val nextOwners = owners.toMutableSet()
        val editor = preferences.edit()
        for (partition in migration.partitions) {
            val key = "${PREFIX}_${partition.sourceKey}"
            val exists = preferences.all.containsKey(key)
            val raw = readRawSet(key)
            if (exists && raw == null) return false
            val original = partition.sourceValues.toSet()
            val mapped = partition.mappedSourceValues.toSet()
            val remaining = original - mapped
            val current = raw?.toSet()
            if (!partition.sourceWasPresent && original.isNotEmpty()) return false
            if (current == original) {
                if (remaining.isEmpty()) editor.remove(key) else editor.putStringSet(key, remaining)
            } else if (current != remaining && !(current == null && remaining.isEmpty())) {
                return false
            }
            // The legacy bucket no longer participates in active owner-capacity accounting once
            // at least one mapped receipt moved. Any malformed remainder stays in its raw key
            // as an inert duplicate barrier and remains discoverable by the bounded key scan.
            if (partition.mappedSourceValues.isNotEmpty()) nextOwners.remove(partition.sourceKey)
        }
        migration.partitions.filter { it.targetValues.isNotEmpty() }.forEach { nextOwners += it.targetKey }
        if (nextOwners.size > MAX_OWNERS) return false
        editor.putStringSet(OWNERS, nextOwners)
        if (!editor.commit()) return false
        for (partition in migration.partitions) {
            val key = "${PREFIX}_${partition.sourceKey}"
            val current = readRawSet(key)?.toSet()
            val remaining = partition.sourceValues.toSet() - partition.mappedSourceValues.toSet()
            if (current != remaining && !(current == null && remaining.isEmpty())) return false
        }
        return readOwners().containsAll(migration.partitions.filter { it.targetValues.isNotEmpty() }.map { it.targetKey })
    }

    private fun migrationBinding(source: StartupMigrationSource): String = migrationDigest(
        "plugin-receipts-binding-v1", source.migrationId, source.sourceProof.envelopeDigest,
        source.originalOwner?.storageIdentity.orEmpty(), source.originalIncarnation.orEmpty(),
        source.importedRoute?.routeHash.orEmpty(), source.importedServerId?.value.orEmpty(),
        source.dashboardScopeHint.host.orEmpty(), source.dashboardScopeHint.session.orEmpty())

    private fun sourcePartitionImage(key: String): String {
        val rawKey = "${PREFIX}_$key"
        val values = readRawSet(rawKey).orEmpty().sorted().joinToString("\u0000")
        return "$key:${if (preferences.all.containsKey(rawKey)) "present" else "absent"}:$values"
    }

    private fun readLegacyOwnerKeys(): Set<String> = (readOwners() + preferences.all.keys.asSequence()
        .filter { it.startsWith("${PREFIX}_") }.map { it.removePrefix("${PREFIX}_") }
        .filter { it.matches(Regex("[a-f0-9]{64}")) }).filter { it.matches(Regex("[a-f0-9]{64}")) }.toSet()
    private fun quarantineDigest(owners: Set<String>, matching: Set<String>) = migrationDigest(
        "plugin-receipts-quarantine-v1", owners.filterNot { it in matching }.sorted().joinToString("\n") { key ->
            sourcePartitionImage(key) })

    private fun storageKey(owner: PluginReceiptOwner) = "${PREFIX}_${owner.storageKey}"

    private fun isRetired(route: SavedServerCustodyRoute?): Boolean = route != null && preferences.contains(retiredRouteKey(route))
    private fun retiredRouteKey(route: SavedServerCustodyRoute) = "$RETIRED_ROUTE_PREFIX${route.routeHash}_${route.ownerHash}"

    private fun readOwners(): Set<String> = try {
        preferences.getStringSet(OWNERS, emptySet()).orEmpty()
            .asSequence().filter { it.matches(Regex("(?:[a-f0-9]{64}|route_[a-f0-9]{64}_[a-f0-9]{64}_[a-f0-9]{64})")) }.take(MAX_OWNERS).toCollection(linkedSetOf())
    } catch (_: ClassCastException) {
        emptySet()
    }

    private companion object {
        const val PREFERENCES = "host_plugin_receipts_v1"
        const val PREFIX = "profile"
        const val MAX_PENDING = 32
        const val MAX_OWNERS = 16
        const val OWNERS = "owners"
        const val RETIRED_ROUTE_PREFIX = "retired_route_"
        const val MAX_RETIRED_ROUTES = 128
        const val MIGRATION_PREFIX = "startup_migration_plugin_receipts_"
        val REQUEST_ID = Regex("[A-Za-z0-9_-]{1,128}")
        val LOCK = Any()
    }

    private fun migrationReceipt(id: String): PluginReceiptMigration? = migrationJournal.read()?.migrations?.singleOrNull { it.migrationId == id }
    private fun writeMigrationReceipt(receipt: PluginReceiptMigration): Boolean {
        val current = migrationJournal.read() ?: PluginReceiptMigrationJournal()
        val prior = current.migrations.singleOrNull { it.migrationId == receipt.migrationId }
        if (prior != null) return prior == receipt
        migrationJournal.write(current.copy(migrations = current.migrations + receipt))
        return migrationJournal.read()?.migrations?.singleOrNull { it.migrationId == receipt.migrationId } == receipt
    }
}

@Serializable
private data class PluginReceiptMigrationJournal(val migrations: List<PluginReceiptMigration> = emptyList())

@Serializable
private data class PluginReceiptMigration(
    val migrationId: String, val sourceEnvelopeDigest: String, val originalOwner: com.lateapex.collie.data.ScopedCustodyOwner?,
    val originalIncarnation: String?, val scopeHost: String?, val scopeSession: String?, val sourceDigest: String,
    val targetDigest: String, val quarantinedDigest: String, val sourceBinding: String,
    val partitions: List<PluginReceiptPartition>, val mappedCount: Int, val quarantinedCount: Int,
) {
    fun valid(): Boolean = migrationId.matches(Regex("[A-Za-z0-9_-]{1,128}")) &&
        sourceEnvelopeDigest.matches(Regex("[a-f0-9]{64}")) && sourceDigest.matches(Regex("[a-f0-9]{64}")) &&
        targetDigest.matches(Regex("[a-f0-9]{64}")) && quarantinedDigest.matches(Regex("[a-f0-9]{64}")) &&
        sourceBinding.matches(Regex("[a-f0-9]{64}")) && partitions.size <= 2 && partitions.all { it.valid() } &&
        mappedCount in 0..512 && quarantinedCount in 0..512 &&
        (originalIncarnation == null || runCatching { java.util.UUID.fromString(originalIncarnation).toString() == originalIncarnation }.getOrDefault(false))
    fun stepReceipt() = StartupMigrationStepReceipt("plugin-receipts", mappedCount, quarantinedCount,
        sourceDigest, migrationDigest("plugin-receipts-receipt-v1", migrationId, sourceEnvelopeDigest, targetDigest, quarantinedDigest))
}

@Serializable
private data class PluginReceiptPartition(
    val sourceKey: String, val sourceWasPresent: Boolean, val sourceValues: List<String>,
    val mappedSourceValues: List<String>, val targetKey: String, val targetValues: List<String>,
) {
    fun valid(): Boolean = sourceKey.matches(Regex("[a-f0-9]{64}")) &&
        targetKey.matches(Regex("route_[a-f0-9]{64}_[a-f0-9]{64}_[a-f0-9]{64}")) &&
        (sourceWasPresent || sourceValues.isEmpty()) &&
        sourceValues.size <= 256 && sourceValues.distinct().size == sourceValues.size &&
        mappedSourceValues.size <= sourceValues.size && mappedSourceValues.distinct().size == mappedSourceValues.size &&
        sourceValues.containsAll(mappedSourceValues) && mappedSourceValues.all { PendingPluginReceipt.parse(it) != null } &&
        targetValues.size <= 32 && targetValues.distinct().size == targetValues.size &&
        targetValues.all { PendingPluginReceipt.parse(it) != null } &&
        targetValues.toSet() == mappedSourceValues.mapNotNull(PendingPluginReceipt::parse).map(PendingPluginReceipt::encode).toSet()
}
