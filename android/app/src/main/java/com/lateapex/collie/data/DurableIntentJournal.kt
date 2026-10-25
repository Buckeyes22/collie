package com.lateapex.collie.data

import android.content.Context
import android.util.AtomicFile
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.network.DurableAnswerRequest
import com.lateapex.collie.network.DurableControlRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.util.UUID

@Serializable
data class DurableIntentOwner(val origin: String, val credentialHash: String, val host: String?, val session: String?, val paneId: String) {
    override fun toString() = "DurableIntentOwner(<private>)"
    internal fun valid(): Boolean = runCatching {
        val uri = java.net.URI(origin)
        uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null &&
            origin.length <= 2048 && origin.endsWith('/') && credentialHash.matches(Regex("[0-9a-f]{64}")) &&
            listOfNotNull(host, session, paneId).all { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
    }.getOrDefault(false)
    companion object {
        fun from(connection: Connection, address: PaneAddress): DurableIntentOwner {
            require(connection.isPaired)
            return DurableIntentOwner(connection.origin.value,
                digest((connection.origin.value + "\u0000" + connection.token.orEmpty()).encodeToByteArray()),
                address.scope.host, address.scope.session, address.paneId).also { require(it.valid()) }
        }
        internal fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

@Serializable
data class DurableIntentRecord(
    val owner: DurableIntentOwner, val action: String, val requestId: String, val requestJson: String,
    /** Optional inert route; original credential hash, request body and receipt identity remain exact. */
    val savedServerRoute: SavedServerCustodyRoute? = null,
) {
    override fun toString() = "DurableIntentRecord(action=$action, body=<private>)"
}

/** One unresolved device intent per exact scope. It never sends requests or grants authority. */
class DurableIntentJournal(context: Context, private val cipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.durable-intents.v1")) {
    sealed interface Lookup {
        data object Empty : Lookup
        data class Pending(val record: DurableIntentRecord) : Lookup
        data object Unreadable : Lookup
    }
    private val migration = StartupMutationState(context, "durable-chat", cipher, maximumBytes = 4 * 1024 * 1024)
    internal val startupMigrationStateForTesting get() = migration
    private val directory = File(context.noBackupFilesDir, "durable-intents-v1")
    // Bodies are independent bounded encrypted files, outside legacy enumeration and quota counts.
    private val adoptedDirectory = File(context.noBackupFilesDir, "durable-intents-adopted-v1")
    private val migrationFile = File(context.noBackupFilesDir, "startup-mutation-durable-chat-v1")
    private val json = Json { encodeDefaults = true; explicitNulls = false }
    @Volatile internal var afterAdoptedCopyForTesting: () -> Unit = {}
    @Volatile internal var afterResolutionCommitForTesting: () -> Unit = {}

    init { synchronized(publication) { runCatching { finishMigrationCleanup() } } }

    private fun file(owner: DurableIntentOwner, route: SavedServerCustodyRoute? = null): AtomicFile {
        require(owner.valid())
        val name = ownerName(owner)
        if (route == null) return AtomicFile(File(directory, name))
        return AtomicFile(File(directory, "route-${route.routeHash}-${route.ownerHash}-$name"))
    }
    private fun ownerName(owner: DurableIntentOwner) = DurableIntentOwner.digest(json.encodeToString(DurableIntentOwner.serializer(), owner).encodeToByteArray())
    private fun adoptedFile(entry: ChatMigrationEntry) = AtomicFile(File(adoptedDirectory, entry.name))
    fun read(owner: DurableIntentOwner): Lookup = readAt(owner, null)
    fun read(route: SavedServerCustodyRoute, owner: DurableIntentOwner): Lookup = readAt(owner, route)

    private fun readAt(owner: DurableIntentOwner, route: SavedServerCustodyRoute?): Lookup = synchronized(publication) {
        if (!owner.valid()) return Lookup.Unreadable
        if (route != null && (!routeOwnerMatches(route, owner) || routeRetired(route))) return Lookup.Empty
        return try {
            val index = migrationIndex()
            if (index == null && route == null) readUnindexedCopy(owner)?.let { return Lookup.Pending(it) }
            val entry = index?.entries?.singleOrNull { it.owner == owner && it.serverId != null }
            if (entry != null && (route == null || entry.route == route)) {
                if (!entry.resolved) {
                    // The adopted entry is authority. Source absence/corruption never resolves it.
                    val record = readAdopted(entry)
                    return Lookup.Pending(if (route == null) record else record.copy(savedServerRoute = route))
                }
                cleanupEntry(entry)
                if (route == null && sameOriginalSource(entry)) return Lookup.Empty
            }
            readPhysical(owner, route)
        } catch (_: Exception) { Lookup.Unreadable }
    }
    private fun readUnindexedCopy(owner: DurableIntentOwner): DurableIntentRecord? {
        val target = AtomicFile(File(adoptedDirectory, ownerName(owner)))
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return null
        return decodeRecord(readBytes(target)).also { require(it.owner == owner && it.savedServerRoute == null) }
    }
    private fun readPhysical(owner: DurableIntentOwner, route: SavedServerCustodyRoute?): Lookup {
        val target = file(owner, route)
        if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return Lookup.Empty
        return runCatching {
            val record = decodeRecord(readBytes(target))
            require(record.owner == owner && record.savedServerRoute == route)
            Lookup.Pending(record)
        }.getOrDefault(Lookup.Unreadable)
    }
    private fun readBytes(target: AtomicFile): ByteArray = target.openRead().use { it.readNBytes(MAX_FILE_BYTES + 1) }.also {
        require(it.size in 1..MAX_FILE_BYTES)
    }
    private fun decodeRecord(bytes: ByteArray): DurableIntentRecord {
        require(bytes.size in 29..MAX_FILE_BYTES)
        val clear = cipher.decrypt(CipherEnvelope(bytes.copyOfRange(0, 12), bytes.copyOfRange(12, bytes.size)))
        return try {
            require(clear.size <= MAX_FILE_BYTES)
            json.decodeFromString<DurableIntentRecord>(clear.decodeToString(throwOnInvalidSequence = true)).also { require(valid(it)) }
        } finally { clear.fill(0) }
    }
    private fun recordDigest(record: DurableIntentRecord) = DurableIntentOwner.digest(json.encodeToString(DurableIntentRecord.serializer(), record).encodeToByteArray())
    private fun readAdopted(entry: ChatMigrationEntry): DurableIntentRecord {
        val bytes = readBytes(adoptedFile(entry))
        require(DurableIntentOwner.digest(bytes) == entry.sourceDigest)
        return decodeRecord(bytes).also {
            require(it.owner == entry.owner && it.savedServerRoute == null && it.requestId == entry.requestId && recordDigest(it) == entry.recordDigest)
        }
    }

    /** Compare exact immutable custody; no path converts a restored operation into replay authority. */
    fun reserve(owner: DurableIntentOwner, action: String, requestId: String, requestJson: String): Boolean = synchronized(publication) {
        reserveAt(owner, action, requestId, requestJson, null)
    }
    fun reserve(route: SavedServerCustodyRoute, owner: DurableIntentOwner, action: String, requestId: String, requestJson: String): Boolean = synchronized(publication) {
        reserveAt(owner, action, requestId, requestJson, route)
    }
    private fun reserveAt(owner: DurableIntentOwner, action: String, requestId: String, requestJson: String,
        route: SavedServerCustodyRoute?): Boolean {
        if (route != null && (!routeOwnerMatches(route, owner) || routeRetired(route))) return false
        if (route != null && read(owner) != Lookup.Empty) return false
        val record = DurableIntentRecord(owner, action, requestId, requestJson, route)
        if (!valid(record)) return false
        when (val existing = readAt(owner, route)) {
            Lookup.Unreadable -> return false
            is Lookup.Pending -> return existing.record == record
            Lookup.Empty -> Unit
        }
        val plaintext = json.encodeToString(DurableIntentRecord.serializer(), record).encodeToByteArray()
        if (plaintext.size > MAX_FILE_BYTES - 64) return false
        return runCatching {
            require(directory.isDirectory || directory.mkdirs())
            val active = migrationIndex()?.entries?.count { it.serverId != null && !it.resolved } ?: 0
            val physical = directory.listFiles().orEmpty().map { it.name.removeSuffix(".bak").removeSuffix(".new") }
                .filterNot { it.endsWith(".retired") }.distinct().size
            require(active + physical < MAX_OWNERS)
            val encrypted = cipher.encrypt(plaintext)
            require(encrypted.iv.size == 12)
            writeBytes(file(owner, route), encrypted.iv + encrypted.ciphertext)
            require(readPhysical(owner, route) == Lookup.Pending(record))
            true
        }.getOrDefault(false)
    }

    /** Commit a body-free exact-resolution marker before deleting either encrypted body copy. */
    fun clear(owner: DurableIntentOwner, requestId: String): Boolean = synchronized(publication) {
        clearExact(null, owner, requestId)
    }
    fun clear(route: SavedServerCustodyRoute, owner: DurableIntentOwner, requestId: String): Boolean = synchronized(publication) {
        clearExact(route, owner, requestId)
    }
    /** Full immutable row CAS; the caller's original actor admission remains outside this lock. */
    fun clear(owner: DurableIntentOwner, expected: DurableIntentRecord): Boolean = synchronized(publication) {
        if ((readAt(owner, null) as? Lookup.Pending)?.record != expected) return false
        clearExact(null, owner, expected.requestId)
    }
    fun clear(route: SavedServerCustodyRoute, owner: DurableIntentOwner, expected: DurableIntentRecord): Boolean = synchronized(publication) {
        if ((readAt(owner, route) as? Lookup.Pending)?.record != expected) return false
        clearExact(route, owner, expected.requestId)
    }

    /** Opaque exact bytes/presence evidence; unreadable ciphertext never becomes recoverable authority. */
    fun unreadableWitness(owner: DurableIntentOwner): String? = synchronized(publication) { unreadableWitnessAt(null, owner) }
    fun unreadableWitness(route: SavedServerCustodyRoute, owner: DurableIntentOwner): String? = synchronized(publication) { unreadableWitnessAt(route, owner) }
    private fun unreadableWitnessAt(route: SavedServerCustodyRoute?, owner: DurableIntentOwner): String? = runCatching {
        if (readAt(owner, route) != Lookup.Unreadable) return@runCatching null
        val paths = listOf(migrationFile, file(owner, route).baseFile, file(owner).baseFile,
            File(adoptedDirectory, ownerName(owner))).distinctBy { it.absolutePath }
        val fields = mutableListOf("durable-unreadable-v1", ownerName(owner), route?.routeHash.orEmpty(), route?.ownerHash.orEmpty())
        paths.forEach { base -> listOf("", ".bak", ".new").forEach { suffix ->
            val path = File(base.path + suffix)
            fields += path.name
            if (!path.exists()) fields += "absent" else {
                require(path.isFile)
                val limit = if (base == migrationFile) 4 * 1024 * 1024 else MAX_FILE_BYTES
                val bytes = path.inputStream().use { it.readNBytes(limit + 1) }
                require(bytes.size <= limit)
                fields += "present:${bytes.size}:${DurableIntentOwner.digest(bytes)}"
            }
        } }
        migrationDigest(*fields.toTypedArray())
    }.getOrNull()
    fun discardUnreadable(owner: DurableIntentOwner, expectedWitness: String): Boolean = synchronized(publication) {
        if (unreadableWitnessAt(null, owner) != expectedWitness) return false
        discardUnreadable(owner)
    }
    fun discardUnreadable(route: SavedServerCustodyRoute, owner: DurableIntentOwner, expectedWitness: String): Boolean = synchronized(publication) {
        if (unreadableWitnessAt(route, owner) != expectedWitness) return false
        discardUnreadable(route, owner)
    }

    private fun clearExact(route: SavedServerCustodyRoute?, owner: DurableIntentOwner, requestId: String): Boolean = runCatching {
        val entry = migrationIndex()?.entries?.singleOrNull { it.owner == owner && it.serverId != null &&
            (route == null || it.route == route) && it.requestId == requestId }
        if (entry != null) {
            if (!entry.resolved) {
                require((readAt(owner, route) as? Lookup.Pending)?.record?.requestId == requestId)
                resolveEntries(setOf(entry.name))
                afterResolutionCommitForTesting()
            }
            cleanupEntry(entry.copy(resolved = true))
            return@runCatching readAt(owner, route) == Lookup.Empty
        }
        val held = readAt(owner, route)
        if (held !is Lookup.Pending || held.record.requestId != requestId) return@runCatching false
        if (route == null && migrationIndex() == null) {
            val orphan = readUnindexedCopy(owner)
            if (orphan != null) {
                require(orphan == held.record)
                deleteVerified(AtomicFile(File(adoptedDirectory, ownerName(owner))))
            }
        }
        if (readPhysical(owner, route) == held) deleteVerified(file(owner, route))
        readAt(owner, route) == Lookup.Empty
    }.getOrDefault(false)
    fun discardUnreadable(owner: DurableIntentOwner): Boolean = synchronized(publication) {
        if (!owner.valid() || read(owner) != Lookup.Unreadable) return false
        runCatching {
            val entry = migrationIndex()?.entries?.singleOrNull { it.owner == owner && it.serverId != null }
            if (entry != null) { resolveEntries(setOf(entry.name)); cleanupEntry(entry.copy(resolved = true)) }
            else {
                if (migrationIndex() == null) deleteVerified(AtomicFile(File(adoptedDirectory, ownerName(owner))))
                deleteVerified(file(owner))
            }
            read(owner) == Lookup.Empty
        }.getOrDefault(false)
    }
    fun discardUnreadable(route: SavedServerCustodyRoute, owner: DurableIntentOwner): Boolean = synchronized(publication) {
        if (!owner.valid() || read(route, owner) != Lookup.Unreadable) return false
        runCatching {
            val entry = migrationIndex()?.entries?.singleOrNull { it.owner == owner && it.route == route && it.serverId != null }
            if (entry != null) { resolveEntries(setOf(entry.name)); cleanupEntry(entry.copy(resolved = true)) }
            else deleteVerified(file(owner, route))
            read(route, owner) == Lookup.Empty
        }.getOrDefault(false)
    }
    fun retire(owner: DurableIntentOwner): Boolean = synchronized(publication) {
        if (!owner.valid()) return false
        runCatching {
            val entry = migrationIndex()?.entries?.singleOrNull { it.owner == owner && it.serverId != null }
            if (entry != null) { resolveEntries(setOf(entry.name)); cleanupEntry(entry.copy(resolved = true)) }
            else {
                if (migrationIndex() == null) deleteVerified(AtomicFile(File(adoptedDirectory, ownerName(owner))))
                deleteVerified(file(owner))
            }
            read(owner) == Lookup.Empty
        }.getOrDefault(false)
    }
    fun retire(route: SavedServerCustodyRoute): Boolean = synchronized(publication) {
        runCatching {
            require(directory.isDirectory || directory.mkdirs())
            require(routeMarkerExists(route) || retiredRouteMarkerCount() < MAX_RETIRED_ROUTES)
            val bytes = "${route.routeHash}:${route.ownerHash}".encodeToByteArray()
            val marker = AtomicFile(File(directory, routeMarkerName(route)))
            writeBytes(marker, bytes)
            require(marker.openRead().use { it.readBytes().contentEquals(bytes) })
            val mapped = migrationIndex()?.entries.orEmpty().filter { it.route == route }
            resolveEntries(mapped.map { it.name }.toSet())
            mapped.forEach { cleanupEntry(it.copy(resolved = true)) }
            requireNotNull(directory.listFiles()).filter { it.name.startsWith("route-${route.routeHash}-${route.ownerHash}-") }
                .forEach { deleteVerified(AtomicFile(it)) }
            true
        }.getOrDefault(false)
    }

    /** Copy/read-back each bounded body, then atomically publish a compact authority index. */
    internal fun reconcileStartupMigration(source: StartupMigrationSource): StartupMigrationStepResult = synchronized(publication) {
        try {
            migration.existing(source)?.let {
                finishMigrationCleanup()
                migrationIndex()?.entries.orEmpty().filter { row -> row.serverId != null && !row.resolved }.forEach(::readAdopted)
                return@synchronized StartupMigrationStepResult.Reconciled(it)
            }
            val files = if (!directory.exists()) emptyList() else requireNotNull(directory.listFiles()).toList()
            require(files.size <= (MAX_OWNERS + MAX_RETIRED_ROUTES) * 3)
            require(files.all { it.isFile && (LEGACY_NAME.matches(it.name.removeSuffix(".bak").removeSuffix(".new")) || it.name.startsWith("route-")) })
            val staged = if (!adoptedDirectory.exists()) emptyList() else requireNotNull(adoptedDirectory.listFiles()).toList()
            require(staged.size <= MAX_OWNERS * 3 && staged.all { it.isFile && LEGACY_NAME.matches(it.name.removeSuffix(".bak").removeSuffix(".new")) })
            val names = (files + staged).map { it.name.removeSuffix(".bak").removeSuffix(".new") }.filter { LEGACY_NAME.matches(it) }.distinct().sorted()
            require(names.size <= MAX_OWNERS)
            val connection = source.connection
            val exactHash = connection?.let { DurableIntentOwner.digest((it.origin.value + "\u0000" + it.token.orEmpty()).encodeToByteArray()) }
            val entries = names.map { name ->
                val pendingCopy = AtomicFile(File(adoptedDirectory, name))
                val hasCopy = pendingCopy.baseFile.exists() || File(pendingCopy.baseFile.path + ".bak").exists()
                val bytes = readBytes(if (hasCopy) pendingCopy else AtomicFile(File(directory, name)))
                val record = runCatching { decodeRecord(bytes).also { require(it.savedServerRoute == null && ownerName(it.owner) == name) } }.getOrNull()
                val matched = record != null && source.importedServerId != null && connection?.isPaired == true &&
                    record.owner.origin == connection.origin.value && record.owner.credentialHash == exactHash
                require(!hasCopy || matched) { "Uncommitted adoption no longer matches the startup source" }
                val entry = ChatMigrationEntry(name, DurableIntentOwner.digest(bytes), record?.owner, record?.requestId,
                    record?.let(::recordDigest), if (matched) source.importedServerId?.value else null,
                    if (matched) source.importedRoute else null)
                if (matched) {
                    require(adoptedDirectory.isDirectory || adoptedDirectory.mkdirs())
                    writeBytes(adoptedFile(entry), bytes)
                    require(readAdopted(entry) == record)
                    afterAdoptedCopyForTesting()
                }
                entry
            }
            val index = ChatMigrationIndex(entries)
            val receipt = migration.reconcile(source, entries.count { it.serverId != null }, entries.count { it.serverId == null }) {
                check(migration.write(mapOf("index" to json.encodeToString(ChatMigrationIndex.serializer(), index))) { false })
            }
            finishMigrationCleanup()
            StartupMigrationStepResult.Reconciled(receipt)
        } catch (_: Exception) { StartupMigrationStepResult.Unavailable }
    }
    private fun migrationIndex(): ChatMigrationIndex? = migration.readCurrent("index")?.let(::decodeMigrationIndex)
    private fun decodeMigrationIndex(encoded: String): ChatMigrationIndex = encoded.let {
        json.decodeFromString(ChatMigrationIndex.serializer(), it).also { index ->
            require(index.entries.size <= MAX_OWNERS && index.entries.map { row -> row.name }.distinct().size == index.entries.size)
            index.entries.forEach { row ->
                require(LEGACY_NAME.matches(row.name) && LEGACY_NAME.matches(row.sourceDigest))
                require(row.owner == null || row.owner.valid() && ownerName(row.owner) == row.name)
                require(row.serverId == null || row.owner != null && row.requestId != null && row.recordDigest?.matches(LEGACY_NAME) == true)
                require(row.route == null || row.route.serverId.value == row.serverId)
                require(!row.resolved || row.serverId != null)
            }
        }
    }
    private fun resolveEntries(names: Set<String>) {
        if (names.isEmpty()) return
        // Every journal instance holds publication. The helper also holds its shared source
        // lock across fresh decode, exact transformation, commit and authenticated readback.
        requireNotNull(migration.retireFromCommitted { values ->
            val index = decodeMigrationIndex(requireNotNull(values["index"]))
            require(names.all { name -> index.entries.any { it.name == name && it.serverId != null } })
            val next = index.copy(entries = index.entries.map { if (it.name in names) it.copy(resolved = true) else it })
            values.toMutableMap().apply { put("index", json.encodeToString(ChatMigrationIndex.serializer(), next)) }
        })
    }
    private fun sameOriginalSource(entry: ChatMigrationEntry): Boolean {
        val original = AtomicFile(File(directory, entry.name))
        if (!original.baseFile.exists() && !File(original.baseFile.path + ".bak").exists()) return false
        return DurableIntentOwner.digest(readBytes(original)) == entry.sourceDigest
    }
    private fun cleanupEntry(entry: ChatMigrationEntry) {
        // Cleanup never interprets a changed legacy source as this imported request.
        if (sameOriginalSource(entry)) deleteVerified(AtomicFile(File(directory, entry.name)))
        if (entry.resolved) deleteVerified(adoptedFile(entry))
    }
    private fun finishMigrationCleanup() {
        var entries = migrationIndex()?.entries ?: return
        val retired = entries.filter { it.route?.let(::routeRetired) == true && !it.resolved }.map { it.name }.toSet()
        if (retired.isNotEmpty()) { resolveEntries(retired); entries = requireNotNull(migrationIndex()).entries }
        entries.filter { it.serverId != null }.forEach(::cleanupEntry)
    }
    private fun writeBytes(target: AtomicFile, bytes: ByteArray) {
        val stream = target.startWrite()
        try { stream.write(bytes); stream.fd.sync(); target.finishWrite(stream) }
        catch (error: Exception) { target.failWrite(stream); throw error }
        require(target.openRead().use { it.readBytes().contentEquals(bytes) })
    }
    private fun deleteVerified(target: AtomicFile) {
        target.delete()
        File(target.baseFile.path + ".new").delete()
        require(listOf(target.baseFile, File(target.baseFile.path + ".bak"), File(target.baseFile.path + ".new")).none(File::exists))
    }
    @Serializable private data class ChatMigrationIndex(val entries: List<ChatMigrationEntry>)
    @Serializable private data class ChatMigrationEntry(val name: String, val sourceDigest: String,
        val owner: DurableIntentOwner?, val requestId: String?, val recordDigest: String?,
        val serverId: String?, val route: SavedServerCustodyRoute?, val resolved: Boolean = false)

    private fun routeRetired(route: SavedServerCustodyRoute): Boolean {
        // The original owner is an independent second predicate after the ServerId/incarnation
        // selector, so one owner's retirement must not erase a sibling witness at that selector.
        return routeMarkerExists(route)
    }

    private fun routeMarkerExists(route: SavedServerCustodyRoute): Boolean {
        val marker = File(directory, routeMarkerName(route))
        return listOf(marker, File(marker.path + ".bak"), File(marker.path + ".new")).any(File::exists)
    }

    /** AtomicFile sidecars are one logical fence, not extra capacity entries. */
    private fun retiredRouteMarkerCount(): Int = (directory.listFiles().orEmpty())
        .asSequence()
        .map { it.name.removeSuffix(".bak").removeSuffix(".new") }
        .filter { RETIRED_ROUTE_MARKER.matches(it) }
        .distinct()
        .count()

    private fun routeMarkerName(route: SavedServerCustodyRoute) = "route-${route.routeHash}-${route.ownerHash}.retired"

    private fun routeOwnerMatches(route: SavedServerCustodyRoute, owner: DurableIntentOwner): Boolean =
        owner.origin == route.originalScopedCustodyOwner.origin && owner.valid()
    private fun valid(record: DurableIntentRecord): Boolean = runCatching {
        if (!record.owner.valid() || UUID.fromString(record.requestId).toString() != record.requestId.lowercase(java.util.Locale.ROOT) ||
            record.requestJson.toByteArray(Charsets.UTF_8).size !in 1..MAX_REQUEST_BYTES) return false
        val body = Json.parseToJsonElement(record.requestJson) as? JsonObject ?: return false
        if ((body["requestId"] as? JsonPrimitive)?.content != record.requestId) return false
        when (record.action) {
            "send", "abort" -> {
                require(setOf("requestId", "turnId", "askId", "text", "steer").containsAll(body.keys))
                val request = json.decodeFromString<DurableControlRequest>(record.requestJson)
                request.valid(record.action == "send")
            }
            "answer" -> {
                require(body.keys == setOf("requestId", "askId", "revision", "optionId"))
                json.decodeFromString<DurableAnswerRequest>(record.requestJson).valid()
            }
            else -> false
        }
    }.getOrDefault(false)
    companion object {
        private val publication = Any()
        private val LEGACY_NAME = Regex("[a-f0-9]{64}")
        private val RETIRED_ROUTE_MARKER = Regex("route-[a-f0-9]{64}-[a-f0-9]{64}\\.retired")
        private const val MAX_OWNERS = 256
        private const val MAX_RETIRED_ROUTES = 128
        private const val MAX_FILE_BYTES = 128 * 1024
        private const val MAX_REQUEST_BYTES = 96 * 1024
    }
}
