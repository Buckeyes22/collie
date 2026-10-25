package com.lateapex.collie.ui

import android.app.Activity
import android.os.Bundle
import com.lateapex.collie.AppContainer
import com.lateapex.collie.ServerRuntimeLane
import com.lateapex.collie.ServerRuntimeLaneKind
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.CollieApi
import java.util.concurrent.CountDownLatch
import java.util.WeakHashMap
import java.util.UUID

/**
 * Explicit ownership for a single UI fixture. The connection is an input supplied by a test;
 * selection and mutable process-wide compatibility state are never consulted.
 */
internal class SavedFixtureOwner private constructor(
    private val container: AppContainer,
    val serverId: ServerId,
    val credentialIncarnation: String,
    val connection: Connection,
    @Volatile var credentialRevision: Long,
) {
    val record: ServerRegistryRecord get() = checkCurrent()

    init { require(connection.isPaired) { "A saved UI fixture owner needs a paired fixture connection" } }

    fun envelope(target: NavigationTarget): ServerNavigationEnvelope {
        checkCurrent()
        return ServerNavigationEnvelope(serverId, target, credentialIncarnation)
    }

    fun checkCurrent(): ServerRegistryRecord {
        val current = requireNotNull(container.serverRegistry.find(serverId))
        check(current.serverId == serverId && current.credentialIncarnationId == credentialIncarnation &&
            current.activeConnection === connection) {
            "The saved fixture owner was retired or replaced"
        }
        return current
    }

    /** Exact captured owner and incarnation only; callers cannot pass a successor by URL. */
    fun replaceCredential(replacement: Connection): com.lateapex.collie.data.SavedCredentialReplacementResult {
        val current = checkCurrent()
        val witness = com.lateapex.collie.data.ServerConnectionWitness(
            serverId, current.credentialRevision, credentialIncarnation, connection,
        )
        return container.serverRemovalCoordinator.replaceCredential(witness, replacement)
    }

    /**
     * Continue only from the real pairing-demotion row for this exact captured owner. The old
     * owner remains retired; a successful replacement is captured separately as a new owner.
     */
    fun replaceCredentialAfterPairingDemotion(
        replacement: Connection,
    ): com.lateapex.collie.data.SavedCredentialReplacementResult {
        require(replacement.isPaired && replacement.origin == connection.origin)
        val inert = requireNotNull(container.serverRegistry.find(serverId))
        check(inert.serverId == serverId &&
            inert.credentialRevision == credentialRevision + 1 &&
            inert.credentialIncarnationId == null && inert.activeConnection == null &&
            inert.normalizedBaseUrl == connection.origin) {
            "Only the exact inert metadata row produced by this owner's pairing demotion may continue"
        }
        val witness = com.lateapex.collie.data.ServerConnectionWitness(
            serverId, inert.credentialRevision, credentialIncarnationId = null, connection = null,
        )
        return container.serverRemovalCoordinator.replaceCredential(witness, replacement)
    }

    /** Exact captured owner and incarnation only. A re-added server receives a new ID. */
    fun remove(): com.lateapex.collie.data.SavedServerRemovalResult {
        val current = checkCurrent()
        return container.serverRemovalCoordinator.remove(current)
    }

    internal companion object {
        fun prepare(container: AppContainer, connection: Connection): SavedFixtureOwner {
            check(container.serverOwnedEntryPointsEnabled) { "Fixture server startup must be Ready" }
            require(connection.isPaired) { "A saved UI fixture owner needs a paired fixture connection" }
            return SavedFixtureOwner(container, ServerId.random(), UUID.randomUUID().toString(), connection, 0L)
        }

        fun commit(owner: SavedFixtureOwner) {
            val saved = SavedServer(owner.serverId, owner.connection.label.take(80).ifBlank { "Fixture server" }, owner.connection)
            val result = owner.container.serverRegistry.insert(saved, owner.credentialIncarnation)
            val capture = (result as? RegistryMutationResult.Committed)?.capture
                ?: error("Could not commit a distinct saved fixture owner")
            val record = requireNotNull(capture.find(owner.serverId))
            check(record.activeConnection === owner.connection &&
                record.credentialIncarnationId == owner.credentialIncarnation)
            owner.credentialRevision = record.credentialRevision
        }

        fun committed(container: AppContainer, record: ServerRegistryRecord): SavedFixtureOwner =
            SavedFixtureOwner(
                container,
                record.serverId,
                requireNotNull(record.credentialIncarnationId),
                requireNotNull(record.activeConnection),
                record.credentialRevision,
            )
    }
}

