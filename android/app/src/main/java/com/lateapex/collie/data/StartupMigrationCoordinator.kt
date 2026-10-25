package com.lateapex.collie.data

import android.content.Context
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.ServerId
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable

/** Source envelope identity, not a serialized process-local Connection CAS witness. */
@Serializable
internal data class LegacyMigrationSourceProof(
    val envelopeDigest: String,
    val credentialDigest: String?,
    val incarnation: String?,
) {
    init {
        require(envelopeDigest.matches(SHA256))
        require(credentialDigest == null || credentialDigest.matches(SHA256))
        require(credentialDigest != null || incarnation == null)
        require(incarnation == null || UUID.fromString(incarnation).toString() == incarnation)
    }
    override fun toString() = "LegacyMigrationSourceProof(<redacted>)"
    companion object {
        internal fun of(raw: String?, snapshot: CommittedConnectionSnapshot) = LegacyMigrationSourceProof(
            migrationDigest("legacy-envelope-v1", if (raw == null) "absent" else "present", raw.orEmpty()),
            snapshot.connection?.let { credentialDigest(it, snapshot.incarnationId) }, snapshot.incarnationId,
        )
        internal fun credentialDigest(connection: Connection, incarnation: String?) = migrationDigest(
            "legacy-credential-v1", connection.origin.value, connection.label,
            if (connection.token == null) "absent" else "present", connection.token.orEmpty(), incarnation.orEmpty(),
        )
    }
}

internal data class LegacyMigrationCapture(val snapshot: CommittedConnectionSnapshot, val proof: LegacyMigrationSourceProof) {
    override fun toString() = "LegacyMigrationCapture(<redacted>)"
}
internal enum class LegacyMigrationCleanup { Cleared, AlreadyAbsent, SourceChanged }

/** Inert input for local transformations. It cannot admit a repository actor or restore a lane. */
internal class StartupMigrationSource(
    val migrationId: String,
    val importedServerId: ServerId?,
    val originalOwner: ScopedCustodyOwner?,
    val originalIncarnation: String?,
    val connection: Connection?,
    val sourceProof: LegacyMigrationSourceProof,
    val dashboardScopeHint: Scope,
) {
    val importedRoute: SavedServerCustodyRoute? get() = importedServerId?.let { id ->
        originalIncarnation?.let { incarnation -> originalOwner?.let { SavedServerCustodyRoute(id, incarnation, it) } }
    }
    override fun toString() = "StartupMigrationSource(<redacted>)"
}

@Serializable
internal data class StartupMigrationStepReceipt(
    val stepId: String,
    val mappedCount: Int,
    val quarantinedCount: Int,
    val sourceDigest: String,
    val targetDigest: String,
) {
    init {
        require(stepId.matches(Regex("[a-z][a-z0-9-]{0,63}")))
        require(mappedCount in 0..100_000 && quarantinedCount in 0..100_000)
        require(sourceDigest.matches(SHA256) && targetDigest.matches(SHA256))
    }
    override fun toString() = "StartupMigrationStepReceipt(stepId=$stepId, mappedCount=$mappedCount, quarantinedCount=$quarantinedCount)"
}

internal sealed interface StartupMigrationStepResult {
    data class Reconciled(val receipt: StartupMigrationStepReceipt) : StartupMigrationStepResult
    data object Unavailable : StartupMigrationStepResult
}
internal class StartupMigrationStep(val id: String, val reconcile: (StartupMigrationSource) -> StartupMigrationStepResult)

internal sealed interface StartupMigrationState {
    data object Dormant : StartupMigrationState
    data class Ready(val migrationId: String) : StartupMigrationState
    /** Finite local phase only; never expose private storage exception text to UI/diagnostics. */
    data class RecoveryRequired(val phase: String) : StartupMigrationState
}

@Serializable
private data class StartupMigrationJournal(
    val schema: Int = 1,
    val migrationId: String,
    val sourceProof: LegacyMigrationSourceProof,
    val importedServerId: String?,
    val owner: ScopedCustodyOwner?,
    val scopeHost: String?,
    val scopeSession: String?,
    val scopeViewAll: Boolean,
    val phase: String = PREPARED,
    val steps: List<StartupMigrationStepReceipt> = emptyList(),
    val navigationRevision: Long? = null,
)

