package com.lateapex.collie.ui

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.test.platform.app.InstrumentationRegistry
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.savedServerCustodyRoute
import com.lateapex.collie.domain.CollieOrigin
import com.lateapex.collie.domain.ServerId
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/** Explicit host fixture paths; public test sources never embed a workstation account. */
internal object PhysicalFixturePaths {
    private class TestSession {
        var owner: Owner? = null
        var lane: SavedOwnerLane? = null
        val uiActors = java.util.IdentityHashMap<AppCompatActivity, ScopedReadContext>()
        val uiRepositories = java.util.IdentityHashMap<Any, com.lateapex.collie.data.CollieRepository>()
        fun close() { lane?.close(); lane = null }
    }
    private val activeSessions = java.util.concurrent.ConcurrentHashMap<CollieApplication, TestSession>()

    /** Lazily opens only when a test reaches a server-dependent assertion, then disposes its lane. */
    fun ownerRule(): TestRule = TestRule { base, description: Description -> object : Statement() {
        override fun evaluate() {
            val session = TestSession()
            check(activeSessions.isEmpty()) { "Physical owner test sessions cannot be nested" }
            val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<CollieApplication>()
            val args = InstrumentationRegistry.getArguments()
            val origin = suppliedFixtureOrigin()
            val serverId = args.getString("fixtureServerId")
            val incarnation = args.getString("fixtureCredentialIncarnation")
            if (!origin.isNullOrBlank() && description.methodName !in setOf("pairDisposableAppThroughNativeForm", "qrPairingImportOnlyPairsAfterExplicitOperatorAction")) {
                val explicitServerId = requireNotNull(serverId?.takeIf(String::isNotBlank)) {
                    "Explicit physical live opt-in requires fixtureServerId"
                }
                val explicitIncarnation = requireNotNull(incarnation?.takeIf(String::isNotBlank)) {
                    "Explicit physical live opt-in requires fixtureCredentialIncarnation"
                }
                session.owner = (if (description.methodName == "actualProcessRestartKeepsRetiredProfileAndRequiresNativePairingRepair")
                    captureRetiredOwner(app, origin) else captureOwner(app, origin)).also {
                    check(it.serverId.value == explicitServerId && it.credentialIncarnation == explicitIncarnation)
                }
            }
            check(activeSessions.putIfAbsent(app, session) == null) { "Physical owner test sessions cannot overlap" }
            try { base.evaluate() } finally {
                try { session.close() } finally { activeSessions.remove(app, session) }
            }
        }
    } }

    @Synchronized fun lane(app: CollieApplication): SavedOwnerLane {
        val session = requireNotNull(activeSessions[app]) {
            "A physical saved-owner access must run inside the physical owner rule"
        }
        val owner = session.owner
        if (owner == null) org.junit.Assume.assumeTrue(
            "Physical saved-owner acceptance requires the explicit live fixture opt-in",
            false,
        )
        return session.lane ?: SavedOwnerLane.open(app, requireNotNull(owner)).also { session.lane = it }
    }

    fun repository(app: CollieApplication) = lane(app).repository
    fun connectionStore(app: CollieApplication) = lane(app).connectionStore
    fun launchRoute(app: CollieApplication) = lane(app).savedRoute

    val home: String
        get() = requireNotNull(InstrumentationRegistry.getArguments().getString("liveFixtureHome")) {
            "Physical acceptance requires an explicit liveFixtureHome for the owned disposable fixture"
        }.also {
            require(it.matches(Regex("/home/[a-z_][a-z0-9_-]{0,31}"))) {
                "liveFixtureHome must name one bounded Linux user home, without traversal or shell syntax"
            }
        }

    val root: String get() = "$home/collie-completion-20261013"
    val datedRootPattern: Regex get() = Regex("${Regex.escape(home)}/collie-completion-[0-9]{8}")

    /** Captured before any async work. Values from dashboard selection are never authority. */
    data class Owner(val serverId: ServerId, val credentialIncarnation: String, val origin: String)

    private fun suppliedFixtureOrigin(): String? {
        val args = InstrumentationRegistry.getArguments()
        return args.getString("fixtureOrigin")
            ?: args.getString("liveOrigin")
            ?: args.getString("liveDurableOrigin")
            ?: args.getString("expectedOrigin")
    }