/** State belongs to a fixture owner explicitly captured by a test. */
internal object LegacyFixtureDependencies {
    private data class Entry(
        val owner: SavedFixtureOwner,
        @Volatile var api: CollieApi?,
        val lanes: MutableMap<ServerRuntimeLaneKind, ServerRuntimeLane> = mutableMapOf(),
        val committed: CountDownLatch = CountDownLatch(1),
        @Volatile var commitFailure: Throwable? = null,
    )

    private class State {
        val entries = mutableListOf<Entry>()
        var armedOwner: SavedFixtureOwner? = null
        var renderConnection: Connection? = null
        var renderApi: CollieApi? = null
        var factory: Any? = null
        var priorPublicationHook: Any? = null
        var installedHook: Any? = null
    }

    private val states = WeakHashMap<AppContainer, State>()
    private fun state(container: AppContainer) = synchronized(states) { states.getOrPut(container, ::State) }

    fun captureOwner(container: AppContainer, connection: Connection, api: CollieApi? = null): SavedFixtureOwner {
        val state = state(container)
        val (entry, needsCommit) = synchronized(state) {
            val current = state.entries.firstOrNull { it.owner.connection === connection }
            if (current != null) {
                check(current.api === api || api == null || current.api == null) {
                    "A captured fixture owner cannot switch its response provider"
                }
                if (current.api == null) current.api = api
                current to false
            } else {
                val owner = SavedFixtureOwner.prepare(container, connection)
                val entry = Entry(owner, api)
                state.entries += entry
                entry to true
            }
        }
        if (needsCommit) {
            try {
                // Commit outside the State monitor: registry observers can publish a lane
                // synchronously during insert and the hook must read this pre-registered owner.
                SavedFixtureOwner.commit(entry.owner)
            } catch (failure: Throwable) {
                entry.commitFailure = failure
                synchronized(state) { state.entries.remove(entry) }
                throw failure
            } finally {
                entry.committed.countDown()
            }
        } else {
            entry.committed.await()
            entry.commitFailure?.let { throw IllegalStateException("Saved fixture owner commit failed", it) }
        }
        entry.owner.checkCurrent()
        return entry.owner
    }

    fun configureRenderFixture(container: AppContainer, connection: Connection, api: CollieApi) {
        val state = state(container)
        synchronized(state) {
            check(state.armedOwner == null) { "The saved UI fixture owner has already been captured" }
            state.renderConnection = connection
            state.renderApi = api
        }
    }

    fun ownerFor(container: AppContainer, connection: Connection): SavedFixtureOwner? {
        val state = synchronized(states) { states[container] } ?: return null
        return synchronized(state) { state.entries.firstOrNull { it.owner.connection === connection }?.owner }
    }

    fun currentOwner(container: AppContainer): SavedFixtureOwner? {
        val state = synchronized(states) { states[container] } ?: return null
        return synchronized(state) { state.armedOwner }
    }

    /** Explicitly choose the owner for the next raw test Activity intent. */
    fun armActivityOwner(container: AppContainer, owner: SavedFixtureOwner) {
        entry(container, owner)
        val state = state(container)
        synchronized(state) {
            check(state.armedOwner == null || state.armedOwner === owner) {
                "A fixture Activity cannot retarget to a different saved owner"
            }
            state.armedOwner = owner
        }
    }

    fun installResponseProvider(container: AppContainer, owner: SavedFixtureOwner, api: CollieApi) {
        val state = state(container)
        synchronized(state) {
            val captured = state.entries.firstOrNull { it.owner === owner }
                ?: error("The exact saved fixture owner is not registered")
            check(captured.api == null || captured.api === api) { "A captured fixture owner cannot switch response providers" }
            captured.api = api
        }
        armActivityOwner(container, owner)
    }

