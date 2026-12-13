package com.lateapex.collie.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.test.platform.app.InstrumentationRegistry
import com.lateapex.collie.AppContainer
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.RegistryMutationResult
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.data.ServerRegistryRecord
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.domain.SavedServer
import com.lateapex.collie.domain.ServerId
import com.lateapex.collie.network.CollieApi
import java.util.UUID

/** Fail-closed boundary for instrumentation mutations: require this disposable target UID/run. */
internal object NativeInstrumentationGuard {
    private const val FIXTURE_PACKAGE_PREFIX = "com.lateapex.collie.completiontest.fixture."
    private const val RUN_ID_ARGUMENT = "collieFixtureRunId"
    private const val FIXTURE_MODE_ARGUMENT = "collieFixtureMode"
    private const val ORIGIN_ARGUMENT = "fixtureOrigin"
    private const val OWNED_HTTPS_MODE = "owned-https"
    private val runIdPattern = Regex("[a-z][a-z0-9_]{0,39}")

    fun requireOwnedHttpsFixture(expectedApplication: CollieApplication? = null) {
        val args = InstrumentationRegistry.getArguments()
        val targetPackage = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        check(expectedApplication == null || expectedApplication.packageName == targetPackage) {
            "Native instrumentation fixture Application must use the isolated target package"
        }
        check(targetPackage.startsWith(FIXTURE_PACKAGE_PREFIX)) {
            "Native instrumentation fixtures require a disposable completion fixture target package"
        }
        val packageRunId = targetPackage.removePrefix(FIXTURE_PACKAGE_PREFIX)
        val argumentRunId = args.getString(RUN_ID_ARGUMENT)
        check(runIdPattern.matches(packageRunId) && argumentRunId == packageRunId) {
            "Native instrumentation fixture target package and run ID must match"
        }
        check(args.getString(FIXTURE_MODE_ARGUMENT) == OWNED_HTTPS_MODE) {
            "Native instrumentation fixture requires the owned-https fixture mode"
        }
        val origin = args.getString(ORIGIN_ARGUMENT)
            ?: error("Native instrumentation fixture requires an explicit HTTPS fixture origin")
        val validated = com.lateapex.collie.network.OriginValidator().requireValid(origin)
        check(validated.value.startsWith("https://")) {
            "Native instrumentation fixtures require an HTTPS origin"
        }
    }
}

// Local fixture removal does not revoke a bridge device. Labels must also be unique on reruns.
internal fun fixtureDeviceLabel(prefix: String) = "$prefix ${UUID.randomUUID().toString().take(12)}"

/** Bounded wait for the real pairing Activity to publish its saved/result UI state. */
internal fun awaitNativePairingDone() {
    val deadline = android.os.SystemClock.uptimeMillis() + 20_000L
    var lastFailure: Throwable? = null
    while (android.os.SystemClock.uptimeMillis() < deadline) {
        try {
            androidx.test.espresso.Espresso.onView(
                androidx.test.espresso.matcher.ViewMatchers.withTagValue(org.hamcrest.Matchers.equalTo("cancel")),
            ).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                androidx.test.espresso.matcher.ViewMatchers.withText(com.lateapex.collie.R.string.server_pairing_done),
            ))
            return
        } catch (failure: androidx.test.espresso.NoMatchingViewException) {
            lastFailure = failure
        } catch (failure: AssertionError) {
            lastFailure = failure
        }
        android.os.SystemClock.sleep(50L)
    }
    throw AssertionError("Actual pairing Activity did not reach its saved Done state within 20 seconds", lastFailure)
}

