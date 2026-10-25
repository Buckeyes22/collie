package com.lateapex.collie

import android.content.Context
import com.lateapex.collie.data.AndroidKeystoreCipher
import com.lateapex.collie.data.ConnectionStore
import com.lateapex.collie.data.EncryptedConnectionStore
import com.lateapex.collie.data.LaunchIntentStore
import com.lateapex.collie.data.EncryptedQueuedSendAttemptStore
import com.lateapex.collie.data.PaneLayoutIntentStore
import com.lateapex.collie.data.EncryptedMachineRuleAttemptStore
import com.lateapex.collie.data.OwnerAdmissionCoordinator
import com.lateapex.collie.data.EncryptedServerRegistryStore
import com.lateapex.collie.data.ScopedImageBudget
import com.lateapex.collie.data.SavedServerCustodyRoute
import com.lateapex.collie.diagnostics.DiagnosticsRecorder
import com.lateapex.collie.diagnostics.DiagnosticsWriter
import com.lateapex.collie.network.CollieApiClient
import com.lateapex.collie.network.OriginValidator
import com.lateapex.collie.ui.NativePreferences
import java.io.File
import kotlinx.serialization.json.Json
import com.lateapex.collie.notifications.NativePushRegistry

internal class StartupCryptoDependencies(
    val cipher: com.lateapex.collie.data.SecretCipher,
    val httpClient: okhttp3.OkHttpClient? = null,
)