/**
 * A sequence of verified local commits, not a cross-store transaction. All required steps must
 * supply durable exact mapping/quarantine evidence. No network, actor or runtime is created here.
 */
internal class StartupMigrationCoordinator(
    context: Context,
    private val legacy: EncryptedConnectionStore,
    private val registry: EncryptedServerRegistryStore,
    private val navigation: DashboardNavigationStore,
    private val scopeHint: () -> Scope,
    steps: List<StartupMigrationStep>,
    cipher: SecretCipher = AndroidKeystoreCipher("com.lateapex.collie.startup-migration.v1", "collie-startup-migration-v1".encodeToByteArray()),
) {
    private val journal = VerifiedEncryptedStateFile(context, "startup-migration-v1", cipher,
        StartupMigrationJournal.serializer(), ::validateJournal)
    private val stepsById = steps.associateBy { it.id }
    init { require(stepsById.size == steps.size && stepsById.keys.all { it in REQUIRED_STEP_IDS }) }
    @Volatile var state: StartupMigrationState = StartupMigrationState.RecoveryRequired("not-started")
        private set
    @Volatile internal var afterPhaseForTesting: (String) -> Unit = {}

    @Synchronized fun run(): StartupMigrationState {
        var phase = "journal"
        state = StartupMigrationState.RecoveryRequired(phase)
        try {
            var committed = journal.read() ?: prepare().also { journal.write(it); afterPhaseForTesting(PREPARED) }
            // Once COMPLETE, normal metadata/add/remove edits are legitimate. Never infer or
            // reconstruct the original import from the present record list on subsequent boots.
            if (committed.phase == COMPLETE) {
                registry.verifyStartupImport(committed.migrationId, committed.sourceProof, committed.importedServerId)
                check(navigation.capture().initializationId == committed.migrationId) { "Navigation initialization proof changed" }
                registry.activateStartupImport(committed.migrationId)
                return StartupMigrationState.Ready(committed.migrationId).also { state = it }
            }
            phase = "registry"
            val sourceCapture = if (!registry.hasStartupImport(committed.migrationId))
                legacy.captureForMigration(committed.sourceProof) else null
            registry.stageStartupImport(committed.migrationId, committed.sourceProof,
                committed.importedServerId?.let(ServerId::parse), sourceCapture)
            val source = source(committed)
            if (committed.phase == PREPARED) {
                committed = committed.copy(phase = REGISTRY)
                journal.write(committed); afterPhaseForTesting(REGISTRY)
            }
            // Reverify completed steps during interrupted activation too. A coordinator receipt
            // alone cannot prove a store whose successful commit acknowledgement was lost.
            for (id in REQUIRED_STEP_IDS) {
                phase = "dependent-$id"
                val step = stepsById[id] ?: error("Required startup reconciliation is not installed")
                val result = step.reconcile(source) as? StartupMigrationStepResult.Reconciled
                    ?: error("Dependent storage reconciliation requires recovery")
                check(result.receipt.stepId == id)
                val prior = committed.steps.firstOrNull { it.stepId == id }
                check(prior == null || prior == result.receipt) { "Dependent reconciliation proof changed" }
                if (prior == null) {
                    committed = committed.copy(steps = committed.steps + result.receipt)
                    journal.write(committed); afterPhaseForTesting(phase)
                }
            }
            phase = "navigation"
            val nav = navigation.initializeIfAbsent(source.migrationId, source.importedServerId, source.dashboardScopeHint)
            check(nav.initializationId == committed.migrationId)
            committed = committed.copy(phase = READY, navigationRevision = nav.revision)
            journal.write(committed); afterPhaseForTesting(READY)
            // READY is durable before any credential cleanup. A successor is never erased.
            phase = "legacy-cleanup"
            check(legacy.clearMigrationSource(committed.sourceProof) != LegacyMigrationCleanup.SourceChanged) {
                "Legacy source changed after startup staging"
            }
            afterPhaseForTesting("legacy-cleanup")
            committed = committed.copy(phase = COMPLETE)
            journal.write(committed); afterPhaseForTesting(COMPLETE)
            registry.activateStartupImport(committed.migrationId)
            return StartupMigrationState.Ready(committed.migrationId).also { state = it }
        } catch (_: Exception) {
            return StartupMigrationState.RecoveryRequired(phase).also { state = it }
        }
    }

    private fun prepare(): StartupMigrationJournal {
        val capture = legacy.captureForMigration()
        val connection = capture.snapshot.connection
        val hint = scopeHint()
        return StartupMigrationJournal(migrationId = UUID.randomUUID().toString(), sourceProof = capture.proof,
            importedServerId = connection?.let { ServerId.random().value },
            owner = connection?.let { migrationOriginalOwner(it, capture.snapshot.incarnationId) },
            scopeHost = hint.host, scopeSession = hint.session, scopeViewAll = hint.viewAll)
    }

    private fun source(journal: StartupMigrationJournal): StartupMigrationSource {
        val id = journal.importedServerId?.let(ServerId::parse)
        val connection = id?.let { registry.find(it)?.connection }
        check((id == null) == (connection == null)) { "Staged imported credential is missing" }
        if (connection != null) {
            check(LegacyMigrationSourceProof.credentialDigest(connection, journal.sourceProof.incarnation) == journal.sourceProof.credentialDigest)
            check(migrationOriginalOwner(connection, journal.sourceProof.incarnation) == journal.owner)
        }
        return StartupMigrationSource(journal.migrationId, id, journal.owner, journal.sourceProof.incarnation,
            connection, journal.sourceProof, Scope(journal.scopeHost, journal.scopeSession, journal.scopeViewAll))
    }

    companion object {
        internal val REQUIRED_STEP_IDS = linkedSetOf("retained-content", "legacy-drafts", "pane-pins", "queued-send",
            "durable-chat", "launch-intents", "layout-intents", "machine-rules", "agent-custody",
            "control-receipts", "plugin-receipts", "proxy-identity", "native-push", "presentation")
    }
}