    fun ownerAddress(app: CollieApplication, serverIdInput: String, suppliedOrigin: String): Pair<ServerId, CollieOrigin> {
        val serverId = ServerId.parse(serverIdInput)
        val origin = app.container.originValidator.requireValid(suppliedOrigin)
        val row = requireNotNull(app.container.serverRegistry.find(serverId)) {
            "The exact physical fixture serverId is not saved"
        }
        require(row.serverId == serverId && row.normalizedBaseUrl == origin) {
            "The supplied origin must match the exact saved normalized origin, including its mount"
        }
        return serverId to origin
    }

    fun captureOwner(
        app: CollieApplication,
        suppliedOrigin: String? = suppliedFixtureOrigin(),
    ): Owner {
        val args = InstrumentationRegistry.getArguments()
        val originInput = requireNotNull(suppliedOrigin?.takeIf(String::isNotBlank)) {
            "Physical acceptance requires explicit fixtureOrigin or the test's existing explicit live origin argument"
        }
        val idInput = requireNotNull(args.getString("fixtureServerId")?.takeIf(String::isNotBlank)) {
            "Physical acceptance requires explicit fixtureServerId"
        }
        val incarnation = requireNotNull(args.getString("fixtureCredentialIncarnation")?.takeIf(String::isNotBlank)) {
            "Physical acceptance requires explicit fixtureCredentialIncarnation"
        }
        val owner = captureInput(app, originInput, idInput, incarnation)
        val record = requireNotNull(app.container.serverRegistry.find(owner.serverId)) {
            "The exact physical fixture serverId is no longer saved"
        }
        require(record.serverId == owner.serverId && record.credentialIncarnationId == owner.credentialIncarnation && record.activeConnection?.isPaired == true) {
            "The exact physical fixture credential incarnation is unavailable"
        }
        require(record.normalizedBaseUrl.value == owner.origin) {
            "fixtureOrigin must match the exact saved normalized origin, including its mount"
        }
        return owner
    }

    /** The restart phase must observe the original retired metadata, without opening a credential lane. */
    private fun captureRetiredOwner(app: CollieApplication, suppliedOrigin: String): Owner {
        val args = InstrumentationRegistry.getArguments()
        val id = requireNotNull(args.getString("fixtureServerId"))
        val incarnation = requireNotNull(args.getString("fixtureCredentialIncarnation")).also { require(it.isNotBlank()) }
        val (serverId, origin) = ownerAddress(app, id, suppliedOrigin)
        assertCredentialRetired(app, id, suppliedOrigin)
        return Owner(serverId, incarnation, origin.value)
    }

    /** Observe only an already-created ViewModel; a test assertion cannot create UI authority. */
    fun <T : androidx.lifecycle.ViewModel> existingViewModel(activity: AppCompatActivity, type: Class<T>): T {
        val key = "androidx.lifecycle.ViewModelProvider.DefaultKey:" + requireNotNull(type.canonicalName)
        return requireNotNull(type.cast(activity.viewModelStore.get(key))) {
            "The physical Activity has not retained its own ${type.simpleName}"
        }
    }

    /** The exact observed UI repository survives Activity disposal as the stale-actor oracle. */
    fun actorRepository(app: CollieApplication, actor: ScopedReadContext): com.lateapex.collie.data.CollieRepository {
        val session = requireNotNull(activeSessions[app])
        session.uiRepositories[actor.laneId]?.let { return it }
        val backend = session.lane?.repository
        check(backend != null && actor.laneId === backend.laneId) {
            "An unobserved UI actor cannot borrow the backend fixture lane"
        }
        return backend
    }

    fun assertOwnerCurrent(app: CollieApplication, owner: Owner) {
        val record = requireNotNull(app.container.serverRegistry.find(owner.serverId)) {
            "The exact physical fixture serverId is no longer saved"
        }
        require(record.serverId == owner.serverId && record.credentialIncarnationId == owner.credentialIncarnation &&
            record.activeConnection?.isPaired == true && record.normalizedBaseUrl.value == owner.origin) {
            "The exact captured physical owner/incarnation/origin is no longer current"
        }
    }