class AppContainer private constructor(context: Context, private val startupDependencies: StartupCryptoDependencies?) {
    constructor(context: Context) : this(context, null as StartupCryptoDependencies?)
    /** Installed before application startup, so tests exercise the real encrypted protocol. */
    @androidx.annotation.VisibleForTesting
    internal constructor(context: Context, cipher: com.lateapex.collie.data.SecretCipher) : this(context, StartupCryptoDependencies(cipher))
    /** A controlled clean transport is installed before either startup or pairing can construct it. */
    @androidx.annotation.VisibleForTesting
    internal constructor(context: Context, cipher: com.lateapex.collie.data.SecretCipher,
        httpClient: okhttp3.OkHttpClient) : this(context, StartupCryptoDependencies(cipher, httpClient))
    internal val appContext = context.applicationContext
    internal fun startupCipher(alias: String, associatedData: ByteArray = alias.encodeToByteArray()): com.lateapex.collie.data.SecretCipher =
        startupDependencies?.cipher ?: AndroidKeystoreCipher(alias, associatedData)
    @Volatile internal var startupState: com.lateapex.collie.data.StartupMigrationState = com.lateapex.collie.data.StartupMigrationState.Dormant
        private set
    @Volatile private var supersededStartup = false
    internal val serverOwnedEntryPointsEnabled: Boolean get() = !supersededStartup && startupState is com.lateapex.collie.data.StartupMigrationState.Ready
    internal val savedServerManagementEnabled: Boolean get() = !supersededStartup &&
        startupState is com.lateapex.collie.data.StartupMigrationState.Ready
    private var startupCoordinator: com.lateapex.collie.data.StartupMigrationCoordinator? = null
    internal val dashboardNavigation by lazy {
        com.lateapex.collie.data.DashboardNavigationStore(appContext,
            startupCipher("com.lateapex.collie.dashboard-navigation.v1", "collie-dashboard-navigation-v1".encodeToByteArray()))
    }
    val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }
    val nativePreferences = NativePreferences(context.applicationContext,
        offlineStoreOverride = startupDependencies?.let {
            com.lateapex.collie.data.OfflineContentStore(com.lateapex.collie.data.RetainedReadDatabase(
                appContext, startupCipher("com.lateapex.collie.retained.v1")))
        }, migrationCipher = startupCipher("com.lateapex.collie.preferences-migration.v1"))
    val diagnosticsWriter = DiagnosticsWriter(
        directory = File(context.applicationContext.filesDir, "diagnostics"),
        cipher = AndroidKeystoreCipher(alias = "com.lateapex.collie.diagnostics.v1"),
        json = json,
    )
    var diagnostics: DiagnosticsRecorder = DiagnosticsRecorder(
        writer = diagnosticsWriter,
        enabled = { nativePreferences.diagnosticsEnabled },
    )
        @androidx.annotation.VisibleForTesting internal set
    val originValidator = OriginValidator()
    internal val legacyMigrationSource = EncryptedConnectionStore(
        context.applicationContext,
        startupCipher("com.lateapex.collie.connection.v1"),
        json,
        originValidator,
    )
    val proxyIdentityStore = com.lateapex.collie.data.ProxyIdentityStore(
        context.applicationContext, startupCipher("com.lateapex.collie.proxy.identity.v1"), json,
    )
    val queuedSendAttemptStore = EncryptedQueuedSendAttemptStore(
        context.applicationContext,
        startupCipher("com.lateapex.collie.queued-send.v1"),
        json,
    )
    val paneLayoutIntentStore = PaneLayoutIntentStore(
        context.applicationContext,
        startupCipher("com.lateapex.collie.layout-intents.v1"),
        json,
    )
    val launchIntentStore = LaunchIntentStore(
        context.applicationContext,
        startupCipher("com.lateapex.collie.launch-intents.v1"),
        json,
    )
    val agentAutomationCustody = com.lateapex.collie.data.AgentAutomationCustody(context.applicationContext,
        cipher = startupCipher("com.lateapex.collie.agent-actions.v1"), json = json)
    val scopedControlReceiptStore = com.lateapex.collie.data.ScopedControlReceiptStore(context.applicationContext,
        cipher = startupCipher("com.lateapex.collie.scoped-control-receipts.v1"), json = json)
    val machineRuleAttemptStore = EncryptedMachineRuleAttemptStore(
        context.applicationContext,
        startupCipher("com.lateapex.collie.machine-rule-attempts.v1"),
        json,
    )
    /** New registry construction never imports or clears the actual legacy encrypted store. */
    val serverRegistry by lazy {
        EncryptedServerRegistryStore(context.applicationContext,
            startupCipher("com.lateapex.collie.server_registry.v1", "collie-server-registry-envelope-v1".encodeToByteArray()), json, originValidator)
    }
    internal val ownerAdmissionCoordinator = OwnerAdmissionCoordinator()
    internal val scopedImageBudget = ScopedImageBudget()
    internal val nativePushRegistry = NativePushRegistry(context.applicationContext,
        startupCipher("com.lateapex.collie.push.registry.v1", "collie.native-push-owner-registry.v1".encodeToByteArray()))
    // Saved transports and isolated bootstrap share one phone-level dispatcher and pool. Owner
    // interceptors are added only to derived clients, never to this clean base.
    private val baseHttpClient by lazy {
        startupDependencies?.httpClient ?: CollieApiClient.defaultHttpClient(diagnostics)
    }
    internal val pairingAttemptMarkerStore by lazy {
        com.lateapex.collie.data.PairingAttemptMarkerStore(appContext,
            startupCipher(com.lateapex.collie.data.PairingAttemptMarkerStore.ALIAS,
                com.lateapex.collie.data.PairingAttemptMarkerStore.ASSOCIATED_DATA))
    }
    internal val serverRemovalCoordinator by lazy {
        val chat = com.lateapex.collie.data.DurableIntentJournal(appContext,
            startupCipher("com.lateapex.collie.durable-intents.v1"))
        val plugins = com.lateapex.collie.ui.PluginReceiptStore(appContext,
            migrationCipher = startupCipher("com.lateapex.collie.plugin-receipts-migration.v1",
                "collie-plugin-receipts-migration-v1".encodeToByteArray()))
        val pins = com.lateapex.collie.ui.NativePanePins(appContext,
            startupCipher("com.lateapex.collie.pane-pins-migration.v1",
                "collie-pane-pins-migration-v1".encodeToByteArray()))
        val legacyPush = com.lateapex.collie.notifications.NativePushStore(appContext,
            startupCipher("com.lateapex.collie.push.v1"))
        fun routed(id: String, retire: (SavedServerCustodyRoute) -> Boolean) =
            com.lateapex.collie.data.SavedServerRemovalStep(id) { receipt ->
                // Missing incarnation/provenance remains quarantined. It cannot manufacture a
                // saved route or authorize deletion of ambiguous legacy recovery barriers.
                receipt.route?.let(retire) ?: true
            }
        com.lateapex.collie.data.SavedServerRemovalCoordinator(
            registry = serverRegistry,
            admission = ownerAdmissionCoordinator,
            runtimes = serverRuntimeManager,
            isReady = { savedServerManagementEnabled },
            cleanupSteps = listOf(
                com.lateapex.collie.data.SavedServerRemovalStep("dashboard-navigation", dashboardNavigation::retireSavedServer),
                routed("retained-content", nativePreferences.offlineContentStore::retireSavedServer),
                routed("drafts-presentation", nativePreferences::retireSavedServerPresentation),
                routed("launch-intents") { launchIntentStore.retireSavedServer(it); true },
                routed("layout-intents", paneLayoutIntentStore::retireSavedServer),
                routed("durable-chat", chat::retire),
                routed("agent-custody", agentAutomationCustody::retireSavedServer),
                routed("control-receipts", scopedControlReceiptStore::quarantineSavedServer),
                routed("machine-rules", machineRuleAttemptStore::quarantineSavedServer),
                routed("queued-send", queuedSendAttemptStore::quarantineSavedServer),
                routed("plugin-receipts", plugins::retireSavedServer),
                routed("pane-pins", pins::retireSavedServer),
                routed("proxy-identity", proxyIdentityStore::retireSavedServer),
                com.lateapex.collie.data.SavedServerRemovalStep("native-push") { receipt ->
                    val hash = receipt.originalPushCredentialHash
                    if (hash != null) {
                        val source = legacyPush.captureForMigration().enrollment
                        if (source != null && source.origin == receipt.origin &&
                            source.incarnation == receipt.credentialIncarnation && source.credentialHash == hash) {
                            // Preserve exact private-source proof until visible cleanup ACKs.
                            nativePush.cancelRetiredLegacyNotifications(source)
                        }
                        if (!legacyPush.retireLegacyExact(receipt.origin, receipt.credentialIncarnation, hash))
                            return@SavedServerRemovalStep false
                        receipt.credentialIncarnation?.let { incarnation ->
                            val owner = com.lateapex.collie.notifications.NativePushOwner(receipt.id,
                                incarnation, receipt.origin, hash)
                            if (!nativePushRegistry.retireExactOwner(owner)) return@SavedServerRemovalStep false
                            nativePushRegistry.enrollments().filter { it.first == owner }.forEach { (_, state) ->
                                nativePush.cancelRetiredEnrollment(owner, state)
                            }
                        }
                    }
                    true
                },
            ),
        )
    }
    internal val serverPairingService by lazy {
        val bootstrapApi = CollieApiClient(baseHttpClient.newBuilder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .authenticator(okhttp3.Authenticator.NONE)
            .proxyAuthenticator(okhttp3.Authenticator.NONE)
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .addInterceptor(com.lateapex.collie.network.NativeBootstrapInterceptor()).build(), json)
        com.lateapex.collie.data.IsolatedServerPairingService(
            registry = serverRegistry,
            markers = pairingAttemptMarkerStore,
            originValidator = originValidator,
            bootstrap = com.lateapex.collie.data.PairingBootstrapTransport { origin, code, label ->
                bootstrapApi.pair(origin, code, label)
            },
            isReady = { savedServerManagementEnabled },
            completeSelection = ::completePairingSelection,
            verifySaved = ::verifyPairedServer,
            replaceCredential = { witness, replacement ->
                serverRemovalCoordinator.replaceCredential(witness, replacement)
            },
        )
    }

    private fun completePairingSelection(receipt: com.lateapex.collie.data.PairingAdditionReceipt):
        com.lateapex.collie.data.PairingSelectionResult {
        if (!savedServerManagementEnabled) return com.lateapex.collie.data.PairingSelectionResult(
            com.lateapex.collie.data.PairingSelectionCompletion.SUPERSEDED)
        return try {
            val record = serverRegistry.find(receipt.serverId)
            if (record?.connection == null || record.credentialIncarnationId != receipt.credentialIncarnation) {
                com.lateapex.collie.data.PairingSelectionResult(com.lateapex.collie.data.PairingSelectionCompletion.SUPERSEDED)
            } else {
                val selection = when (receipt.priorRecordCount) {
                    0 -> com.lateapex.collie.domain.DashboardSelection.OneServer(receipt.serverId)
                    1 -> com.lateapex.collie.domain.DashboardSelection.AllServers
                    else -> return com.lateapex.collie.data.PairingSelectionResult(
                        com.lateapex.collie.data.PairingSelectionCompletion.NOT_REQUESTED)
                }
                when (val result = dashboardNavigation.select(receipt.expectedNavigationRevision, selection)) {
                    is com.lateapex.collie.data.NavigationMutationResult.Committed ->
                        com.lateapex.collie.data.PairingSelectionResult(
                            com.lateapex.collie.data.PairingSelectionCompletion.ACKNOWLEDGED,
                            com.lateapex.collie.data.PairingNavigationReceipt(receipt.attemptId,
                                receipt.expectedNavigationRevision, result.capture.revision,
                                requireNotNull(result.capture.selection)))
                    is com.lateapex.collie.data.NavigationMutationResult.Conflict ->
                        com.lateapex.collie.data.PairingSelectionResult(com.lateapex.collie.data.PairingSelectionCompletion.SUPERSEDED)
                }
            }
        } catch (_: Exception) { com.lateapex.collie.data.PairingSelectionResult(
            com.lateapex.collie.data.PairingSelectionCompletion.STORAGE_FAILED) }
    }

    private suspend fun verifyPairedServer(serverId: com.lateapex.collie.domain.ServerId, incarnation: String):
        com.lateapex.collie.data.PairingVerificationResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        if (!savedServerManagementEnabled) return@withContext com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
        var lane: com.lateapex.collie.ui.OwnedDestinationLane? = null
        try {
            val record = serverRegistry.find(serverId)
            if (record?.connection == null || record.credentialIncarnationId != incarnation) {
                return@withContext com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
            }
            lane = serverRuntimeManager.open(record)
                ?: return@withContext com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
            val repository = lane.repository
            val scope = com.lateapex.collie.domain.Scope()
            val actor = repository.readContext(scope)
                ?: return@withContext com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
            if (actor.committedServerId != serverId || actor.connectionIncarnation != incarnation) {
                return@withContext com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
            }
            val result = repository.snapshot(scope, actor)
            if (!savedServerManagementEnabled || !repository.isCurrent(actor)) {
                com.lateapex.collie.data.PairingVerificationResult.SUPERSEDED
            } else if (result is com.lateapex.collie.network.ApiResult.Success) {
                com.lateapex.collie.data.PairingVerificationResult.VERIFIED
            } else com.lateapex.collie.data.PairingVerificationResult.UNAVAILABLE
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { com.lateapex.collie.data.PairingVerificationResult.UNAVAILABLE }
        finally { lane?.let { serverRuntimeManager.dispose(it) } }
    }
    private val runtimeFactory by lazy { ServerRuntimeFactory(
        context = context.applicationContext,
        json = json,
        originValidator = originValidator,
        registry = serverRegistry,
        sharedHttpClient = baseHttpClient,
        proxyIdentityStore = proxyIdentityStore,
        proxySigningKey = com.lateapex.collie.auth.KeystoreProxySigningKey(),
        ownerAdmission = ownerAdmissionCoordinator,
        imageBudget = scopedImageBudget,
        pushRegistry = nativePushRegistry,
        launchIntentStore = launchIntentStore,
        machineRuleAttemptStore = machineRuleAttemptStore,
        offlineContentStore = nativePreferences.offlineContentStore,
        onReadRetired = { event, route ->
            check(agentAutomationCustody.retire(event, route)) { "Saved agent custody retirement did not commit" }
            check(scopedControlReceiptStore.retire(event, route)) { "Saved control receipt retirement did not commit" }
            com.lateapex.collie.ui.ProxyCallbackHandoff.retire(event, route)
        },
        onPushRetired = { owner, state -> nativePush.cancelRetiredEnrollment(owner, state) },
        onPushBindingRetired = { event -> nativePush.cancelRetiredBinding(event) },
        onSavedOwnerRetired = { serverId, incarnation, owner ->
            nativePreferences.retireSavedServerContent(SavedServerCustodyRoute(serverId, incarnation, owner))
        },
    ) }
    internal val operatorTypefaceRestorer by lazy {
        check(serverOwnedEntryPointsEnabled)
        com.lateapex.collie.ui.OperatorTypefaceRestorer(context.applicationContext, serverRegistry, serverRuntimeManager)
    }
    val nativePush by lazy {
        com.lateapex.collie.notifications.NativePushRuntime(context.applicationContext, this)
    }
    private val runtimeManagerDelegate = lazy {
        check(serverOwnedEntryPointsEnabled) { "Startup storage recovery is required" }
        ServerRuntimeManager(serverRegistry, runtimeFactory, { serverOwnedEntryPointsEnabled })
    }
    internal val serverRuntimeManager get() = runtimeManagerDelegate.value
    internal val serverDestinationResolver by lazy {
        com.lateapex.collie.ui.ServerDestinationResolver(serverRegistry, object : com.lateapex.collie.ui.OwnedDestinationLaneFactory {
            override fun open(record: com.lateapex.collie.data.ServerRegistryRecord) =
                if (serverOwnedEntryPointsEnabled) serverRuntimeManager.open(record) else null
            override fun dispose(lane: com.lateapex.collie.ui.OwnedDestinationLane) = serverRuntimeManager.dispose(lane)
        }, { serverOwnedEntryPointsEnabled })
    }
    /** Called before any runtime, font restoration or push resumption. Null is staged/dormant. */
    internal fun initializeStartupMigration(): com.lateapex.collie.data.StartupMigrationState {
        return try {
            val steps = createStartupMigrationSteps(this) ?: return startupState
            initializeStartupMigration(steps)
        } catch (_: Exception) {
            com.lateapex.collie.data.StartupMigrationState.RecoveryRequired("startup-storage").also { startupState = it }
        }
    }

    internal fun initializeStartupMigration(steps: List<com.lateapex.collie.data.StartupMigrationStep>): com.lateapex.collie.data.StartupMigrationState {
        check(!supersededStartup) { "This startup graph has been replaced" }
        check(!runtimeManagerDelegate.isInitialized()) { "Startup migration must precede runtime publication" }
        startupState = com.lateapex.collie.data.StartupMigrationState.RecoveryRequired("startup")
        return try {
            val coordinator = startupCoordinator ?: com.lateapex.collie.data.StartupMigrationCoordinator(appContext,
                legacyMigrationSource, serverRegistry, dashboardNavigation,
                { nativePreferences.dashboardScope }, steps,
                startupCipher("com.lateapex.collie.startup-migration.v1", "collie-startup-migration-v1".encodeToByteArray()))
                .also { startupCoordinator = it }
            coordinator.run().also { startupState = it }
        } catch (_: Exception) {
            com.lateapex.collie.data.StartupMigrationState.RecoveryRequired("startup-storage").also { startupState = it }
        }
    }

    internal fun retryStartupMigration(): com.lateapex.collie.data.StartupMigrationState {
        val application = appContext as? CollieApplication
        return if (application != null && application.container === this) application.retryServerStartup()
            else com.lateapex.collie.data.StartupMigrationState.RecoveryRequired("startup-reconstruction-required")
    }

    /** Replacing a pre-publication graph must permanently fence references held by old callbacks. */
    internal fun supersedeFailedStartup() {
        check(startupState is com.lateapex.collie.data.StartupMigrationState.RecoveryRequired)
        check(!runtimeManagerDelegate.isInitialized()) {
            "A published runtime cannot be replaced as a startup retry"
        }
        supersededStartup = true
        startupState = com.lateapex.collie.data.StartupMigrationState.RecoveryRequired("superseded-startup")
    }

    internal fun resumeServerServices() {
        if (!serverOwnedEntryPointsEnabled) return
        if (savedServerManagementEnabled) {
            // Only committed retirement receipts resume; failed original cleanup stays pending
            // without preventing independently committed sibling foreground reads.
            runCatching { serverRemovalCoordinator.resumeRetired() }
            // This finishes only proven local selection work. Pairing uncertainty remains an
            // explicit journal review; its storage failure cannot disable committed server reads.
            runCatching { serverPairingService.reconcilePendingSelections() }
        }
        nativePush.resume()
        operatorTypefaceRestorer.start()
    }

    internal fun reconcileNativePushStartup(source: com.lateapex.collie.data.StartupMigrationSource): com.lateapex.collie.data.StartupMigrationStepResult = try {
        val legacy = com.lateapex.collie.notifications.NativePushStore(appContext, startupCipher("com.lateapex.collie.push.v1"))
        val captured = legacy.captureForMigration()
        val result = nativePushRegistry.reconcileStartupMigration(source, captured)
        check(legacy.captureForMigration().digest == captured.digest) { "Push source changed during startup mapping" }
        result
    } catch (_: Exception) { com.lateapex.collie.data.StartupMigrationStepResult.Unavailable }
}