private fun validateJournal(journal: StartupMigrationJournal) {
    require(journal.schema == 1 && UUID.fromString(journal.migrationId).toString() == journal.migrationId)
    require(journal.phase in setOf(PREPARED, REGISTRY, READY, COMPLETE))
    require(journal.steps.map { it.stepId }.distinct().size == journal.steps.size && journal.steps.all { it.stepId in StartupMigrationCoordinator.REQUIRED_STEP_IDS })
    require((journal.importedServerId == null) == (journal.sourceProof.credentialDigest == null))
    require((journal.owner == null) == (journal.importedServerId == null))
    journal.importedServerId?.let(ServerId::parse)
    require(listOfNotNull(journal.scopeHost, journal.scopeSession).all { it.length in 1..512 && it.none(Char::isISOControl) })
    require(!journal.scopeViewAll || journal.scopeSession == null)
    if (journal.phase in setOf(READY, COMPLETE)) require(journal.steps.map { it.stepId }.toSet() == StartupMigrationCoordinator.REQUIRED_STEP_IDS && journal.navigationRevision != null)
}

internal fun migrationDigest(vararg fields: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fields.forEach { field -> val bytes = field.encodeToByteArray(); digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes) }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
private fun migrationOriginalOwner(connection: Connection, incarnation: String?): ScopedCustodyOwner {
    // Byte-for-byte existing CollieRepository.credentialIdentity, including nullable incarnation.
    val sha = MessageDigest.getInstance("SHA-256")
    sha.update("collie.native.custody.v1\u0000".encodeToByteArray())
    (listOf(connection.origin.value, connection.token.orEmpty()) + listOfNotNull(incarnation)).forEach {
        val bytes = it.encodeToByteArray(); sha.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); sha.update(bytes)
    }
    return ScopedCustodyOwner(connection.origin.value, connection.origin.value,
        sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
}
private val SHA256 = Regex("[a-f0-9]{64}")
private const val PREPARED = "prepared"
private const val REGISTRY = "registry"
private const val READY = "ready"
private const val COMPLETE = "complete"