    private fun captureInput(app: CollieApplication, originInput: String, idInput: String, incarnation: String): Owner {
        require(incarnation.isNotBlank()) { "Physical acceptance requires an explicit saved credential incarnation" }
        return Owner(ServerId.parse(idInput), incarnation, app.container.originValidator.requireValid(originInput).value)
    }

    /** Freeze the exact saved custody route before any asynchronous work. */
    fun savedRoute(owner: Owner, actor: ScopedReadContext): com.lateapex.collie.data.SavedServerCustodyRoute {
        require(actor.committedServerId == owner.serverId &&
            actor.connectionIncarnation == owner.credentialIncarnation && actor.connection.origin.value == owner.origin) {
            "The saved custody route actor does not match the captured physical owner"
        }
        return requireNotNull(actor.savedServerCustodyRoute()) {
            "The exact captured actor has no saved-server custody route"
        }
    }

    /** Child routes carry only the captured saved ID, original incarnation and local target. */
    fun ownedIntent(base: Intent, owner: Owner, target: NavigationTarget): Intent =
        ServerNavigationEnvelope(owner.serverId, target, owner.credentialIncarnation).putOn(base)

    /** A completed Add flow must identify the exact registry row it committed. */
    fun assertPairingSaved(app: CollieApplication, result: ServerPairingActivityResult, suppliedOrigin: String): Owner {
        require(result.kind == ServerPairingActivity.RESULT_SAVED_SERVER && result.credentialIncarnation != null) {
            "Physical Add must return a saved-server result with its credential incarnation"
        }
        val expectedOrigin = app.container.originValidator.requireValid(suppliedOrigin)
        val row = requireNotNull(app.container.serverRegistry.find(result.serverId)) {
            "The returned physical Add serverId is not committed"
        }
        require(row.serverId == result.serverId && row.credentialIncarnationId == result.credentialIncarnation &&
            row.activeConnection?.isPaired == true && row.normalizedBaseUrl == expectedOrigin) {
            "The returned physical Add identity does not match the exact committed row and origin"
        }
        return Owner(result.serverId, result.credentialIncarnation, expectedOrigin.value)
    }

    /** Local credential disconnect retains the exact server metadata row and retires its authority. */
    fun assertCredentialRetired(app: CollieApplication, serverIdInput: String, suppliedOrigin: String) {
        val (serverId, origin) = ownerAddress(app, serverIdInput, suppliedOrigin)
        val row = requireNotNull(app.container.serverRegistry.find(serverId)) {
            "Local disconnect must retain the exact saved metadata row"
        }
        require(row.credentialIncarnationId == null && row.activeConnection == null && row.normalizedBaseUrl == origin) {
            "Local disconnect must retain metadata while removing credential authority"
        }
    }

    /** A backend-only lane for direct evidence; UI evidence must use [assertActivityOwner]. */
    class SavedOwnerLane private constructor(
        val app: CollieApplication,
        val owner: Owner,
        val record: ServerRegistryRecord,
        val lane: OwnedDestinationLane,
        val savedRoute: com.lateapex.collie.data.SavedServerCustodyRoute,
    ) : AutoCloseable {
        val repository get() = lane.repository
        val connectionStore get() = lane.connectionStore

        override fun close() {
            when (val result = app.container.serverRuntimeManager.dispose(lane)) {
                LaneCleanupResult.Complete -> Unit
                LaneCleanupResult.Pending -> error("The exact physical fixture lane disposal remains pending")
                is LaneCleanupResult.Failed -> error("The exact physical fixture lane disposal failed")
            }
        }

        companion object {
            fun open(app: CollieApplication, suppliedOrigin: String? = null): SavedOwnerLane {
                val owner = if (suppliedOrigin == null) captureOwner(app) else captureOwner(app, suppliedOrigin)
                return open(app, owner)
            }

            fun open(app: CollieApplication, owner: Owner): SavedOwnerLane {
                val record = requireNotNull(app.container.serverRegistry.find(owner.serverId))
                require(record.credentialIncarnationId == owner.credentialIncarnation &&
                    record.activeConnection?.origin?.value == owner.origin) {
                    "The physical fixture owner changed before lane creation"
                }
                val lane = requireNotNull(app.container.serverRuntimeManager.open(record)) {
                    "The exact physical fixture runtime is unavailable"
                }
                try {
                    val context = requireNotNull(lane.repository.readContext()) {
                        "The exact physical fixture lane has no current read context"
                    }
                    require(context.committedServerId == owner.serverId &&
                        context.connectionIncarnation == owner.credentialIncarnation &&
                        context.connection.origin.value == owner.origin) {
                        "The physical fixture lane resolved a different saved owner"
                    }
                } catch (failure: Throwable) {
                    val cleanup = app.container.serverRuntimeManager.dispose(lane)
                    if (cleanup !is LaneCleanupResult.Complete) failure.addSuppressed(
                        IllegalStateException("Exact physical lane cleanup was $cleanup"))
                    throw failure
                }
                val actor = requireNotNull(lane.repository.readContext())
                val route = savedRoute(owner, actor)
                return SavedOwnerLane(app, owner, record, lane, route)
            }
        }
    }