    /**
     * Capture only the successor named by a successful original-owner CAS result. The live
     * registry is checked against that committed value for freshness; it never selects an owner.
     */
    fun captureCommittedSuccessor(
        container: AppContainer,
        original: SavedFixtureOwner,
        result: com.lateapex.collie.data.SavedCredentialReplacementResult,
        replacement: Connection,
        api: CollieApi? = null,
    ): SavedFixtureOwner {
        val committed = result.mutation as? RegistryMutationResult.Committed
            ?: error("A fixture successor requires a committed credential replacement")
        val record = requireNotNull(committed.capture.find(original.serverId))
        val incarnation = requireNotNull(record.credentialIncarnationId)
        check(record.serverId == original.serverId && record.credentialRevision > original.credentialRevision &&
            incarnation != original.credentialIncarnation && record.activeConnection === replacement &&
            replacement.origin == original.connection.origin) {
            "Credential replacement result did not identify the exact same-owner successor"
        }
        val current = requireNotNull(container.serverRegistry.find(original.serverId))
        check(current.serverId == record.serverId && current.credentialRevision == record.credentialRevision &&
            current.credentialIncarnationId == incarnation && current.activeConnection === replacement) {
            "Committed fixture successor was already retired or replaced"
        }
        val owner = SavedFixtureOwner.committed(container, record)
        val state = state(container)
        synchronized(state) {
            check(state.entries.none { it.owner.serverId == owner.serverId &&
                it.owner.credentialIncarnation == owner.credentialIncarnation }) {
                "This exact committed fixture successor was already captured"
            }
            state.entries += Entry(owner, api).also { it.committed.countDown() }
        }
        return owner
    }

    fun repository(container: AppContainer, owner: SavedFixtureOwner): com.lateapex.collie.data.CollieRepository? =
        lane(container, owner, ServerRuntimeLaneKind.DESTINATION)?.repository

    /** Repository owned by this exact, already-created Activity destination. */
    fun activityBoundRepository(
        container: AppContainer,
        owner: SavedFixtureOwner,
        activity: androidx.appcompat.app.AppCompatActivity,
    ): com.lateapex.collie.data.CollieRepository {
        val destination = ActivityServerDestination.retain(activity, container)
        check(destination.serverId == owner.serverId &&
            destination.credentialIncarnation == owner.credentialIncarnation) {
            "The Activity did not retain the exact saved fixture owner"
        }
        return destination.repository
    }

    /** Exact production destination lane for a previously captured immutable fixture owner. */
    fun capturedDestinationLane(container: AppContainer, owner: SavedFixtureOwner): ServerRuntimeLane =
        requireNotNull(lane(container, owner, ServerRuntimeLaneKind.DESTINATION)) {
            "The exact saved fixture owner has no published destination runtime lane"
        }

    /** The genuine saved-owner registry projection used by production for this destination. */
    fun connectionStore(container: AppContainer, owner: SavedFixtureOwner):
        com.lateapex.collie.data.RegistryServerConnectionStore =
        capturedDestinationLane(container, owner).connectionStore

    fun imageLoader(container: AppContainer, owner: SavedFixtureOwner): com.lateapex.collie.data.ScopedImageLoader? =
        lane(container, owner, ServerRuntimeLaneKind.DESTINATION)?.imageLoader

    fun proxyCoordinator(container: AppContainer, owner: SavedFixtureOwner): com.lateapex.collie.auth.ProxySignInCoordinator? =
        lane(container, owner, ServerRuntimeLaneKind.DESTINATION)?.proxyCoordinator

    fun arm(container: AppContainer) {
        val state = state(container)
        synchronized(state) {
            if (state.installedHook != null) return
            val factory = runtimeFactoryForFixture(container)
            val hookField = factory.javaClass.getDeclaredField("beforeLanePublicationForTesting").apply { isAccessible = true }
            val prior = hookField.get(factory) as (ServerRuntimeLane) -> Unit
            val installed: (ServerRuntimeLane) -> Unit = { lane ->
                prior(lane)
                val entry = synchronized(state) { state.entries.firstOrNull { it.owner.serverId == lane.owner.serverId &&
                    it.owner.credentialIncarnation == lane.owner.credentialIncarnation } }
                if (entry != null) {
                    entry.owner.checkCurrent()
                    entry.api?.let { replaceLaneApi(lane, it) }
                    synchronized(state) { entry.lanes[lane.kind] = lane }
                }
            }
            state.factory = factory
            state.priorPublicationHook = prior
            state.installedHook = installed
            hookField.set(factory, installed)
        }
    }