/** A disposable instrumentation fixture committed through the real Ready registry. */
internal class NativeSavedOwnerFixture private constructor(
    private val app: CollieApplication,
    val connection: Connection,
    val serverId: ServerId,
    val credentialIncarnation: String,
    private val originalRecord: ServerRegistryRecord,
) : AutoCloseable {
    val container: AppContainer get() = app.container

    fun record() = requireNotNull(container.serverRegistry.find(serverId)).also { current ->
        check(current.serverId == serverId && current.credentialIncarnationId == credentialIncarnation &&
            current.activeConnection === connection) { "The captured instrumentation owner was retired or replaced" }
    }

    fun envelope(target: NavigationTarget) = ServerNavigationEnvelope(serverId, target, credentialIncarnation)

    fun repositoryFor(activity: AppCompatActivity): com.lateapex.collie.data.CollieRepository {
        record()
        val destination = ActivityServerDestination.retain(activity, container)
        check(destination.serverId == serverId && destination.credentialIncarnation == credentialIncarnation) {
            "The Activity did not retain this exact saved-server owner"
        }
        check(destination.hasLane) { "The Activity did not retain a live destination lane" }
        return destination.repository
    }

    /** Exact removal for a test that holds a stale Activity/task callback. */
    fun removeOriginalForTest(): SavedServerRemovalResult = container.serverRemovalCoordinator.remove(record())

    /** Remove only this test owner's exact post-disconnect metadata row, never a same-ID successor. */
    fun cleanupDemotedOriginalForTest(): SavedServerRemovalResult {
        val demoted = requireNotNull(container.serverRegistry.find(originalRecord.serverId)) {
            "Expected the disconnected metadata row to remain for its assertion"
        }
        check(isExactDemotedOriginal(demoted)) { "The disconnected row is not the captured original owner witness" }
        return container.serverRemovalCoordinator.remove(demoted)
    }

    private fun isExactDemotedOriginal(current: ServerRegistryRecord): Boolean =
        current.serverId == originalRecord.serverId &&
            current.metadataRevision == originalRecord.metadataRevision &&
            current.credentialRevision == originalRecord.credentialRevision + 1 &&
            current.credentialIncarnationId == null && current.activeConnection == null &&
            current.savedServer.id == originalRecord.savedServer.id &&
            current.savedServer.friendlyName == originalRecord.savedServer.friendlyName &&
            current.savedServer.colorKey == originalRecord.savedServer.colorKey &&
            current.savedServer.monitoringEnabled == originalRecord.savedServer.monitoringEnabled &&
            current.savedServer.sortOrder == originalRecord.savedServer.sortOrder &&
            current.savedServer.normalizedBaseUrl == originalRecord.savedServer.normalizedBaseUrl &&
            current.savedServer.connection.origin == originalRecord.savedServer.connection.origin &&
            current.savedServer.connection.label == originalRecord.savedServer.connection.label &&
            current.savedServer.connection.token == null

    override fun close() {
        restoreResponseProviderHook(container)
        val current = container.serverRegistry.find(serverId) ?: return
        val result = when {
            current.credentialIncarnationId == credentialIncarnation && current.activeConnection === connection ->
                container.serverRemovalCoordinator.remove(current)
            isExactDemotedOriginal(current) -> container.serverRemovalCoordinator.remove(current)
            else -> return // A successor or changed metadata is never cleanup authority for this fixture.
        }
        check(result is SavedServerRemovalResult.Completed || result is SavedServerRemovalResult.Pending) {
            "Exact instrumentation fixture cleanup did not commit: $result"
        }
    }

    companion object {
        private val installedHooks = java.util.WeakHashMap<AppContainer, Pair<Any, Any>>()

        fun create(app: CollieApplication, connection: Connection, api: CollieApi): NativeSavedOwnerFixture {
            NativeInstrumentationGuard.requireOwnedHttpsFixture(app)
            require(connection.isPaired)
            val container = app.container
            check(container.serverOwnedEntryPointsEnabled) { "Instrumentation fixture requires Ready startup" }
            val id = ServerId.random()
            val incarnation = UUID.randomUUID().toString()
            installResponseProviderHook(container, id, incarnation, api)
            try {
                val inserted = container.serverRegistry.insert(
                    SavedServer(id, connection.label.take(80).ifBlank { "Interaction fixture" }, connection),
                    incarnation,
                )
                check(inserted is RegistryMutationResult.Committed) { "Could not commit the exact instrumentation fixture owner" }
                val committed = inserted.capture.find(id)
                    ?: error("The committed instrumentation fixture owner is missing")
                check(committed.serverId == id && committed.activeConnection === connection &&
                    committed.credentialIncarnationId == incarnation)
                return NativeSavedOwnerFixture(app, connection, id, incarnation, committed)
            } catch (failure: Throwable) {
                restoreResponseProviderHook(container)
                throw failure
            }
        }

        private fun restoreResponseProviderHook(container: AppContainer) {
            val hooks = synchronized(installedHooks) { installedHooks.remove(container) } as? Pair<*, *> ?: return
            val factory = hooks.first ?: error("Missing captured runtime factory")
            val prior = hooks.second ?: error("Missing captured publication hook")
            val field = factory.javaClass.getDeclaredField("beforeLanePublicationForTesting").apply { isAccessible = true }
            val current = field.get(factory)
            if (current !== prior) field.set(factory, prior)
        }

        private fun installResponseProviderHook(
            container: AppContainer,
            id: ServerId,
            incarnation: String,
            api: CollieApi,
        ) = synchronized(installedHooks) {
            val factoryDelegate = AppContainer::class.java.getDeclaredField("runtimeFactory\$delegate")
                .apply { isAccessible = true }.get(container) as Lazy<*>
            val factory = requireNotNull(factoryDelegate.value)
            val field = factory.javaClass.getDeclaredField("beforeLanePublicationForTesting").apply { isAccessible = true }
            val prior = field.get(factory) as (com.lateapex.collie.ServerRuntimeLane) -> Unit
            check(!installedHooks.containsKey(container)) { "Only one response provider may be installed per container" }
            val hook: (com.lateapex.collie.ServerRuntimeLane) -> Unit = { lane ->
                prior(lane)
                if (lane.kind == com.lateapex.collie.ServerRuntimeLaneKind.DESTINATION &&
                    lane.owner.serverId == id && lane.owner.credentialIncarnation == incarnation) {
                    // Response-only adapter at the exact lane publication seam. Owner projection,
                    // actor, transport admission, repository, registry and crypto stay real.
                    val apiField = lane.repository.javaClass.getDeclaredField("api").apply { isAccessible = true }
                    apiField.set(lane.repository, api)
                }
            }
            field.set(factory, hook)
            installedHooks[container] = factory to prior
        }
    }
}