    /** Verify the real Activity's retained destination and lane against the captured fixture. */
    fun assertActivityOwner(
        activity: AppCompatActivity,
        owner: Owner,
        expectedTarget: NavigationTarget,
        acceptedActor: ScopedReadContext?,
        expectedActorScope: com.lateapex.collie.domain.Scope = expectedTarget.scope,
    ) {
        val destination = existingActivityDestination(activity)
        check(destination.serverId == owner.serverId && destination.credentialIncarnation == owner.credentialIncarnation) {
            "The physical Activity is not attached to the captured saved owner"
        }
        check(destination.target == expectedTarget) { "The physical Activity retained a different navigation target" }
        if (acceptedActor != null) {
            check(acceptedActor.laneId === destination.repository.laneId &&
                acceptedActor.committedServerId == owner.serverId &&
                acceptedActor.connectionIncarnation == owner.credentialIncarnation &&
                acceptedActor.requestScope == expectedActorScope &&
                acceptedActor.key.subjectIdentity == (expectedTarget.subjectId ?: expectedTarget.workspaceId) &&
                acceptedActor.connection.origin.value == owner.origin &&
                destination.repository.isCurrent(acceptedActor)) {
                "The physical Activity ViewModel actor does not match its exact owner, target, and lane"
            }
            val session = requireNotNull(activeSessions[activity.application as CollieApplication])
            synchronized(session.uiRepositories) {
                session.uiRepositories[acceptedActor.laneId] = destination.repository
                if (!session.uiActors.containsKey(activity)) session.uiActors[activity] = acceptedActor
            }
        }
    }

    /** Validate an Activity-accepted actor against that Activity's own retained runtime lane. */
    fun isCurrentActivityActor(activity: AppCompatActivity, actor: ScopedReadContext): Boolean {
        val destination = existingActivityDestination(activity)
        val target = requireNotNull(destination.target)
        val app = activity.application as CollieApplication
        val session = requireNotNull(activeSessions[app])
        val owner = requireNotNull(session.owner)
        val scope = if (activity is DashboardActivity) existingViewModel(activity, MainViewModel::class.java).currentScope else target.scope
        check(destination.serverId == owner.serverId && destination.credentialIncarnation == owner.credentialIncarnation &&
            actor.committedServerId == owner.serverId && actor.connectionIncarnation == owner.credentialIncarnation &&
            actor.connection.origin.value == owner.origin && actor.requestScope == scope &&
            actor.key.subjectIdentity == (target.subjectId ?: target.workspaceId) &&
            actor.laneId === destination.repository.laneId) {
            "The admitted UI actor must match its original saved owner, scope, target, and Activity lane"
        }
        if (!destination.repository.isCurrent(actor)) return false
        synchronized(session.uiRepositories) {
            if (!session.uiActors.containsKey(activity)) session.uiActors[activity] = actor
            val previous = session.uiRepositories.put(actor.laneId, destination.repository)
            check(previous == null || previous === destination.repository)
        }
        return destination.repository.isCurrent(actor)
    }

    /** Return the actual admitted UI actor captured before the first action on this Activity. */
    fun originalActivityActor(activity: AppCompatActivity): ScopedReadContext =
        requireNotNull(activeSessions[activity.application as CollieApplication]?.uiActors?.get(activity)) {
            "The physical test did not capture the original Activity actor before the gesture"
        }