    /** First-create only. Explicit navigation is immutable and always takes precedence. */
    fun onActivityPreCreated(container: AppContainer, activity: Activity, savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        val intent = activity.intent ?: return
        if (intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)) return
        val target = rawTarget(activity) ?: return
        val state = synchronized(states) { states[container] } ?: return
        val (armedOwner, renderConnection, renderApi) = synchronized(state) {
            Triple(state.armedOwner, state.renderConnection, state.renderApi)
        }
        val owner = armedOwner ?: run {
            val connection = renderConnection ?: return
            val api = renderApi ?: return
            captureOwner(container, connection, api).also { installResponseProvider(container, it, api) }
        }
        entry(container, owner)
        owner.checkCurrent()
        owner.envelope(target).putOn(intent)
    }

    fun envelope(container: AppContainer, owner: SavedFixtureOwner, target: NavigationTarget): ServerNavigationEnvelope {
        check(entry(container, owner).owner === owner)
        return owner.envelope(target)
    }

    fun close(container: AppContainer) {
        val state = synchronized(states) { states[container] } ?: return
        var retiringOwners: List<SavedFixtureOwner> = emptyList()
        synchronized(state) {
            retiringOwners = state.entries.map { it.owner }
            state.armedOwner = null
            state.renderConnection = null
            state.renderApi = null
            val factory = state.factory ?: return@synchronized
            val hookField = factory.javaClass.getDeclaredField("beforeLanePublicationForTesting").apply { isAccessible = true }
            if (hookField.get(factory) === state.installedHook) hookField.set(factory, state.priorPublicationHook)
            state.factory = null
            state.priorPublicationHook = null
            state.installedHook = null
        }
        // Test fixtures own exactly the record they inserted. Retire that exact current record
        // after restoring the production publication hook; a test-retired/replaced owner is left
        // alone because checkCurrent refuses its successor.
        retiringOwners.forEach { owner -> runCatching { owner.remove() } }
    }

    private fun entry(container: AppContainer, owner: SavedFixtureOwner): Entry = synchronized(states) {
        states[container]
    }?.let { state -> synchronized(state) { state.entries.firstOrNull { it.owner === owner } } }
        ?: error("The exact saved fixture owner is not registered")

    private fun lane(container: AppContainer, owner: SavedFixtureOwner, kind: ServerRuntimeLaneKind): ServerRuntimeLane? {
        val state = synchronized(states) { states[container] } ?: return null
        return synchronized(state) {
            state.entries.firstOrNull { it.owner === owner }?.lanes?.get(kind)
                ?: error("The exact saved fixture owner has no published runtime lane")
        }
    }

    private fun replaceLaneApi(lane: ServerRuntimeLane, api: CollieApi) {
        // This is a UI/unit response adapter only. It leaves the real repository, owner projection,
        // transport, connection, actor, image loader and proxy coordinator intact; wire evidence
        // must use controlled HTTP and never install this adapter.
        val field = lane.repository.javaClass.getDeclaredField("api").apply { isAccessible = true }
        field.set(lane.repository, api)
    }

    private fun rawTarget(activity: Activity): NavigationTarget? {
        val intent = activity.intent ?: return null
        val host = intent.getStringExtra("host")?.takeIf(String::isNotBlank)
            ?: intent.getStringExtra("organization_host")?.takeIf(String::isNotBlank)
            ?: intent.getStringExtra("layout.host")?.takeIf(String::isNotBlank)
        val session = intent.getStringExtra("session")?.takeIf(String::isNotBlank)
            ?: intent.getStringExtra("organization_session")?.takeIf(String::isNotBlank)
            ?: intent.getStringExtra("layout.session")?.takeIf(String::isNotBlank)
        val scope = com.lateapex.collie.domain.Scope(host, session,
            intent.getBooleanExtra("organization_view_all", false))
        fun first(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
            intent.getStringExtra(key)?.trim()?.takeIf(String::isNotEmpty)
        }
        return when (activity.javaClass.simpleName) {
            "DashboardActivity" -> NavigationTarget(NavigationTargetKind.SERVER_HOME)
            "PaneActivity", "CacheWatchActivity" -> first("pane_id")?.let {
                NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = it)
            }
            "PaneProcessesActivity" -> first("pane_id")?.let { NavigationTarget(NavigationTargetKind.PANE_PROCESSES, scope, subjectId = it) }
            "SpaceActivity" -> first("workspace_id")?.let { NavigationTarget(NavigationTargetKind.WORKSPACE, scope, workspaceId = it) }
            "TabTransferActivity" -> first("tab-transfer-tab")?.let { NavigationTarget(
                NavigationTargetKind.TAB, scope, workspaceId = first("tab-transfer-workspace"), tabId = it,
            ) }
            "HistoryActivity" -> first("pane_id")?.let { NavigationTarget(NavigationTargetKind.HISTORY, scope, subjectId = it) }
            "FilesActivity" -> {
                val pane = first("files_target_id", "pane_id")
                val workspace = first("files_target_id", "workspace_id")
                when (first("files_target_kind")) {
                    "pane" -> pane?.let { NavigationTarget(NavigationTargetKind.FILES, scope, subjectId = it) }
                    "workspace" -> workspace?.let { NavigationTarget(NavigationTargetKind.FILES, scope, workspaceId = it) }
                    else -> null
                }
            }
            "ChangesActivity" -> {
                val pane = first("pane_id")
                val workspace = first("workspace_id")
                when {
                    pane != null -> NavigationTarget(NavigationTargetKind.CHANGES, scope, subjectId = pane)
                    workspace != null -> NavigationTarget(NavigationTargetKind.CHANGES, scope, workspaceId = workspace)
                    else -> null
                }
            }
            "LayoutActivity" -> first("layout.pane")?.let { NavigationTarget(NavigationTargetKind.LAYOUT, scope, subjectId = it) }
            "AgentMetadataActivity" -> first("workspace_id")?.let { NavigationTarget(NavigationTargetKind.WORKSPACE_METADATA, scope, workspaceId = it) }
            "AgentIdentityActivity", "AgentViewActivity", "AgentControlActivity", "WaitsActivity" ->
                first("agent_id", "pane_id")?.let { NavigationTarget(NavigationTargetKind.AGENT, scope, subjectId = it) }
            "AgentCatalogActivity" -> NavigationTarget(NavigationTargetKind.CATALOG, scope)
            "PluginsActivity" -> NavigationTarget(NavigationTargetKind.PLUGINS, scope)
            "PluginDetailsActivity" -> first("plugin_id")?.let { NavigationTarget(NavigationTargetKind.PLUGIN, scope, resourceId = it) }
            "PluginConfigActivity" -> first("plugin_id")?.let { NavigationTarget(NavigationTargetKind.PLUGIN_CONFIG, scope, resourceId = it) }
            "MachinesActivity" -> NavigationTarget(NavigationTargetKind.MACHINES, scope)
            "IntegrationsActivity" -> NavigationTarget(NavigationTargetKind.INTEGRATIONS, scope)
            "NewActivity", "LaunchRecipeActivity" -> NavigationTarget(NavigationTargetKind.NEW_LAUNCH, scope)
            "OrganizeSpacesActivity" -> NavigationTarget(NavigationTargetKind.ORGANIZE, scope)
            else -> null
        }
    }
}

/** Uses the same lazily constructed factory as production resolver, without replacing it. */
internal fun runtimeFactoryForFixture(container: AppContainer): Any {
    check(container.serverOwnedEntryPointsEnabled)
    val delegate = AppContainer::class.java.getDeclaredField("runtimeFactory\$delegate").apply { isAccessible = true }
        .get(container) as Lazy<*>
    return requireNotNull(delegate.value)
}