    fun existingActivityDestination(activity: AppCompatActivity): ActivityServerDestination {
        val key = "androidx.lifecycle.ViewModelProvider.DefaultKey:" +
            requireNotNull(ActivityServerDestination::class.java.canonicalName)
        return requireNotNull(ActivityServerDestination::class.java.cast(activity.viewModelStore.get(key))) {
            "The physical Activity has not retained its own server destination"
        }
    }

    /** Observe the already retained UI lane transport; never create or resolve a substitute. */
    fun existingActivityHttpClient(activity: AppCompatActivity): okhttp3.OkHttpClient {
        val destination = existingActivityDestination(activity)
        val field = ActivityServerDestination::class.java.getDeclaredField("resolved").apply { isAccessible = true }
        val resolved = requireNotNull(field.get(destination) as? ServerDestinationResolution.Resolved)
        check(resolved.lane.repository === destination.repository)
        return existingLaneHttpClient(resolved.lane)
    }

    /** OwnedDestinationLane deliberately exposes no transport. Observe the actual sender already
     * installed on its repository by ServerRuntimeFactory, without opening a lane or client. */
    fun existingLaneHttpClient(lane: OwnedDestinationLane): okhttp3.OkHttpClient {
        val apiField = com.lateapex.collie.data.CollieRepository::class.java.getDeclaredField("api").apply { isAccessible = true }
        val api = com.lateapex.collie.network.CollieApiClient::class.java.cast(apiField.get(lane.repository))
        val clientField = com.lateapex.collie.network.CollieApiClient::class.java.getDeclaredField("client").apply { isAccessible = true }
        return requireNotNull(clientField.get(requireNotNull(api)) as? okhttp3.OkHttpClient) {
            "The original observed lane has no actual HTTP sender"
        }
    }

    /** Read, never mutate, an Activity's existing private accepted actor for an owner assertion. */
    fun existingAcceptedActor(activity: AppCompatActivity, fieldName: String): ScopedReadContext? {
        require(fieldName in setOf("standbyActor", "contextKey", "expectedContext", "renderedActor", "renderedContext", "context", "operatorFontActor", "currentActor", "originalActor", "custodyActor")) {
            "Only a source-audited existing accepted-actor field may be inspected"
        }
        val field = activity.javaClass.getDeclaredField(fieldName)
        field.isAccessible = true
        return field.get(activity) as? ScopedReadContext
    }

    /** Read the existing per-server Settings controls' actor without invoking or mutating them. */
    fun existingSettingsAcceptedActor(activity: SettingsActivity): ScopedReadContext? {
        val controlsField = activity.javaClass.getDeclaredField("serverControls").apply { isAccessible = true }
        val controls = controlsField.get(activity) ?: return null
        val actorField = controls.javaClass.getDeclaredField("presentationActor").apply { isAccessible = true }
        return actorField.get(controls) as? ScopedReadContext
    }

    fun assertPaneActivityOwner(activity: PaneActivity, owner: Owner, target: NavigationTarget) {
        val actor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, PaneViewModel::class.java).state.value.paneReadContext) {
            "The actual Pane Activity has not admitted its read actor"
        }
        assertActivityOwner(activity, owner, target, actor)
    }

    fun assertDashboardActivityOwner(
        activity: DashboardActivity,
        owner: Owner,
        target: NavigationTarget,
        actorScope: com.lateapex.collie.domain.Scope = target.scope,
    ) {
        val actor = requireNotNull(PhysicalFixturePaths.existingViewModel(activity, MainViewModel::class.java).state.value.originalReadContext) {
            "The actual Dashboard Activity has not admitted its read actor"
        }
        assertActivityOwner(activity, owner, target, actor, actorScope)
    }

    fun assertDurableActivityOwner(activity: DurableChatActivity, owner: Owner, target: NavigationTarget) {
        val actor = requireNotNull(existingAcceptedActor(activity, "originalActor")) {
            "The actual Durable Chat Activity has not admitted its original actor"
        }
        assertActivityOwner(activity, owner, target, actor)
    }
}
