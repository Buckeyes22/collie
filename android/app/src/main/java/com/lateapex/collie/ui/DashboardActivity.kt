package com.lateapex.collie.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.format.DateFormat
import android.text.InputType
import android.text.style.TypefaceSpan
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.R
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.data.DashboardNavigationCapture
import com.lateapex.collie.data.DashboardSelectionController
import com.lateapex.collie.data.NavigationMutationResult
import com.lateapex.collie.data.RegistryOrderResult
import com.lateapex.collie.data.SavedServerRemovalResult
import com.lateapex.collie.databinding.ActivityMainBinding
import com.lateapex.collie.network.PaneSummary
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.CreatedPane
import com.lateapex.collie.network.Launcher
import com.lateapex.collie.network.ServerSummary
import com.lateapex.collie.network.SessionSummary
import com.lateapex.collie.network.WorkspaceSummary
import com.lateapex.collie.network.StartTarget
import com.lateapex.collie.network.LauncherItem
import com.lateapex.collie.network.WorktreeBase
import com.lateapex.collie.network.knownRefusalFor
import com.lateapex.collie.network.WorktreeFolder
import com.lateapex.collie.domain.PaneAddress
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.domain.DashboardSelection
import com.lateapex.collie.domain.ServerId
import java.util.UUID
import java.util.Locale
import kotlinx.coroutines.launch

class DashboardActivity : AppCompatActivity() {
    private var renderedContext: com.lateapex.collie.data.ScopedReadContext? = null
    private var authorityRegistration: AutoCloseable? = null
    private val savedTextCopies = java.util.WeakHashMap<android.widget.TextView, Unit>()
    private var renderedSavedVersion: com.lateapex.collie.data.ScopedCustodyVersion? = null
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private var serverPicker: ServerPickerManagement? = null
    private var serverHeaderObserver: AutoCloseable? = null
    private var serverHeaderRevision = -1L
    private var scopeSaveFailureShown = false
    private var pendingPairingNavigationRevision: Long? = null
    private var pendingPairingLaunchEpoch: Long? = null
    private var pairingLaunchEpoch = 0L
    private val repository get() = destination.repository
    private lateinit var binding: ActivityMainBinding
    private lateinit var viewModel: MainViewModel
    private val nativePreferences by lazy { NativePreferences(this) }
    private val panePins by lazy { NativePanePins(this) }
    private var importPairingParent = false
    private var spaceQuery = ""
    private var structuralContext: ScopedReadContext? = null
    private val launchingCommands = mutableMapOf<String, Pair<String, ScopedReadContext>>()
    private var retryingLaunchIntent = false
    private var retryingLaunchActor: String? = null
    private var retryingLaunchContext: ScopedReadContext? = null
    private var structuralBusy = false
    private var structuralActor: String? = null
    private val shellHandler = Handler(Looper.getMainLooper())
    private val connectionHealth = DashboardConnectionHealth(System.currentTimeMillis())
    private var lastHealthStamp: Long? = null
    private var latestShellState = MainUiState()
    private var idlePaused = false
    private var catchingUp = false
    private var catchUpSettledBaseline = 0L
    private var idleDeadline = 0L
    private var visible = false
    private val shellTick = Runnable { renderShell(latestShellState) }
    private val idleTick = Runnable { enterIdlePause() }
    private val catchUpCap = Runnable { finishCatchUp() }
    @androidx.annotation.StringRes
    private var structuralProgressRes = R.string.space_creating
    private val adapter: DashboardAdapter = DashboardAdapter(
        onPane = ::openPane,
        onPin = ::showPanePinAction,
        onSpace = ::openSpace,
        onRecentOpen = { open ->
            nativePreferences.dashboardRecentOpen = open
            render(viewModel.state.value)
        },
        onRecentSort = {
            nativePreferences.dashboardRecentNewest = !nativePreferences.dashboardRecentNewest
            render(viewModel.state.value)
        },
        onSpacesOpen = { open ->
            nativePreferences.dashboardSpacesOpen = open
            render(viewModel.state.value)
        },
        onSpaceQuery = { query ->
            spaceQuery = query
            render(viewModel.state.value)
        },
        onNewSpace = ::showNewSpace,
        onLauncher = ::launch,
        onLaunchOpen = { open ->
            nativePreferences.dashboardLaunchOpen = open
            render(viewModel.state.value)
        },
        onPack = { startActivity(destination.putOn(Intent(this, PackActivity::class.java),
            NavigationTarget(NavigationTargetKind.CREW, viewModel.currentScope))) },
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingPairingNavigationRevision = savedInstanceState?.takeIf { it.containsKey(STATE_PAIRING_NAVIGATION_REVISION) }
            ?.getLong(STATE_PAIRING_NAVIGATION_REVISION)?.takeIf { it >= 1 }
        pairingLaunchEpoch = savedInstanceState?.getLong(STATE_PAIRING_LAUNCH_EPOCH, 0L)?.coerceAtLeast(0L) ?: 0L
        pendingPairingLaunchEpoch = savedInstanceState?.takeIf { it.containsKey(STATE_PAIRING_PENDING_EPOCH) }
            ?.getLong(STATE_PAIRING_PENDING_EPOCH)?.takeIf { it >= 1 }
        val app = application as CollieApplication
        if (!app.container.serverOwnedEntryPointsEnabled) {
            showStartupLocalScreen(R.string.startup_storage_recovery_title, recovery = true)
            return
        }
        importPairingParent = savedInstanceState?.getBoolean(STATE_IMPORT_PAIRING_PARENT, false) == true
        if (importPairingParent && !intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)) {
            setSafeContentView(android.widget.TextView(this).apply {
                setText(R.string.link_import_opening_pairing)
                setPadding(24, 24, 24, 24)
            })
            return
        }
        // A confirmed process-local import always owns this entry, even if an unrelated caller
        // attached a server envelope to the same Intent. Never let that competing destination
        // discard the user's confirmed candidate or borrow another selection.
        if (app.container.startupState is com.lateapex.collie.data.StartupMigrationState.Ready &&
            intent.hasExtra(LinkImportHandoff.EXTRA_ID)) {
            val prepared = LinkImportHandoff.consumeConfirmed(intent, app, taskId)
            intent.removeExtra(LinkImportHandoff.EXTRA_ID)
            // The confirmation carries its own exact route/owner. Drop any competing server
            // address now so recreation while the child is open cannot revive that destination.
            intent.removeExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
            intent.data = null
            intent.clipData = null
            clearIntentPayloadPreservingDestination(intent)
            if (prepared == null) {
                showImportUnavailable("")
                finish()
                return
            }
            val launchedPairing = routeConfirmedImport(prepared)
            if (!launchedPairing) finish()
            return
        }
        if (app.container.startupState is com.lateapex.collie.data.StartupMigrationState.Ready &&
            !intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION) && intent.data != null) {
            val raw = intent.dataString
            intent.data = null
            intent.clipData = null
            clearIntentPayloadPreservingDestination(intent)
            val candidate = raw?.let(LinkImportCoordinator::parseExternal)
            if (candidate != null) {
                val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
                startActivity(LinkImportActivity.intent(this).putExtra(LinkImportHandoff.EXTRA_ID, id))
            }
            finish()
            return
        }
        // A removed task returns to phone-local management. A newer selection in another task
        // is not authority to attach this task to that server.
        if (app.container.startupState is com.lateapex.collie.data.StartupMigrationState.Ready &&
            intent.getBooleanExtra(EXTRA_LOCAL_HOME, false)) {
            intent.removeExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
            showStartupLocalScreen(R.string.ms030_local_home)
            return
        }
        // Restoring an ownerless task never borrows a default selected by another task.
        if (savedInstanceState != null && !intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)) {
            val empty = runCatching { app.container.serverRegistry.capture().records.isEmpty() }.getOrNull()
            if (empty == null) showStartupLocalScreen(R.string.startup_storage_recovery_title, recovery = true)
            else showStartupLocalScreen(if (empty) R.string.startup_servers_onboarding else R.string.startup_servers_choose)
            return
        }
        // Default-home presentation comes only from the durable navigation seed. Explicit task
        // destinations and external import previews keep their own independent addresses.
        if (app.container.startupState is com.lateapex.collie.data.StartupMigrationState.Ready &&
            !intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION) && intent.data == null) {
            val navigation = runCatching { app.container.dashboardNavigation.capture() }.getOrNull()
            val servers = runCatching { app.container.serverRegistry.capture() }.getOrNull()
            if (navigation?.initializationId == null || servers == null) {
                showStartupLocalScreen(R.string.startup_storage_recovery_title, recovery = true)
                return
            }
            val selected = navigation.selection as? DashboardSelection.OneServer
            val record = selected?.let { servers.find(it.serverId) }
            if (selected == null || record == null) {
                showStartupLocalScreen(if (servers.records.isEmpty())
                    R.string.startup_servers_onboarding else R.string.startup_servers_choose)
                if (selected != null) reconcileRemovedSelection(navigation, selected.serverId)
                return
            }
            if (record.connection == null || record.credentialIncarnationId == null) {
                showStartupLocalScreen(R.string.startup_server_pairing_required)
                return
            }
            ServerNavigationEnvelope(selected.serverId,
                NavigationTarget(NavigationTargetKind.SERVER_HOME, navigation.scopes[selected.serverId] ?: Scope()),
                expectedCredentialIncarnation = record.credentialIncarnationId,
                dashboardReturn = DashboardReturn(com.lateapex.collie.domain.DashboardSelection.OneServer(selected.serverId), 0)).putOn(intent)
        }
        val hasServerEnvelope = intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
        if (!destination.available && hasServerEnvelope) {
            showStartupLocalScreen(R.string.server_destination_unavailable)
            return
        }
        if (!destination.available) {
            destination.showUnavailable(this)
            return
        }
        if (intent.data != null) {
            val raw = intent.dataString
            intent.data = null
            intent.clipData = null
            clearIntentPayloadPreservingDestination(intent)
            if (!hasServerEnvelope) {
                val candidate = raw?.let(LinkImportCoordinator::parseExternal)
                if (candidate != null) {
                    val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
                    startActivity(LinkImportActivity.intent(this).putExtra(LinkImportHandoff.EXTRA_ID, id))
                }
                finish()
                return
            }
        }
        val initialImport = if (savedInstanceState == null && !hasServerEnvelope)
            LinkImportHandoff.consumeConfirmed(intent, application as CollieApplication, taskId) else null
        clearIntentPayloadPreservingDestination(intent)
        window.prepareEdgeToEdgeContent()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applyAppTypeface()
        window.applySafeContentInsets(binding.root)
        configureResponsiveDashboardHeader()
        serverHeaderObserver = runCatching { app.container.serverRegistry.observe { capture ->
            val selectedId = destination.serverId
            val label = selectedId?.let { capture.find(it)?.savedServer?.friendlyName }
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::binding.isInitialized && capture.registryRevision >= serverHeaderRevision) {
                    serverHeaderRevision = capture.registryRevision
                    binding.dashboardServersButton.text = label ?: getString(R.string.ms029_servers_title)
                    binding.dashboardServersButton.contentDescription = getString(
                        R.string.ms029_current_server_a11y,
                        label ?: getString(R.string.ms029_servers_title),
                    )
                }
            }
        } }.getOrNull()
        viewModel = ViewModelProvider(this, object : ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                checkNotNull(modelClass.cast(MainViewModel(
                    application,
                    repository,
                    preserveInitialSubject = initialImport != null,
                    initialScope = destination.target?.takeIf { it.kind == NavigationTargetKind.SERVER_HOME }?.scope,
                    persistDashboardScope = true,
                    dashboardNavigation = if (destination.serverId != null) app.container.dashboardNavigation else null,
                    dashboardServerId = destination.serverId,
                )))
        })[MainViewModel::class.java]

        binding.paneList.layoutManager = LinearLayoutManager(this)
        binding.paneList.adapter = adapter
        binding.savedPairingReviewButton.setOnClickListener { openServerPicker() }
        binding.swipeRefresh.setOnRefreshListener(viewModel::refresh)
        binding.settingsButton.setOnClickListener {
            startActivity(destination.putOn(Intent(this, SettingsActivity::class.java),
                NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, viewModel.currentScope)))
        }
        binding.dashboardChangesButton.setOnClickListener { showChangesWorkspacePicker() }
        binding.dashboardMachinesButton.setOnClickListener { startActivity(destination.putOn(
            Intent(this, MachinesActivity::class.java), NavigationTarget(NavigationTargetKind.MACHINES, viewModel.currentScope))) }
        binding.dashboardOrganizeButton.setOnClickListener {
            if (viewModel.currentScope.viewAll) showSessionSwitcher()
            else startActivity(destination.putOn(OrganizeSpacesActivity.intent(this, viewModel.currentScope),
                NavigationTarget(NavigationTargetKind.ORGANIZE, viewModel.currentScope)))
        }
        binding.newWorkflowButton.setOnClickListener {
            startActivity(destination.putOn(NewActivity.intent(this, viewModel.currentScope),
                NavigationTarget(NavigationTargetKind.NEW_LAUNCH, viewModel.currentScope)))
        }
        binding.hostSwitcher.setOnClickListener { showHostSwitcher() }
        binding.dashboardServersButton.setOnClickListener { openServerPicker() }
        binding.sessionSwitcher.setOnClickListener { showSessionSwitcher() }
        binding.setupSettingsButton.setOnClickListener {
            startActivity(destination.putOn(Intent(this, SettingsActivity::class.java),
                NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, viewModel.currentScope)))
        }
        binding.dashboardConnectionRetry.setOnClickListener {
            if (viewModel.state.value.authError) openProxySignIn() else viewModel.retryConnection()
        }
        binding.dashboardConnectionReload.setOnClickListener { recreate() }
        binding.dashboardIdleResume.setOnClickListener { beginCatchUp() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.navigateBackScope()) return
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
        if (savedInstanceState == null) consumeLinkImport(intent, initialImport)
        intent.data = null
        intent.clipData = null

        binding.paneList.addOnChildAttachStateChangeListener(object : androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: android.view.View) { if (renderedSavedVersion != null) rememberSavedText(view) }
            override fun onChildViewDetachedFromWindow(view: android.view.View) = Unit
        })
        authorityRegistration = repository.onAuthorityRetired { event ->
            withOfflineRetirementOnMain(event, { renderedSavedVersion }) {
                renderedSavedVersion = null
                render(MainUiState())
            }
            withRetirementOnMain(event, { renderedContext }) {
                if (event.reason in setOf(com.lateapex.collie.data.AuthorityInvalidation.CONNECTION_CHANGED,
                    com.lateapex.collie.data.AuthorityInvalidation.DISCONNECTED, com.lateapex.collie.data.AuthorityInvalidation.PAIRING_RETIRED)) {
                    renderedContext = null
                    render(MainUiState())
                }
            }
            withRetirementOnMain(event, { structuralContext }) { structuralBusy = false; structuralContext = null }
            withRetirementOnMain(event, { retryingLaunchContext }) { retryingLaunchIntent = false; retryingLaunchContext = null }
            // The map holds one original actor per command; no successor-wide clear.
            withRetirementOnMain(event, { launchingCommands.values.firstOrNull { event.affects(it.second) }?.second }) {
                launchingCommands.entries.removeAll { event.affects(it.value.second) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { panePins.changes.collect { render(viewModel.state.value) } }
                viewModel.state.collect { state ->
                    render(state)
                }
            }
        }
    }

    /** No destination, ViewModel or repository is accessed by this local recovery surface. */
    private fun showStartupLocalScreen(@androidx.annotation.StringRes title: Int, recovery: Boolean = false) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        content.addView(TextView(this).apply { setText(title); accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        if (recovery) {
            content.addView(TextView(this).apply { setText(R.string.startup_storage_recovery_message) })
            content.addView(MaterialButton(this).apply {
                setText(R.string.startup_storage_recovery_retry)
                setOnClickListener {
                    isEnabled = false
                    lifecycleScope.launch {
                        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            (application as CollieApplication).retryServerStartup()
                        }
                        if (result is com.lateapex.collie.data.StartupMigrationState.Ready) recreate()
                        else isEnabled = true
                    }
                }
            })
        } else {
            content.addView(MaterialButton(this).apply {
                setText(R.string.ms029_servers_title)
                setOnClickListener { openServerPicker() }
            })
        }
        content.addView(MaterialButton(this).apply {
            setText(R.string.startup_storage_recovery_settings)
            setOnClickListener { startActivity(Intent(this@DashboardActivity, SettingsActivity::class.java)) }
        })
        content.addView(MaterialButton(this).apply {
            setText(R.string.startup_storage_recovery_updates)
            setOnClickListener { startActivity(Intent(this@DashboardActivity, AndroidAppUpdatesActivity::class.java)) }
        })
        setSafeContentView(ScrollView(this).apply { addView(content) })
    }

    internal fun configureResponsiveDashboardHeader(
        widthDp: Int = resources.configuration.screenWidthDp,
        fontScale: Float = resources.configuration.fontScale,
    ) {
        if (widthDp <= 0 || (widthDp > 480 && fontScale < 1.5f)) return
        val header = findViewById<android.widget.LinearLayout>(R.id.dashboard_header_row) ?: return
        val actions = findViewById<android.widget.LinearLayout>(R.id.dashboard_header_overflow_actions) ?: return
        val touchHeight = resources.getDimensionPixelSize(R.dimen.collie_touch_target)
        // A scrolling strip can hide the machine or session entirely. Keep the server
        // beside the title and let the optional selectors collapse when both are gone.
        if (binding.hostSwitcher.parent === header) {
            val selectors = android.widget.LinearLayout(this).apply { gravity = android.view.Gravity.END }
            listOf(binding.hostSwitcher, binding.sessionSwitcher).forEach {
                header.removeView(it)
                selectors.addView(it)
            }
            val parent = header.parent as android.view.ViewGroup
            parent.addView(selectors, parent.indexOfChild(header) + 1, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() })
        }
        listOf(binding.dashboardChangesButton, binding.newWorkflowButton, binding.settingsButton).forEachIndexed { index, control ->
            if (control.parent === header) header.removeView(control)
            if (control.parent == null) {
                actions.addView(control, android.widget.LinearLayout.LayoutParams(
                    if (control === binding.settingsButton) touchHeight else android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    touchHeight,
                ).apply { if (index > 0) marginStart = (4 * resources.displayMetrics.density).toInt() })
            }
            control.minimumHeight = touchHeight
        }
        actions.visibility = View.VISIBLE
    }

    private fun reconcileRemovedSelection(navigation: DashboardNavigationCapture, missingServerId: ServerId) {
        if (navigation.selection != DashboardSelection.OneServer(missingServerId)) return
        val app = application as CollieApplication
        lifecycleScope.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    app.container.dashboardNavigation.reconcileRemovedSelection(navigation.revision, missingServerId)
                }.getOrNull()
            }
            when (result) {
                is NavigationMutationResult.Committed -> if (!isFinishing && !isDestroyed) recreate()
                is NavigationMutationResult.Conflict -> if (!isFinishing && !isDestroyed) recreate()
                null -> if (!isFinishing && !isDestroyed) {
                    android.widget.Toast.makeText(this@DashboardActivity, R.string.ms029_selection_failed, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!::viewModel.isInitialized) {
            setIntent(intent)
            recreate()
            return
        }
        if (intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)) {
            // A retained ViewModel cannot adopt a different owner/scope. Re-enter through a
            // fresh Activity instead of recording B's address over A's still-live screen.
            startActivity(Intent(intent).apply {
                setClass(this@DashboardActivity, DashboardActivity::class.java)
                flags = flags and (Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).inv()
            })
            finish()
            return
        }
        setIntent(intent)
        consumeLinkImport(intent)
        intent.data = null
        intent.clipData = null
        clearIntentPayloadPreservingDestination(intent)
    }

    private fun clearIntentPayloadPreservingDestination(source: Intent) {
        val envelope = source.getBundleExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
        source.replaceExtras(Bundle().apply {
            envelope?.let { putBundle(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION, it) }
        })
    }



    private fun consumeLinkImport(incoming: Intent, admitted: LinkImportHandoff.Prepared? = null) {
        val app = application as CollieApplication
        val prepared = admitted ?: LinkImportHandoff.consumeConfirmed(incoming, app, taskId)
        val original = prepared?.owner
        if (prepared != null && original != null) {
            routeConfirmedImport(prepared)
        } else {
            val raw = incoming.dataString
            incoming.data = null
            val candidate = raw?.let(LinkImportCoordinator::parseExternal)
            if (candidate != null) {
                val id = LinkImportHandoff.putPreview(LinkImportHandoff.Prepared(candidate, null))
                startActivity(LinkImportActivity.intent(this).putExtra(LinkImportHandoff.EXTRA_ID, id))
            }
        }
    }

    /**
     * Routes only the confirmed process-local candidate and its exact reviewed owner. The Boolean
     * says whether this Activity must remain alive as the pairing result parent.
     */
    private fun routeConfirmedImport(prepared: LinkImportHandoff.Prepared): Boolean {
        val app = application as CollieApplication
        val owner = prepared.owner ?: return false
        var transferred = false
        try {
            if (!owner.current(app, taskId)) return false
            when (val candidate = prepared.candidate) {
                is LinkImportCoordinator.Candidate.Navigation -> when {
                    owner.routableSavedOwner -> openImportedSavedTarget(owner, candidate.target)
                    owner.isUnknownEndpoint -> {
                        val continuation = LinkImportHandoff.putPairingContinuation(prepared, taskId, app)
                            ?: run { showImportUnavailable(candidate.origin.value); return false }
                        startImportedPairing(continuation).also { transferred = it }
                    }
                    else -> showImportUnavailable(candidate.origin.value)
                }
                is LinkImportCoordinator.Candidate.Pairing -> when {
                    owner.serverId != null && owner.credentialRevision != null -> {
                        val continuation = LinkImportHandoff.putPairingContinuation(prepared, taskId, app)
                            ?: run { showImportUnavailable(candidate.origin.value); return false }
                        startImportedPairing(continuation).also { transferred = it }
                    }
                    owner.isUnknownEndpoint -> {
                        val continuation = LinkImportHandoff.putPairingContinuation(prepared, taskId, app)
                            ?: run { showImportUnavailable(candidate.origin.value); return false }
                        startImportedPairing(continuation).also { transferred = it }
                    }
                    else -> showImportUnavailable(candidate.origin.value)
                }
            }
        } catch (_: Exception) {
            showImportUnavailable(prepared.candidate.origin.value)
        } finally {
            if (!transferred) owner.release()
        }
        return transferred
    }

    private fun startImportedPairing(continuation: LinkImportHandoff.PairingLaunch): Boolean {
        val intent = when (continuation.route) {
            is LinkImportHandoff.PairingRoute.Add -> ServerPairingActivity.importedAddIntent(this, continuation)
            is LinkImportHandoff.PairingRoute.Repair -> ServerPairingActivity.importedRepairIntent(this, continuation)
        }
        rememberPairingLaunch(continuation.route.navigationRevision)
        importPairingParent = true
        return try {
            startActivityForResult(intent, REQUEST_SERVER_PAIRING)
            true
        } catch (_: Exception) {
            importPairingParent = false
            pendingPairingNavigationRevision = null
            pendingPairingLaunchEpoch = null
            LinkImportHandoff.removePairingContinuation(continuation.ticketId)
            false
        }
    }

    private fun showImportUnavailable(origin: String) {
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.server_setup_unavailable)
            .setMessage(getString(R.string.server_setup_pending, origin))
            .setPositiveButton(android.R.string.ok, null).show()
    }

    /** Confirmed imports address their captured saved owner directly, without consulting this dashboard's owner. */
    private fun openImportedSavedTarget(owner: LinkImportOwner, target: CollieDeepLink) {
        val serverId = owner.serverId ?: return
        val incarnation = owner.credentialIncarnationId ?: return
        fun launch(intent: Intent, address: NavigationTarget) {
            if (!owner.current(application as CollieApplication, taskId)) return
            startActivity(ServerNavigationEnvelope(serverId, address, incarnation).putOn(intent))
        }
        when (target) {
            is CollieDeepLink.Home -> launch(Intent(this, DashboardActivity::class.java), NavigationTarget(NavigationTargetKind.SERVER_HOME, target.scope))
            is CollieDeepLink.Pack -> launch(Intent(this, PackActivity::class.java), NavigationTarget(NavigationTargetKind.CREW, target.scope.copy(viewAll = false)))
            is CollieDeepLink.Settings -> launch(
                if (target.updates) Intent(this, UpdatesActivity::class.java) else SettingsActivity.intent(this, focusDevices = target.focusDevices),
                NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, target.scope.copy(viewAll = false)),
            )
            is CollieDeepLink.Pane -> {
                val address = PaneAddress(target.scope, target.paneId)
                launch(Intent(this, PaneActivity::class.java).putExtra(PaneActivity.EXTRA_TITLE, target.paneId),
                    NavigationTarget(NavigationTargetKind.PANE, target.scope, subjectId = target.paneId))
                if (target.history) launch(HistoryActivity.intent(this, address, target.paneId, null),
                    NavigationTarget(NavigationTargetKind.HISTORY, target.scope, subjectId = target.paneId))
            }
            is CollieDeepLink.Space -> launch(SpaceActivity.intent(this, WorkspaceSummary(
                workspaceId = target.workspaceId, number = 0, label = target.workspaceId, focused = false,
                activeTabId = "", tabCount = 0, paneCount = 0, host = target.scope.host,
            ), target.scope.session), NavigationTarget(NavigationTargetKind.WORKSPACE, target.scope.copy(viewAll = false), workspaceId = target.workspaceId))
        }
    }

    private fun showPanePinAction(pane: PaneSummary) {
        val state = viewModel.state.value
        val actor = state.originalReadContext ?: return
        val herd = state.snapshot?.let { it.agents + it.shellPanes } ?: return
        if (state.savedCopy != null || !actor.connection.isPaired || !repository.isCurrent(actor)) return
        val displayed = herd.singleOrNull { it.paneId == pane.paneId && it.host == pane.host &&
            it.session == pane.session && it.workspaceLabel == pane.workspaceLabel && it.workspaceId == pane.workspaceId } ?: return
        val pinned = panePins.isPinned(displayed, actor, repository::isCurrent)
        val dialog = CollieBottomSheetDialog(this, getString(R.string.pane_actions))
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(sheetActionButton(getString(if (pinned) R.string.pane_unpin else R.string.pane_pin)) {
            val fresh = viewModel.state.value
            val freshHerd = fresh.snapshot?.let { it.agents + it.shellPanes } ?: return@sheetActionButton
            if (fresh.savedCopy != null || !repository.isCurrent(actor)) return@sheetActionButton
            val current = freshHerd.singleOrNull { it.paneId == displayed.paneId && it.host == displayed.host &&
                it.session == displayed.session && it.workspaceLabel == displayed.workspaceLabel &&
                it.workspaceId == displayed.workspaceId } ?: return@sheetActionButton
            if (panePins.setPinned(current, !pinned, freshHerd, actor, repository::isCurrent)) {
                dialog.dismiss()
                render(viewModel.state.value)
            }
        })
        dialog.setSheetContent(content)
        dialog.show()
    }





    override fun onDestroy() {
        serverPicker?.close()
        serverPicker = null
        serverHeaderObserver?.close()
        serverHeaderObserver = null
        authorityRegistration?.close()
        super.onDestroy()
    }

    private fun openServerPicker() {
        if (isFinishing || isDestroyed) return
        serverPicker?.close()
        val app = application as CollieApplication
        val container = app.container
        if (!container.savedServerManagementEnabled) return
        val registry = container.serverRegistry
        val navigation = container.dashboardNavigation
        val controller = DashboardSelectionController(navigation, registry)
        serverPicker = ServerPickerManagement(
            context = this,
            registry = registry,
            observeSelection = { observer ->
                navigation.observe { current ->
                    current.selection?.let { observer(PickerSelectionSnapshot(it, current.revision)) }
                }
            },
            onSelectionRequested = { expectedRevision, selection ->
                java.util.concurrent.CompletableFuture.supplyAsync {
                    when (val result = controller.select(expectedRevision, selection)) {
                        is NavigationMutationResult.Committed -> PickerSelectionCommit.Committed(
                            result.capture.selection ?: selection, result.capture.revision,
                        )
                        is NavigationMutationResult.Conflict -> PickerSelectionCommit.Failed
                    }
                }
            },
            onSelectionCommitted = ::openSelectedDashboard,
            onAddServerRequested = { originalNavigationRevision ->
                launchPairing(ServerPairingActivity.addIntent(this, originalNavigationRevision), originalNavigationRevision)
            },
            onRepairServerRequested = { record, originalNavigationRevision ->
                launchPairing(createRepairPairingIntent(record, originalNavigationRevision), originalNavigationRevision)
            },
            canMove = { expected, desired, _ -> expected.size == desired.size && expected.toSet() == desired.toSet() },
            onMoveRequested = { expected, desired, revision -> registry.reorder(revision, desired) },
            readPendingRemovals = { container.serverRemovalCoordinator.pending() },
            onRemovalConfirmed = { original, originalNavigationRevision ->
                java.util.concurrent.CompletableFuture.supplyAsync {
                    ServerRemovalUiOutcome(container.serverRemovalCoordinator.remove(original, originalNavigationRevision))
                }
            },
            onRemovalRetry = { operationId ->
                java.util.concurrent.CompletableFuture.supplyAsync {
                    ServerRemovalUiOutcome(container.serverRemovalCoordinator.retry(operationId))
                }
            },
            onRemovalPublished = removalPublished@{ outcome ->
                val removed = when (val result = outcome.retirement) {
                    is SavedServerRemovalResult.Completed -> result.status.serverId
                    is SavedServerRemovalResult.Pending -> result.status.serverId
                    else -> return@removalPublished
                }
                if (!::viewModel.isInitialized || destination.serverId != removed || isFinishing || isDestroyed)
                    return@removalPublished
                // A repair receipt shares the saved ID with its successor. Only actual row absence
                // leaves the old screen; neither an unreadable registry nor cleanup status suffices.
                val absent = runCatching { registry.find(removed) == null }.getOrDefault(false)
                if (!absent) return@removalPublished
                startActivity(Intent(this, DashboardActivity::class.java).putExtra(EXTRA_LOCAL_HOME, true))
                finish()
            },
        ).also { it.showPicker() }
    }

    private fun openSelectedDashboard(selection: DashboardSelection, committedRevision: Long) {
        if (isFinishing || isDestroyed) return
        val app = application as CollieApplication
        val container = app.container
        val currentNavigation = runCatching { container.dashboardNavigation.capture() }.getOrNull() ?: return
        if (currentNavigation.revision != committedRevision || currentNavigation.selection != selection) return
        val next = Intent(this, DashboardActivity::class.java)
        when (selection) {
            DashboardSelection.AllServers -> Unit // The real overview is not available yet; startup shows its explicit unavailable surface.
            is DashboardSelection.OneServer -> {
                val record = runCatching { container.serverRegistry.find(selection.serverId) }.getOrNull()
                if (record == null) {
                    startActivity(Intent(this, DashboardActivity::class.java).putExtra(EXTRA_LOCAL_HOME, true))
                    finish()
                    return
                }
                ServerNavigationEnvelope(
                    serverId = selection.serverId,
                    target = NavigationTarget(NavigationTargetKind.SERVER_HOME, currentNavigation.scopes[selection.serverId] ?: Scope()),
                    expectedCredentialIncarnation = record.credentialIncarnationId,
                    dashboardReturn = DashboardReturn(selection, 0),
                ).putOn(next)
            }
        }
        startActivity(next)
        finish()
    }

    @Deprecated("Activity result remains the 028 host's return seam until result launchers are normalized.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SERVER_PAIRING) return
        if (resultCode != RESULT_OK) {
            pendingPairingNavigationRevision = null
            pendingPairingLaunchEpoch = null
            if (importPairingParent) finish()
            importPairingParent = false
            return
        }
        val originalNavigationRevision = pendingPairingNavigationRevision
        val openerEpoch = pendingPairingLaunchEpoch
        pendingPairingNavigationRevision = null
        pendingPairingLaunchEpoch = null
        val result = ServerPairingActivity.parseResult(data) ?: run {
            if (importPairingParent) finish()
            importPairingParent = false
            return
        }
        when (result.kind) {
            ServerPairingActivity.RESULT_OPEN_SERVER -> {
                importPairingParent = false
                openServerDestination(result.serverId)
            }
            ServerPairingActivity.RESULT_SAVED_SERVER -> {
                fun rejectImportParent() {
                    if (importPairingParent) finish()
                    importPairingParent = false
                }
                val expectedTapRevision = originalNavigationRevision ?: return rejectImportParent()
                if (openerEpoch == null || openerEpoch <= 0L || openerEpoch != pairingLaunchEpoch) return rejectImportParent()
                val receipt = result.navigationReceipt ?: return rejectImportParent()
                if (receipt.expectedNavigationRevision != expectedTapRevision) return rejectImportParent()
                val app = application as CollieApplication
                val navigation = runCatching { app.container.dashboardNavigation.capture() }.getOrNull() ?: return rejectImportParent()
                if (navigation.revision != receipt.committedNavigationRevision || navigation.selection != receipt.selection) return rejectImportParent()
                val incarnation = result.credentialIncarnation ?: return rejectImportParent()
                val record = runCatching { app.container.serverRegistry.find(result.serverId) }.getOrNull() ?: return rejectImportParent()
                if (record.serverId != result.serverId || record.credentialIncarnationId != incarnation ||
                    record.activeConnection == null) return rejectImportParent()
                if (receipt.selection is DashboardSelection.OneServer && receipt.selection.serverId != result.serverId) return rejectImportParent()
                importPairingParent = false
                openCommittedPairingSelection(receipt.selection, receipt.committedNavigationRevision, result.serverId, incarnation)
            }
        }
    }

    private fun rememberPairingLaunch(originalNavigationRevision: Long) {
        require(originalNavigationRevision >= 1)
        pairingLaunchEpoch = Math.addExact(pairingLaunchEpoch, 1L)
        pendingPairingNavigationRevision = originalNavigationRevision
        pendingPairingLaunchEpoch = pairingLaunchEpoch
    }

    private fun launchPairing(intent: Intent, originalNavigationRevision: Long) {
        rememberPairingLaunch(originalNavigationRevision)
        try {
            startActivityForResult(intent, REQUEST_SERVER_PAIRING)
        } catch (failure: Exception) {
            pendingPairingNavigationRevision = null
            pendingPairingLaunchEpoch = null
            throw failure
        }
    }

    /** Keep the repair authority fence from the displayed row; never recapture after the tap. */
    internal fun createRepairPairingIntent(record: com.lateapex.collie.data.ServerRegistryRecord,
        originalNavigationRevision: Long): Intent = ServerPairingActivity.repairIntent(
        this,
        record.serverId,
        originalNavigationRevision,
        record.credentialRevision,
        record.credentialIncarnationId,
    )

    private fun openServerDestination(serverId: ServerId) {
        if (isFinishing || isDestroyed) return
        val app = application as CollieApplication
        val container = app.container
        val record = runCatching { container.serverRegistry.find(serverId) }.getOrNull() ?: return
        val navigation = runCatching { container.dashboardNavigation.capture() }.getOrNull() ?: return
        val next = Intent(this, DashboardActivity::class.java)
        ServerNavigationEnvelope(
            serverId = serverId,
            target = NavigationTarget(NavigationTargetKind.SERVER_HOME, navigation.scopes[serverId] ?: Scope()),
            expectedCredentialIncarnation = record.credentialIncarnationId,
            dashboardReturn = DashboardReturn(navigation.selection ?: DashboardSelection.AllServers, 0),
        ).putOn(next)
        startActivity(next)
        finish()
    }

    private fun openCommittedPairingSelection(
        selection: DashboardSelection,
        committedRevision: Long,
        savedServerId: ServerId,
        credentialIncarnation: String,
    ) {
        if (isFinishing || isDestroyed) return
        val container = (application as CollieApplication).container
        val navigation = runCatching { container.dashboardNavigation.capture() }.getOrNull() ?: return
        if (navigation.revision != committedRevision || navigation.selection != selection) return
        if (selection == DashboardSelection.AllServers) {
            openSelectedDashboard(selection, committedRevision)
            return
        }
        if (selection != DashboardSelection.OneServer(savedServerId)) return
        val current = runCatching { container.serverRegistry.find(savedServerId) }.getOrNull() ?: return
        if (current.credentialIncarnationId != credentialIncarnation || current.activeConnection == null) return
        val next = Intent(this, DashboardActivity::class.java)
        ServerNavigationEnvelope(
            serverId = savedServerId,
            target = NavigationTarget(NavigationTargetKind.SERVER_HOME, navigation.scopes[savedServerId] ?: Scope()),
            expectedCredentialIncarnation = credentialIncarnation,
            dashboardReturn = DashboardReturn(selection, 0),
        ).putOn(next)
        startActivity(next)
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_IMPORT_PAIRING_PARENT, importPairingParent)
        pendingPairingNavigationRevision?.let { outState.putLong(STATE_PAIRING_NAVIGATION_REVISION, it) }
        outState.putLong(STATE_PAIRING_LAUNCH_EPOCH, pairingLaunchEpoch)
        pendingPairingLaunchEpoch?.let { outState.putLong(STATE_PAIRING_PENDING_EPOCH, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        if (!::viewModel.isInitialized) return
        visible = true
        connectionHealth.markWake(System.currentTimeMillis())
        when {
            idlePaused -> beginCatchUp()
            catchingUp -> {
                shellHandler.postDelayed(catchUpCap, CATCH_UP_CAP_MS)
                viewModel.startPolling(refreshBridge = false)
            }
            else -> viewModel.startPolling()
        }
        noteInteraction()
        renderShell(viewModel.state.value)
    }

    override fun onStop() {
        serverPicker?.close()
        serverPicker = null
        if (!::viewModel.isInitialized) {
            super.onStop()
            return
        }
        visible = false
        shellHandler.removeCallbacks(shellTick)
        shellHandler.removeCallbacks(idleTick)
        shellHandler.removeCallbacks(catchUpCap)
        viewModel.stopPolling()
        super.onStop()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) noteInteraction()
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) noteInteraction()
        return super.dispatchKeyEvent(event)
    }

    private fun rememberSavedText(view: android.view.View) {
        if (view is android.widget.TextView) savedTextCopies[view] = Unit
        if (view is android.view.ViewGroup) for (index in 0 until view.childCount) rememberSavedText(view.getChildAt(index))
    }

    private fun render(state: MainUiState) = with(binding) {
        if (state.dashboardScopeSaveFailed && !scopeSaveFailureShown) {
            android.widget.Toast.makeText(this@DashboardActivity, R.string.ms029_scope_save_failed, android.widget.Toast.LENGTH_LONG).show()
        }
        scopeSaveFailureShown = state.dashboardScopeSaveFailed
        if (renderedSavedVersion != null && renderedSavedVersion != state.savedCopyVersion) {
            savedTextCopies.keys.toList().forEach { it.text = "" }
            savedTextCopies.clear()
            // AsyncListDiffer's null fast path removes its old sensitive list synchronously.
            adapter.submitList(null)
        }
        renderedContext = if (state.savedCopy != null) null else state.originalReadContext ?: renderedContext
        latestShellState = state
        setupPanel.visibility = if (state.configured && !state.pairingRequired) View.GONE else View.VISIBLE
        dashboardPanel.visibility = if (state.configured && !state.pairingRequired) View.VISIBLE else View.GONE
        savedPairingReviewButton.isEnabled = !state.loading
        swipeRefresh.isRefreshing = state.refreshing
        adapter.submitList(
            state.snapshot?.let { snapshot ->
                DashboardModel.items(
                    snapshot = snapshot,
                    pinned = state.originalReadContext?.let { panePins.matcher(it, repository::isCurrent) } ?: { false },
                    scope = viewModel.currentScope,
                    stale = state.error != null,
                    build = getString(R.string.build_stamp, BuildConfig.VERSION_NAME),
                    recentOpen = nativePreferences.dashboardRecentOpen,
                    recentNewest = nativePreferences.dashboardRecentNewest,
                    spacesOpen = nativePreferences.dashboardSpacesOpen
                        ?: (snapshot.workspaces.size <= COLLAPSE_THRESHOLD),
                    spaceQuery = spaceQuery,
                    creatingSpace = structuralBusy,
                    structuralProgressRes = structuralProgressRes,
                    canCreateSpace = state.writeAuthorized && (
                        state.mux?.supports("createSpace") != false ||
                            state.mux?.supports("createWorktree") != false &&
                            snapshot.workspaces.any(::isEligibleWorktreeRoot)
                        ),
                    createSpaceNote = state.mux?.takeIf { !it.supports("createSpace") }
                        ?.notes
                        ?.get("createSpace")
                        .orEmpty(),
                    launchers = state.launchers?.items?.filter { it.available }?.map { item ->
                        Launcher(
                            command = item.command ?: item.harness ?: "shell",
                            label = item.label,
                            cwd = item.cwd,
                            harness = item.harness,
                            noPrompts = item.noPrompts,
                            target = item.start,
                        )
                    } ?: state.launchers?.launchers.orEmpty(),
                    launcherHome = state.launchers?.home.orEmpty(),
                    writesEnabled = state.writeAuthorized,
                    launchOpen = nativePreferences.dashboardLaunchOpen
                        ?: ((state.launchers?.items?.count { it.available } ?: state.launchers?.launchers.orEmpty().size) <= COLLAPSE_THRESHOLD),
                    launching = activeLaunchingCommands(),
                )
            }.orEmpty(),
        )
        dashboardProgress.visibility = if (state.loading && state.snapshot == null) View.VISIBLE else View.GONE
        val muxTitle = state.muxName?.let { getString(R.string.header_on, it) }
        val freshness = TopologyStatus.describe(state.mux, state.lastSuccessAt, System.currentTimeMillis())
        val routeTitle = destination.ownerDisplayName
        headerStatus.text = listOfNotNull(routeTitle, muxTitle, freshness).joinToString(" · ")
        headerStatus.contentDescription = listOfNotNull(routeTitle, muxTitle, freshness).joinToString(". ")
        renderedSavedVersion = state.savedCopyVersion
        state.savedCopyVersion?.let { original ->
            paneList.post {
                if (renderedSavedVersion == original) rememberSavedText(paneList)
            }
        }
        dashboardReadOnlyBanner.isVisible = state.configured && !state.writeAuthorized
        if (dashboardReadOnlyBanner.isVisible) {
            // Offline is not "unauthorised": until a snapshot has answered, the device's standing is
            // simply unknown, and the banner must say so rather than accuse the pairing.
            dashboardReadOnlyBanner.setText(
                when {
                    !state.paired -> R.string.read_only_not_paired
                    state.snapshot == null && (state.snapshotFailed || state.error != null) -> R.string.read_only_unreachable
                    else -> R.string.read_only_device_unauthorised
                },
            )
            dashboardReadOnlyBanner.setOnClickListener(
                if (state.paired) null else View.OnClickListener {
                    startActivity(destination.putOn(SettingsActivity.intent(this@DashboardActivity, focusDevices = true),
                        NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, viewModel.currentScope)))
                },
            )
            dashboardReadOnlyBanner.isClickable = !state.paired
            state.savedCopy?.let { copy ->
                dashboardReadOnlyBanner.text = savedCopyCaption(copy)
                dashboardReadOnlyBanner.contentDescription = savedCopyCaption(copy)
                dashboardReadOnlyBanner.minimumHeight = dp(48)
                dashboardReadOnlyBanner.setOnClickListener { viewModel.refresh() }
                dashboardReadOnlyBanner.isClickable = true
            }
        }
        renderScopeSwitchers(state)
        errorText.text = state.error.orEmpty()
        errorText.visibility = if (state.error == null) View.GONE else View.VISIBLE
        val unresolvedIntent = state.unknownLaunchIntents.firstOrNull()
        val dashboardNotice = state.refreshNotice ?: state.error.takeUnless { state.snapshotFailed || state.authError }
        if (dashboardNotice == null && unresolvedIntent != null) {
            dashboardErrorText.setText(R.string.launch_outcome_unknown_notice)
            dashboardErrorText.visibility = View.VISIBLE
            dashboardErrorText.isClickable = true
            dashboardErrorText.setOnClickListener { showUnknownLaunchIntent(unresolvedIntent) }
        } else {
            dashboardErrorText.text = dashboardNotice.orEmpty()
            dashboardErrorText.visibility = if (dashboardNotice == null) View.GONE else View.VISIBLE
            dashboardErrorText.isClickable = false
            dashboardErrorText.setOnClickListener(null)
        }
        if (catchingUp && state.requestSettled > catchUpSettledBaseline) finishCatchUp()
        renderShell(state)
        if (state.configured && !state.pairingRequired && visible && !idlePaused && !catchingUp) armIdlePause()
    }

    private fun renderShell(state: MainUiState) {
        latestShellState = state
        state.lastSuccessAt?.takeIf { it != lastHealthStamp }?.let {
            lastHealthStamp = it
            connectionHealth.markLive(it)
        }
        renderConnectionBanner(state)
        renderIdleCover()
    }

    private fun renderConnectionBanner(state: MainUiState) = with(binding) {
        shellHandler.removeCallbacks(shellTick)
        val now = System.currentTimeMillis()
        val view = connectionHealth.view(
            DashboardConnectionInput(
                configured = state.configured && !state.pairingRequired,
                snapshot = state.snapshot,
                snapshotFailed = state.snapshotFailed,
                authError = state.authError,
                requestStartedAt = state.requestStartedAt,
            ),
            now,
        )
        dashboardConnectionBanner.isVisible = view.tone != DashboardConnectionTone.SILENT
        if (dashboardConnectionBanner.isVisible) {
            val base = when (view.tone) {
                DashboardConnectionTone.AUTH -> getString(R.string.dashboard_connection_auth)
                DashboardConnectionTone.AMBER -> getString(R.string.dashboard_connection_reconnecting)
                DashboardConnectionTone.GREEN -> getString(R.string.dashboard_connection_connected)
                DashboardConnectionTone.RED -> getString(
                    if (view.cause == DashboardConnectionCause.HERDR_DOWN) {
                        R.string.dashboard_connection_herdr_down
                    } else {
                        R.string.dashboard_connection_cant_reach
                    },
                )
                DashboardConnectionTone.SILENT -> ""
            }
            dashboardConnectionText.text = if (
                view.tone == DashboardConnectionTone.RED && state.lastSuccessAt != null
            ) {
                getString(
                    R.string.dashboard_connection_last_seen,
                    base,
                    DateFormat.getTimeFormat(this@DashboardActivity).format(state.lastSuccessAt),
                )
            } else base
            val actionable = view.tone == DashboardConnectionTone.RED || view.tone == DashboardConnectionTone.AUTH
            dashboardConnectionRetry.isVisible = actionable
            dashboardConnectionReload.isVisible = actionable
            dashboardConnectionRetry.setText(
                if (view.tone == DashboardConnectionTone.AUTH) {
                    R.string.dashboard_connection_sign_in
                } else {
                    R.string.dashboard_connection_retry
                },
            )
            dashboardConnectionBanner.setBackgroundResource(
                when (view.tone) {
                    DashboardConnectionTone.RED, DashboardConnectionTone.AUTH -> R.drawable.bg_dashboard_shell_blocked
                    DashboardConnectionTone.GREEN -> R.drawable.bg_dashboard_shell_done
                    else -> R.drawable.bg_dashboard_shell_working
                },
            )
            dashboardConnectionIcon.setImageResource(
                when (view.tone) {
                    DashboardConnectionTone.RED, DashboardConnectionTone.AUTH -> R.drawable.ic_dashboard_warning
                    DashboardConnectionTone.GREEN -> R.drawable.ic_dashboard_connected
                    else -> R.drawable.ic_dashboard_plug
                },
            )
            dashboardConnectionBanner.accessibilityLiveRegion = if (
                view.tone == DashboardConnectionTone.RED || view.tone == DashboardConnectionTone.AUTH
            ) View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE else View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        view.nextUpdateAt?.let { next ->
            shellHandler.postDelayed(shellTick, (next - now).coerceAtLeast(1L))
        }
    }

    private fun noteInteraction() {
        if (!visible || idlePaused || catchingUp || !latestShellState.configured) return
        idleDeadline = System.currentTimeMillis() + IDLE_MS
        armIdlePause()
    }

    private fun armIdlePause() {
        if (!visible || idlePaused || catchingUp || !latestShellState.configured) return
        if (idleDeadline == 0L) idleDeadline = System.currentTimeMillis() + IDLE_MS
        shellHandler.removeCallbacks(idleTick)
        shellHandler.postDelayed(idleTick, (idleDeadline - System.currentTimeMillis()).coerceAtLeast(1L))
    }

    private fun enterIdlePause() {
        if (!visible || idlePaused || catchingUp || System.currentTimeMillis() < idleDeadline) {
            armIdlePause()
            return
        }
        idlePaused = true
        viewModel.stopPolling()
        renderIdleCover()
    }

    private fun beginCatchUp() {
        if (!visible) return
        idlePaused = false
        catchingUp = true
        catchUpSettledBaseline = viewModel.state.value.requestSettled
        shellHandler.removeCallbacks(catchUpCap)
        shellHandler.postDelayed(catchUpCap, CATCH_UP_CAP_MS)
        renderIdleCover()
        viewModel.startPolling(refreshBridge = false)
    }

    private fun finishCatchUp() {
        if (!catchingUp) return
        catchingUp = false
        shellHandler.removeCallbacks(catchUpCap)
        idleDeadline = System.currentTimeMillis() + IDLE_MS
        renderIdleCover()
        armIdlePause()
    }

    private fun renderIdleCover() = with(binding) {
        val covered = idlePaused || catchingUp
        dashboardIdleCover.isVisible = covered
        dashboardPanel.importantForAccessibility = if (covered) {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        dashboardIdleTitle.setText(
            if (catchingUp) R.string.dashboard_idle_catching_title else R.string.dashboard_idle_paused_title,
        )
        dashboardIdleBody.setText(
            if (catchingUp) R.string.dashboard_idle_catching_body else R.string.dashboard_idle_paused_body,
        )
        dashboardIdleProgress.isVisible = catchingUp
        dashboardIdleResume.isVisible = !catchingUp
        dashboardIdleCover.contentDescription = getString(R.string.dashboard_idle_dialog)
        if (covered) dashboardIdleCover.requestFocus()
    }

    private fun openProxySignIn() {
        if (viewModel.state.value.origin == null) return
        startActivity(destination.putOn(Intent(this, ProxySignInActivity::class.java),
            NavigationTarget(NavigationTargetKind.SERVER_SETTINGS, viewModel.currentScope)))
    }

    private fun renderScopeSwitchers(state: MainUiState) = with(binding) {
        val snapshot = state.snapshot
        val scope = viewModel.currentScope
        val servers = snapshot?.servers.orEmpty()
        val lead = servers.firstOrNull(ServerSummary::isLead)
        val currentServer = if (scope.host == null) lead else servers.firstOrNull { it.id == scope.host }
        hostSwitcher.isVisible = DashboardHostHealthModel.shouldShowSwitcher(servers, scope.host)
        hostSwitcher.text = currentServer?.name?.ifBlank { currentServer.id } ?: scope.host.orEmpty()
        hostSwitcher.contentDescription = getString(
            R.string.dashboard_host_switcher_named,
            hostSwitcher.text,
        )

        val sessions = sessionsForCurrentHost(snapshot?.sessions.orEmpty(), servers, scope.host)
        val currentSession = if (scope.viewAll) {
            getString(R.string.dashboard_all_sessions)
        } else {
            scope.session ?: sessions.firstOrNull(SessionSummary::isPrimary)?.name.orEmpty()
        }
        sessionSwitcher.isVisible = sessions.count(SessionSummary::reachable) > 1 || scope.session != null || scope.viewAll
        sessionSwitcher.text = currentSession
        sessionSwitcher.contentDescription = getString(
            R.string.dashboard_session_switcher_named,
            currentSession,
        )
    }

    private fun showHostSwitcher() {
        val snapshot = viewModel.state.value.snapshot ?: return
        val servers = snapshot.servers.orEmpty()
        if (servers.isEmpty()) return
        val current = viewModel.currentScope.host
        val leadId = servers.firstOrNull(ServerSummary::isLead)?.id
        val counts = snapshot.agents.groupBy { it.host ?: leadId.orEmpty() }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        servers.forEach { server ->
            val panes = counts[server.id].orEmpty()
            val health = DashboardHostHealthModel.from(server, snapshot)
            val lastSeen = if (health.lastSeenAt > 0L) {
                getString(
                    R.string.dashboard_host_last_seen,
                    DashboardModel.compactAge(health.lastSeenAt, snapshot.ts)?.resolve(binding.root).orEmpty(),
                )
            } else {
                getString(R.string.dashboard_host_never_seen)
            }
            val summary = buildList {
                if (server.isLead) add(getString(R.string.dashboard_host_lead))
                if (health.incompatible) {
                    add(getString(R.string.dashboard_host_incompatible))
                } else if (health.state != DashboardHostState.LIVE) {
                    add(
                        if (health.writable) lastSeen else getString(
                            R.string.dashboard_host_unreachable_last_seen,
                            lastSeen,
                        ),
                    )
                }
                panes.count { it.status == com.lateapex.collie.network.AgentStatus.BLOCKED }.takeIf { it > 0 }
                    ?.let { add(getString(R.string.dashboard_needs_count, it)) }
                panes.count { it.status == com.lateapex.collie.network.AgentStatus.WORKING }.takeIf { it > 0 }
                    ?.let { add(getString(R.string.dashboard_working_count, it)) }
            }.joinToString(" · ")
            val secondary = SpannableStringBuilder(summary)
            health.protocolDetail?.takeIf { health.incompatible && it.isNotBlank() }?.let { detail ->
                if (secondary.isNotEmpty()) secondary.append('\n')
                val start = secondary.length
                secondary.append(detail)
                secondary.setSpan(
                    TypefaceSpan("monospace"),
                    start,
                    secondary.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            list.addView(scopeRow(
                title = server.name.ifBlank { server.id },
                secondary = secondary,
                active = if (current == null) server.isLead else current == server.id,
                enabled = true,
                dimmed = !health.writable,
                tint = HostPalette.slot(servers, server.id)?.let(HostPalette::resource)
                    ?: R.color.collie_muted,
            ) {
                viewModel.selectScope(Scope(
                    host = if (server.isLead) null else server.id,
                    session = viewModel.currentScope.session,
                ))
            })
        }
        list.addView(scopeRow(
            title = getString(R.string.dashboard_pack_details),
            secondary = "",
            active = false,
            enabled = true,
            tint = R.color.collie_muted,
        ) { startActivity(destination.putOn(Intent(this, PackActivity::class.java),
            NavigationTarget(NavigationTargetKind.CREW, viewModel.currentScope))) })
        CollieBottomSheetDialog(this, getString(R.string.dashboard_hosts_title)).apply {
            setSheetContent(list)
            list.tag = this
            show()
            bindSheetDismissOnSelection(list, this)
        }
    }

    private fun showSessionSwitcher() {
        val snapshot = viewModel.state.value.snapshot ?: return
        val scope = viewModel.currentScope
        val sessions = sessionsForCurrentHost(snapshot.sessions, snapshot.servers.orEmpty(), scope.host)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(scopeRow(
            title = getString(R.string.dashboard_all_sessions),
            secondary = getString(R.string.dashboard_all_sessions_description),
            active = scope.viewAll,
            enabled = true,
            tint = R.color.collie_muted,
        ) { viewModel.selectScope(Scope(host = scope.host, viewAll = true)) })
        sessions.forEach { session ->
            val secondary = buildList {
                if (session.isPrimary) add(getString(R.string.dashboard_primary_session))
                if (!session.reachable) add(getString(R.string.dashboard_unreachable))
                if (session.blocked > 0) add(getString(R.string.dashboard_needs_count, session.blocked))
                if (session.working > 0) add(getString(R.string.dashboard_working_count, session.working))
            }.joinToString(" · ")
            list.addView(scopeRow(
                title = session.name,
                secondary = secondary,
                active = !scope.viewAll && if (scope.session == null) session.isPrimary else scope.session == session.name,
                enabled = session.reachable,
                tint = R.color.collie_muted,
            ) {
                viewModel.selectScope(Scope(
                    host = scope.host,
                    session = if (session.isPrimary) null else session.name,
                ))
            })
        }
        CollieBottomSheetDialog(this, getString(R.string.dashboard_sessions_title)).apply {
            setSheetContent(list)
            show()
            bindSheetDismissOnSelection(list, this)
        }
    }

    private fun bindSheetDismissOnSelection(list: ViewGroup, dialog: CollieBottomSheetDialog) {
        for (index in 0 until list.childCount) {
            val row = list.getChildAt(index)
            val listener = row.hasOnClickListeners()
            if (!listener) continue
            row.setOnClickListener {
                (row.tag as? (() -> Unit))?.invoke()
                dialog.dismiss()
            }
        }
    }

    private fun scopeRow(
        title: String,
        secondary: CharSequence,
        active: Boolean,
        enabled: Boolean,
        dimmed: Boolean = false,
        @androidx.annotation.ColorRes tint: Int,
        action: () -> Unit,
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(52)
        alpha = if (enabled && !dimmed) 1f else 0.5f
        isEnabled = enabled
        isSelected = active
        ViewCompat.setStateDescription(
            this,
            getString(R.string.dashboard_scope_current).takeIf { active },
        )
        addView(View(this@DashboardActivity).apply {
            setBackgroundColor(ContextCompat.getColor(this@DashboardActivity, if (active) R.color.collie_primary else android.R.color.transparent))
        }, LinearLayout.LayoutParams(dp(2), ViewGroup.LayoutParams.MATCH_PARENT))
        addView(TextView(this@DashboardActivity).apply {
            text = "●"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, tint))
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(32), dp(44)))
        addView(LinearLayout(this@DashboardActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(8), dp(12), dp(8))
            addView(TextView(this@DashboardActivity).apply {
                text = title
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            })
            if (secondary.isNotEmpty()) addView(TextView(this@DashboardActivity).apply {
                text = secondary
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
            })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tag = action
        contentDescription = listOf(title, secondary.toString()).filter(String::isNotBlank).joinToString(". ")
        setOnClickListener { if (enabled) action() }
        applyAppTypeface()
    }

    private fun sessionsForCurrentHost(
        sessions: List<SessionSummary>,
        servers: List<ServerSummary>,
        host: String?,
    ): List<SessionSummary> {
        val key = host ?: servers.firstOrNull(ServerSummary::isLead)?.id
        return sessions.filter { it.host == null || it.host == key }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun openPane(pane: PaneSummary) {
        val tabLabel = pane.tabLabel?.takeIf(String::isNotBlank)
            ?: viewModel.state.value.snapshot?.tabs?.firstOrNull { tab ->
                tab.tabId == pane.tabId && tab.workspaceId == pane.workspaceId &&
                    (tab.host == null || tab.host == pane.host)
            }?.label?.takeIf(String::isNotBlank)
        val defaultTitle = listOfNotNull(
            pane.workspaceLabel.takeIf(String::isNotBlank),
            tabLabel,
        ).joinToString(" › ").ifBlank { pane.workspaceId }
        val displayTitle = listOf(pane.paneLabel, pane.sessionName, defaultTitle)
            .firstNotNullOfOrNull { title -> displayAgentTitle(pane.agent, title) }
            ?: defaultTitle
        startActivity(destination.putOn(Intent(this, PaneActivity::class.java).apply {
            putExtra(PaneActivity.EXTRA_PANE_ID, pane.paneId)
            putExtra(PaneActivity.EXTRA_HOST, pane.host)
            putExtra(PaneActivity.EXTRA_SESSION, pane.session)
            putExtra(PaneActivity.EXTRA_TITLE, displayTitle)
            putExtra(PaneActivity.EXTRA_META, getString(R.string.pane_meta, pane.agent, pane.workspaceLabel))
            putExtra(PaneActivity.EXTRA_AGENT, pane.agent)
            putExtra(PaneActivity.EXTRA_CWD, pane.cwd)
            putExtra(PaneActivity.EXTRA_TAB_LABEL, tabLabel)
            putExtra(PaneActivity.EXTRA_STATUS, pane.status.name.lowercase(Locale.ROOT))
        }, NavigationTarget(NavigationTargetKind.PANE, Scope(pane.host, pane.session), subjectId = pane.paneId)))
    }

    private fun openSpace(workspace: WorkspaceSummary) {
        startActivity(
            destination.putOn(SpaceActivity.intent(
                this,
                workspace,
                DashboardNavigationModel.spaceSession(viewModel.currentScope),
            ), NavigationTarget(NavigationTargetKind.WORKSPACE,
                Scope(workspace.host ?: viewModel.currentScope.host, DashboardNavigationModel.spaceSession(viewModel.currentScope)), workspaceId = workspace.workspaceId)),
        )
    }

    private fun showChangesWorkspacePicker() {
        val snapshot = viewModel.state.value.snapshot ?: return
        val workspaces = snapshot.workspaces.sortedWith(compareBy<WorkspaceSummary>({ it.host.orEmpty() }, { it.number }))
        if (workspaces.isEmpty()) {
            android.widget.Toast.makeText(this, R.string.changes_no_workspaces_dashboard, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.changes_choose_workspace)
            .setItems(workspaces.map { it.label }.toTypedArray()) { _, index ->
                val workspace = workspaces.getOrNull(index) ?: return@setItems
                val selectedScope = viewModel.currentScope.copy(host = workspace.host ?: viewModel.currentScope.host)
                startActivity(destination.putOn(
                    ChangesActivity.intentForWorkspace(this, workspace.workspaceId, selectedScope, workspace.label),
                    NavigationTarget(NavigationTargetKind.CHANGES, selectedScope, workspaceId = workspace.workspaceId),
                ))
            }
            .setNegativeButton(R.string.pane_action_cancel, null)
            .show()
    }

    private fun showNewSpace() {
        val snapshot = viewModel.state.value.snapshot ?: return
        val options = NewSpaceHostModel.options(snapshot)
        if (options.isEmpty()) {
            showNewSpaceMode(
                scope = viewModel.currentScope.copy(viewAll = false),
                repos = snapshot.workspaces.filter(::isEligibleWorktreeRoot),
            )
            return
        }

        val dialog = CollieBottomSheetDialog(this, getString(R.string.new_space), initiallyExpanded = true)
        val body = sheetBody()
        var selectedId = NewSpaceHostModel.defaultHostId(options, viewModel.currentScope.host)
        lateinit var render: () -> Unit
        render = {
            val currentSnapshot = viewModel.state.value.snapshot ?: snapshot
            val currentServers = currentSnapshot.servers.orEmpty()
            val currentOptions = NewSpaceHostModel.options(currentSnapshot)
            if (currentOptions.none { it.server.id == selectedId }) {
                selectedId = NewSpaceHostModel.defaultHostId(currentOptions, viewModel.currentScope.host)
            }
            body.removeAllViews()
            body.addView(TextView(this).apply {
                setText(R.string.space_new_machine)
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            }, sheetRowParams(top = 4))
            body.addView(TextView(this).apply {
                setText(R.string.space_new_machine_description)
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
                setPadding(0, dp(2), 0, dp(4))
            }, sheetRowParams())
            currentOptions.forEach { option ->
                body.addView(scopeRow(
                    title = option.server.name.ifBlank { option.server.id },
                    secondary = newSpaceHostSecondary(option),
                    active = option.server.id == selectedId,
                    enabled = option.writable,
                    dimmed = !option.writable,
                    tint = option.slot?.let(HostPalette::resource) ?: R.color.collie_muted,
                ) {
                    selectedId = option.server.id
                    render()
                })
            }
            val scope = NewSpaceHostModel.validatedScope(currentSnapshot, viewModel.currentScope, selectedId)
            if (scope == null) {
                val refusal = currentOptions.firstOrNull { it.server.id == selectedId }
                    ?.let(::newSpaceHostRefusal)
                    .orEmpty()
                body.addView(TextView(this).apply {
                    text = refusal.ifBlank { getString(R.string.space_new_machine_unavailable) }
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_blocked))
                    setPadding(0, dp(8), 0, 0)
                }, sheetRowParams())
            }
            val repos = NewSpaceHostModel.repositoriesFor(
                currentSnapshot.workspaces,
                currentServers,
                selectedId,
            )
                .filter(::isEligibleWorktreeRoot)
            val canPlain = viewModel.state.value.mux?.supports("createSpace") != false
            val canWorktree = viewModel.state.value.mux?.supports("createWorktree") != false && repos.isNotEmpty()
            if (canPlain) {
                body.addView(sheetActionButton(getString(R.string.space_mode_plain)) {
                    val latest = viewModel.state.value.snapshot ?: return@sheetActionButton
                    val target = NewSpaceHostModel.validatedScope(latest, viewModel.currentScope, selectedId)
                    if (target == null) {
                        render()
                        return@sheetActionButton
                    }
                    dialog.dismiss()
                    showPlainSpaceDialog(target)
                }.apply { isEnabled = scope != null }, sheetRowParams(top = 12))
            }
            if (canWorktree) {
                body.addView(sheetActionButton(getString(R.string.space_mode_worktree)) {
                    val latest = viewModel.state.value.snapshot ?: return@sheetActionButton
                    val target = NewSpaceHostModel.validatedScope(latest, viewModel.currentScope, selectedId)
                    if (target == null) {
                        render()
                        return@sheetActionButton
                    }
                    dialog.dismiss()
                    val latestRepos = NewSpaceHostModel.repositoriesFor(
                        latest.workspaces,
                        latest.servers.orEmpty(),
                        selectedId,
                    ).filter(::isEligibleWorktreeRoot)
                    chooseWorktreeRepo(latestRepos, target)
                }.apply { isEnabled = scope != null }, sheetRowParams(top = if (canPlain) 8 else 12))
            }
            if (!canPlain && !canWorktree) {
                body.addView(TextView(this).apply {
                    text = viewModel.state.value.mux?.notes?.get("createSpace")
                        ?.takeIf(String::isNotBlank)
                        ?: getString(R.string.space_create_unsupported)
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
                    setPadding(0, dp(8), 0, 0)
                }, sheetRowParams())
            }
        }
        render()
        dialog.setSheetContent(ScrollView(this).apply { addView(body) })
        dialog.show()
    }

    private fun showNewSpaceMode(scope: Scope, repos: List<WorkspaceSummary>) {
        val canPlain = viewModel.state.value.mux?.supports("createSpace") != false
        val canWorktree = viewModel.state.value.mux?.supports("createWorktree") != false && repos.isNotEmpty()
        when {
            canPlain && canWorktree -> showChoiceSheet(
                title = getString(R.string.new_space),
                choices = listOf(
                    getString(R.string.space_mode_plain) to { showPlainSpaceDialog(scope) },
                    getString(R.string.space_mode_worktree) to { chooseWorktreeRepo(repos, scope) },
                ),
            )
            canWorktree -> chooseWorktreeRepo(repos, scope)
            canPlain -> showPlainSpaceDialog(scope)
            else -> viewModel.report(getString(R.string.space_create_unsupported))
        }
    }

    private fun newSpaceHostSecondary(option: NewSpaceHostOption): CharSequence {
        val status = when {
            option.health.incompatible -> getString(R.string.dashboard_host_incompatible)
            !option.health.writable -> {
                val lastSeen = if (option.health.lastSeenAt > 0L) {
                    getString(R.string.dashboard_host_last_seen, DashboardModel.compactAge(
                        option.health.lastSeenAt,
                        viewModel.state.value.snapshot?.ts ?: System.currentTimeMillis(),
                    )?.resolve(binding.root).orEmpty())
                } else {
                    getString(R.string.dashboard_host_never_seen)
                }
                getString(R.string.dashboard_host_unreachable_last_seen, lastSeen)
            }
            option.server.isLead -> getString(R.string.dashboard_host_lead)
            else -> getString(R.string.health_reachable)
        }
        val secondary = SpannableStringBuilder(status)
        option.health.protocolDetail?.takeIf { option.health.incompatible && it.isNotBlank() }?.let { detail ->
            secondary.append('\n').append(detail)
            secondary.setSpan(
                TypefaceSpan("monospace"),
                secondary.length - detail.length,
                secondary.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return secondary
    }

    private fun newSpaceHostRefusal(option: NewSpaceHostOption): String {
        val name = option.server.name.ifBlank { option.server.id }
        if (option.health.incompatible) {
            return option.health.protocolDetail?.takeIf(String::isNotBlank)?.let { detail ->
                getString(R.string.pane_host_incompatible_detail, name, detail)
            } ?: getString(R.string.pane_host_incompatible, name)
        }
        val lastSeen = if (option.health.lastSeenAt > 0L) {
            getString(
                R.string.dashboard_host_last_seen,
                DashboardModel.compactAge(
                    option.health.lastSeenAt,
                    viewModel.state.value.snapshot?.ts ?: System.currentTimeMillis(),
                )?.resolve(binding.root).orEmpty(),
            )
        } else {
            getString(R.string.dashboard_host_never_seen)
        }
        return getString(R.string.space_new_machine_unreachable, name, lastSeen)
    }

    private fun showPlainSpaceDialog(scope: Scope) {
        val repository = this.repository
        val context = repository.readContext(scope) ?: return
        val lease = WorktreeUiLease(this, repository, context)
        val dialog = CollieBottomSheetDialog(this, getString(R.string.new_space), initiallyExpanded = true)
        val body = sheetBody()
        val cwd = sheetTextField(R.string.space_directory_optional)
        val label = sheetTextField(R.string.space_label_optional)
        var folderResponse: com.lateapex.collie.network.FoldersResponse? = null
        lateinit var folderPicker: FolderPickerView
        folderPicker = FolderPickerView(this, onSelect = { if (lease.current()) cwd.setText(it.orEmpty()) }, onStar = { folder, starred ->
            if (lease.current()) lifecycleScope.launch {
                if (!lease.current()) return@launch
                when (val result = repository.starFolder(scope, folder, starred, context)) {
                    is ApiResult.Success -> if (lease.current()) {
                        folderResponse = result.value
                        folderPicker.render(folderResponse, cwd.valueOrNull(), repository.writesAllowed(scope))
                    }
                    is ApiResult.Failure -> if (lease.current()) folderPicker.showStarFailure(folder, result.error)
                    is ApiResult.NotModified -> if (lease.current()) folderPicker.showStarFailure(folder)
                }
            }
        })
        body.addView(cwd, sheetRowParams(top = 4))
        folderPicker.render(null, cwd.valueOrNull(), repository.writesAllowed(scope))
        body.addView(folderPicker, sheetRowParams(top = 4))
        body.addView(label, sheetRowParams(top = 8))
        lifecycleScope.launch {
            if (!lease.current()) return@launch
            val result = repository.folders(scope, context)
            if (lease.current() && result is ApiResult.Success) {
                folderResponse = result.value
                folderPicker.render(folderResponse, cwd.valueOrNull(), repository.writesAllowed(scope))
            }
        }
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        body.addView(sheetActionButton(getString(R.string.action_create)) {
            if (!lease.current() || !once.compareAndSet(false, true)) return@sheetActionButton
            val target = revalidatedStructuralScope(scope) ?: return@sheetActionButton
            val selectedLabel = label.valueOrNull()
            val selectedCwd = cwd.valueOrNull()
            lease.handoff(dialog); dialog.dismiss()
            lifecycleScope.launch {
                try {
                    if (!lease.current()) return@launch
                    val result = structuralRequest(R.string.space_creating, context) {
                        viewModel.createWorkspace(selectedLabel, selectedCwd, target, context)
                    } ?: return@launch
                    if (lease.current()) handleCreate(result, target)
                } finally { lease.finish() }
            }
        }, sheetRowParams(top = 12))
        dialog.setSheetContent(body)
        if (lease.bind(dialog, body)) dialog.show()
    }

    private fun chooseWorktreeRepo(repos: List<WorkspaceSummary>, scope: Scope) {
        showCreateWorktree(repos, scope)
    }

    /** Lists a repository's worktrees; a test replaces it because the dashboard test has no bridge. */
    @androidx.annotation.VisibleForTesting
    private val productionWorktreeLister: suspend (String, Scope) -> ApiResult<com.lateapex.collie.network.WorktreeListResponse> =
        { workspaceId, scope -> viewModel.listWorktrees(workspaceId, scope) }

    @androidx.annotation.VisibleForTesting
    internal var worktreeLister = productionWorktreeLister

    private val productionWorktreeOpener: suspend (String, String, Scope) -> ApiResult<com.lateapex.collie.network.WorktreeOpenResponse> =
        { workspaceId, path, scope -> viewModel.openWorktree(workspaceId, path, scope) }

    @androidx.annotation.VisibleForTesting
    internal var worktreeOpener = productionWorktreeOpener

    @androidx.annotation.VisibleForTesting
    internal fun startWorktreeFlowForTest() {
        chooseWorktreeRepo(
            latestShellState.snapshot?.workspaces?.filter(::isEligibleWorktreeRoot).orEmpty(),
            viewModel.currentScope,
        )
    }

    /** B.3: one sheet that names the repository and the base it branches from. */
    private fun showCreateWorktree(repos: List<WorkspaceSummary>, scope: Scope) {
        if (repos.isEmpty()) {
            viewModel.report(getString(R.string.worktree_repository_folder_missing))
            return
        }
        val repository = this.repository
        val context = repository.readContext(scope)
        val lease = WorktreeUiLease(this, repository, context)
        val dialog = CollieBottomSheetDialog(this, getString(R.string.worktree_create), initiallyExpanded = true)
        val body = sheetBody()
        var selected = repos.first()
        val createOnce = java.util.concurrent.atomic.AtomicBoolean(false)

        fun baseCaption() = getString(
            R.string.worktree_base_caption,
            selected.repoRoot?.takeIf(String::isNotBlank) ?: selected.workspaceId,
        ) + "\n" + getString(R.string.worktree_base_unknown)
        val baseCaption = TextView(this).apply {
            id = R.id.worktree_base_caption
            text = baseCaption()
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
        }
        // A linked worktree with no open space can be opened instead of branching again. The old
        // options sheet offered this; the one-sheet rework must not drop it (B.3, 2026-09-10).
        val existing = LinearLayout(this).apply {
            id = R.id.worktree_existing
            orientation = LinearLayout.VERTICAL
            isVisible = false
        }
        fun loadExisting(repo: WorkspaceSummary) {
            // Undispatched: the lookup starts in this frame and only yields at the network call.
            lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                if (!lease.current()) return@launch
                val result = if (worktreeLister === productionWorktreeLister) repository.listWorktrees(repo.workspaceId, scope, context) else worktreeLister(repo.workspaceId, scope)
                if (!lease.current()) return@launch
                if (selected !== repo) return@launch
                existing.removeAllViews()
                val unopened = (result as? ApiResult.Success)?.value?.worktrees
                    ?.filter { it.linked && it.openWorkspaceId == null }
                    .orEmpty()
                val opened = (result as? ApiResult.Success)?.value?.worktrees
                    ?.filter { it.linked && it.openWorkspaceId != null }
                    .orEmpty()
                if (unopened.isNotEmpty()) {
                    existing.addView(TextView(this@DashboardActivity).apply {
                        text = getString(R.string.worktree_open_existing)
                        textSize = 13f
                        setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
                    }, sheetRowParams(top = 16))
                    unopened.forEach { worktree ->
                        existing.addView(
                            sheetActionButton(worktree.branch ?: getString(R.string.worktree_detached, worktree.path)) {
                                lease.handoff(dialog); dialog.dismiss()
                                if (lease.current()) confirmOpenWorktree(repo, worktree, scope, lease)
                            },
                            sheetRowParams(top = 4),
                        )
                    }
                }
                if (opened.isNotEmpty() && viewModel.state.value.receiptContextBound == true && viewModel.state.value.mux?.supportsNew("removeWorktree") == true) {
                    existing.addView(TextView(this@DashboardActivity).apply {
                        text = getString(R.string.worktree_remove_opened)
                        textSize = 13f
                        setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
                    }, sheetRowParams(top = 16))
                    opened.forEach { worktree ->
                        existing.addView(sheetActionButton(getString(R.string.worktree_remove_label, worktree.branch ?: worktree.path)) {
                            if (lease.current()) {
                                lease.handoff(dialog); dialog.dismiss()
                                confirmRemoveWorktree(worktree.openWorkspaceId!!, worktree.branch, worktree.path, scope, lease)
                            }
                        }, sheetRowParams(top = 4))
                    }
                }
                existing.isVisible = unopened.isNotEmpty() || opened.isNotEmpty()
            }
        }
        if (repos.size > 1) {
            val group = com.google.android.material.button.MaterialButtonToggleGroup(this).apply {
                id = R.id.worktree_repo_group
                isSingleSelection = true
                orientation = LinearLayout.VERTICAL
            }
            repos.forEach { repo ->
                group.addView(
                    MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        tag = repo
                        text = repo.label
                        isAllCaps = false
                        isCheckable = true
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        minHeight = dp(48)
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
            group.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (isChecked) {
                    (group.findViewById<MaterialButton>(checkedId).tag as? WorkspaceSummary)?.let { repo ->
                        selected = repo
                        baseCaption.text = baseCaption()
                        loadExisting(repo)
                    }
                }
            }
            (group.getChildAt(0) as? MaterialButton)?.let { it.isChecked = true }
            body.addView(group, sheetRowParams(top = 4))
        } else {
            body.addView(TextView(this).apply {
                text = getString(R.string.worktree_repository_caption, selected.label)
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            }, sheetRowParams(top = 4))
        }
        val branch = sheetTextField(R.string.worktree_branch_name).apply { id = R.id.worktree_branch_input }
        val baseRef = if (viewModel.state.value.receiptContextBound == true) sheetTextField(R.string.worktree_base_ref).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT
        } else null
        val folderParent = if (viewModel.state.value.receiptContextBound == true) sheetTextField(R.string.worktree_parent_folder).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        } else null
        var folderResponse: com.lateapex.collie.network.FoldersResponse? = null
        lateinit var folderPicker: FolderPickerView
        val folderContext = context
        folderPicker = FolderPickerView(this, onSelect = { folder -> if (lease.current()) folderParent?.setText(folder.orEmpty()) }, onStar = { folder, starred ->
            if (lease.current()) lifecycleScope.launch {
                when (val result = repository.starFolder(scope, folder, starred, folderContext)) {
                    is ApiResult.Success -> if (lease.current()) {
                        folderResponse = result.value
                        folderPicker.render(folderResponse, folderParent?.valueOrNull(), repository.writesAllowed(scope))
                    }
                    is ApiResult.Failure -> if (lease.current()) folderPicker.showStarFailure(folder, result.error)
                    is ApiResult.NotModified -> if (lease.current()) folderPicker.showStarFailure(folder)
                }
            }
        })
        body.addView(baseCaption, sheetRowParams(top = 6))
        body.addView(branch, sheetRowParams(top = 4))
        baseRef?.let { body.addView(it, sheetRowParams(top = 4)) }
        folderParent?.let { body.addView(it, sheetRowParams(top = 4)) }
        if (folderParent != null) {
            folderPicker.render(null, folderParent.valueOrNull(), repository.writesAllowed(scope))
            body.addView(folderPicker, sheetRowParams(top = 4))
            if (lease.current()) lifecycleScope.launch {
                val result = repository.folders(scope, folderContext)
                if (lease.current() && result is ApiResult.Success) {
                    folderResponse = result.value
                    folderPicker.render(folderResponse, folderParent.valueOrNull(), repository.writesAllowed(scope))
                }
            }
        }
        body.addView(sheetActionButton(getString(R.string.action_create)) {
            if (!lease.current()) return@sheetActionButton
            val captured = context ?: return@sheetActionButton
            val name = branch.text.toString().trim()
            if (name.isEmpty()) return@sheetActionButton
            val target = revalidatedStructuralScope(scope) ?: return@sheetActionButton
            if (!createOnce.compareAndSet(false, true)) return@sheetActionButton
            val selectedRepo = selected
            if (viewModel.state.value.receiptContextBound == true) {
                val cwd = selectedRepo.repoRoot?.takeIf(String::isNotBlank) ?: selectedRepo.folder?.takeIf(String::isNotBlank)
                if (cwd == null) {
                    viewModel.report(getString(R.string.worktree_repository_folder_missing))
                    return@sheetActionButton
                }
                val base = baseRef?.valueOrNull()?.let { WorktreeBase(kind = "ref", ref = it) } ?: WorktreeBase()
                val folder = folderParent?.valueOrNull()?.let { WorktreeFolder(kind = "parent", parent = it) } ?: WorktreeFolder()
                if (target != scope || !lease.current()) return@sheetActionButton
                lease.handoff(dialog); dialog.dismiss()
                lifecycleScope.launch {
                    try {
                    val planned = viewModel.planWorktree(cwd, name, folder.parent, target, captured)
                    if (!lease.current()) return@launch
                    when (planned) {
                        is ApiResult.Success -> if (planned.value.ok && planned.value.branchValid != false) {
                            showWorktreePlanConfirmation(selectedRepo, target, cwd, name, base, folder, captured, planned.value, lease)
                        } else viewModel.report(planned.value.error ?: getString(R.string.worktree_plan_refused))
                        is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, planned.error))
                        is ApiResult.NotModified -> viewModel.report(getString(R.string.worktree_plan_refused))
                    }
                    } finally { if (lease.boundCopiesForTesting == 0) lease.finish() }
                }
                return@sheetActionButton
            }
            lease.handoff(dialog); dialog.dismiss()
            val repository = this@DashboardActivity.repository
            if (target != scope || !lease.current()) return@sheetActionButton
            val requestId = UUID.randomUUID().toString()
            lifecycleScope.launch {
                if (!lease.current() || viewModel.currentScope != target) return@launch
                val actor = UUID.randomUUID().toString()
                structuralActor = actor
                structuralContext = context
                structuralBusy = true
                structuralProgressRes = R.string.worktree_creating
                render(viewModel.state.value)
                try {
                    val result = viewModel.createWorkspaceWorktreeLegacyInitial(selectedRepo.workspaceId, name, requestId, target, captured)
                    if (!lease.current() || viewModel.currentScope != target) return@launch
                    handleWorktreeIntentOutcome(result, requestId, target, captured)
                } finally {
                    if (structuralActor == actor) {
                        structuralActor = null
                        structuralBusy = false
                        render(viewModel.state.value)
                    }
                    lease.finish()
                }
            }
        }, sheetRowParams(top = 12))
        body.addView(existing, sheetRowParams())
        loadExisting(selected)
        dialog.setSheetContent(body)
        if (!lease.bind(dialog, body)) return
        dialog.show()
        branch.post { branch.requestFocus() }
    }

    private fun showWorktreePlanConfirmation(
        repo: WorkspaceSummary,
        scope: Scope,
        cwd: String,
        branch: String,
        base: WorktreeBase,
        folder: WorktreeFolder,
        context: ScopedReadContext,
        plan: com.lateapex.collie.network.WorktreePlanResponse,
        lease: WorktreeUiLease,
    ) {
        val repository = this.repository
        val dialog = CollieBottomSheetDialog(this, getString(R.string.worktree_plan_title))
        val body = sheetBody()
        body.addView(TextView(this).apply {
            text = getString(
                R.string.worktree_plan_preview,
                plan.repoRoot ?: cwd,
                plan.defaultBranch ?: getString(R.string.worktree_base_unknown),
                plan.currentBranch ?: getString(R.string.worktree_base_unknown),
                branch,
                base.ref ?: getString(R.string.worktree_base_default),
                folder.parent ?: getString(R.string.worktree_folder_default),
            )
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            setPadding(0, dp(8), 0, dp(8))
        }, sheetRowParams())
        val folderState = when {
            plan.parentTarget?.ok == false -> plan.parentTarget.error ?: getString(R.string.worktree_plan_refused)
            plan.parentTarget?.ok == true -> plan.parentTarget.path ?: getString(R.string.worktree_plan_refused)
            else -> plan.defaultTarget?.let { getString(R.string.worktree_plan_target, it.path, if (it.exists) getString(R.string.worktree_plan_exists) else getString(R.string.worktree_plan_available)) }
                ?: getString(R.string.worktree_plan_unavailable)
        }
        body.addView(TextView(this).apply {
            text = getString(R.string.worktree_plan_folder_detail, folderState, if (plan.branchValid == false) getString(R.string.worktree_plan_branch_invalid) else branch)
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
        }, sheetRowParams())

        val availableLaunchers = viewModel.state.value.launchers?.items.orEmpty().filter { it.available }
        val choices = listOf<LauncherItem?>(null) + availableLaunchers
        var selectedChoice = 0
        val targets = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        choices.forEachIndexed { index, item ->
            val label = item?.label ?: getString(R.string.launch_target_shell)
            targets.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                minHeight = dp(48)
                isChecked = index == selectedChoice
                setOnClickListener { selectedChoice = index }
            })
        }
        body.addView(targets, sheetRowParams(top = 4))
        val requestId = UUID.randomUUID().toString()
        val confirmed = java.util.concurrent.atomic.AtomicBoolean(false)
        body.addView(sheetActionButton(getString(R.string.worktree_plan_create)) {
            if (!lease.current() || viewModel.currentScope != scope || !confirmed.compareAndSet(false, true)) return@sheetActionButton
            val chosen = choices.getOrNull(selectedChoice)
            val start = chosen?.start ?: StartTarget(shell = true)
            val noPrompts = chosen?.noPrompts == true
            val launcher = chosen?.let { item ->
                Launcher(
                    command = item.command ?: item.start.command ?: item.label,
                    label = item.label,
                    cwd = cwd,
                    harness = item.harness ?: item.start.harness,
                    noPrompts = item.noPrompts,
                )
            }
            lifecycleScope.launch {
                try {
                if (launcher != null && !confirmLauncher(this@DashboardActivity, launcher, scope.host ?: context.connection.origin.value, lease)) return@launch
                if (!lease.current() || viewModel.currentScope != scope) return@launch
                lease.handoff(dialog); dialog.dismiss()
                val result = viewModel.createWorktreeIntent(
                    cwd, branch, start, requestId, base, folder,
                    confirmedNoPrompts = noPrompts, scope = scope, expectedContext = context,
                )
                if (lease.current() && viewModel.currentScope == scope) {
                    handleWorktreeIntentOutcome(result, requestId, scope, context)
                }
                } finally { lease.finish() }
            }
        }, sheetRowParams(top = 8))
        dialog.setSheetContent(ScrollView(this).apply { addView(body) })
        if (!lease.bind(dialog, body)) return
        dialog.show()
    }

    private fun confirmOpenWorktree(workspace: WorkspaceSummary, worktree: com.lateapex.collie.network.Worktree, scope: Scope, lease: WorktreeUiLease) {
        if (!lease.current()) return
        val dialog = CollieBottomSheetDialog(this, getString(R.string.worktree_open_title))
        val body = sheetBody()
        body.addView(TextView(this).apply {
            text = worktree.path
            textSize = 14f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
            setPadding(0, dp(8), 0, dp(8))
        }, sheetRowParams())
        val openOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        body.addView(sheetActionButton(getString(R.string.action_open)) {
            if (!lease.current() || !openOnce.compareAndSet(false, true)) return@sheetActionButton
            val target = revalidatedStructuralScope(scope) ?: return@sheetActionButton
            lease.handoff(dialog); dialog.dismiss()
            lifecycleScope.launch {
                if (!lease.current()) return@launch
                try {
                    val opened = structuralRequest(R.string.worktree_opening, lease.context) {
                        if (worktreeOpener === productionWorktreeOpener) repository.openWorktree(workspace.workspaceId, worktree.path, target, lease.context) else worktreeOpener(workspace.workspaceId, worktree.path, target)
                    } ?: return@launch
                    if (lease.current()) handleWorktree(opened, target)
                } finally { lease.finish() }
            }
        }, sheetRowParams(top = 8))
        dialog.setSheetContent(body)
        if (!lease.bind(dialog, body)) return
        dialog.show()
    }

    private fun confirmRemoveWorktree(workspaceId: String, branch: String?, path: String, scope: Scope, lease: WorktreeUiLease) {
        if (!lease.current()) return
        lifecycleScope.launch {
            try {
            val planned = viewModel.planWorktreeRemoval(workspaceId, false, scope, lease.context)
            if (!lease.current()) return@launch
            when (planned) {
                is ApiResult.Success -> showRemoveWorktreeConfirmation(workspaceId, branch, path, scope, planned.value, false, lease)
                is ApiResult.Failure -> if (planned.error is com.lateapex.collie.network.ApiFailure.Http && planned.error.code == "worktree.dirty_worktree_requires_force") {
                    val once = java.util.concurrent.atomic.AtomicBoolean(false)
                    val forceDialog = AlertDialog.Builder(this@DashboardActivity)
                        .setTitle(R.string.worktree_force_title)
                        .setMessage(getString(R.string.worktree_force_message, path))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.worktree_force_review) { clicked, _ ->
                            if (!lease.current() || !once.compareAndSet(false, true)) return@setPositiveButton
                            lease.handoff(clicked as android.app.Dialog)
                            lifecycleScope.launch {
                                try {
                                val forced = viewModel.planWorktreeRemoval(workspaceId, true, scope, lease.context)
                                if (!lease.current()) return@launch
                                when (forced) {
                                    is ApiResult.Success -> showRemoveWorktreeConfirmation(workspaceId, branch, path, scope, forced.value, true, lease)
                                    is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, forced.error))
                                    is ApiResult.NotModified -> viewModel.report(getString(R.string.worktree_remove_unavailable))
                                }
                                } finally { if (lease.boundCopiesForTesting == 0) lease.finish() }
                            }
                        }.create()
                    if (lease.bind(forceDialog)) forceDialog.show()
                } else viewModel.report(MainViewModel.describe(resources, planned.error))
                is ApiResult.NotModified -> viewModel.report(getString(R.string.worktree_remove_unavailable))
            }
            } finally { if (lease.boundCopiesForTesting == 0) lease.finish() }
        }
    }

    private fun showRemoveWorktreeConfirmation(
        workspaceId: String, branch: String?, path: String, scope: Scope,
        plan: com.lateapex.collie.network.WorktreeRemovePlanResponse, force: Boolean, lease: WorktreeUiLease,
    ) {
        if (!lease.current()) return
        if (!plan.validFor(workspaceId, force) || plan.path != path || plan.branch != branch) {
            viewModel.report(getString(R.string.worktree_remove_unavailable))
            lease.finish()
            return
        }
        val message = getString(
            if (force) R.string.worktree_remove_force_confirm else R.string.worktree_remove_confirm,
            plan.label ?: branch ?: path, plan.path ?: path, plan.changedCount ?: 0, plan.paneCount ?: 0,
        )
        val requestId = UUID.randomUUID().toString()
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.worktree_remove_title).setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.worktree_remove_button) { clicked, _ ->
                if (!lease.current() || !once.compareAndSet(false, true)) return@setPositiveButton
                lease.handoff(clicked as android.app.Dialog)
                lifecycleScope.launch {
                    try {
                    val removed = viewModel.removeWorktreeIntent(workspaceId, requestId, plan.planToken!!, force, scope, lease.context, plan)
                    if (!lease.current()) return@launch
                    when (removed) {
                        is ApiResult.Success -> when {
                            removed.value.validFor(workspaceId, force, requestId) && removed.value.path == plan.path && removed.value.branch == plan.branch -> {
                                viewModel.report(getString(R.string.worktree_removed))
                                viewModel.refresh(lease.context)
                            }
                            removed.value.knownRefusalFor(workspaceId, requestId) -> viewModel.report(removed.value.error ?: removed.value.code ?: getString(R.string.worktree_plan_refused))
                            else -> viewModel.report(getString(R.string.worktree_remove_unknown))
                        }
                        is ApiResult.Failure -> viewModel.report(getString(R.string.worktree_remove_unknown))
                        is ApiResult.NotModified -> viewModel.report(getString(R.string.worktree_remove_unknown))
                    }
                    } finally { lease.finish() }
                }
            }.create()
        if (lease.bind(dialog)) dialog.show()
    }

    private fun showChoiceSheet(title: String, choices: List<Pair<String, () -> Unit>>) {
        val dialog = CollieBottomSheetDialog(this, title)
        val body = sheetBody()
        choices.forEachIndexed { index, (label, action) ->
            body.addView(sheetActionButton(label) {
                dialog.dismiss()
                action()
            }, sheetRowParams(top = if (index == 0) 4 else 8))
        }
        dialog.setSheetContent(body)
        dialog.show()
    }

    private fun sheetBody() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun sheetTextField(@androidx.annotation.StringRes hintRes: Int) = EditText(this).apply {
        setHint(hintRes)
        inputType = InputType.TYPE_CLASS_TEXT
        isSingleLine = true
        minHeight = dp(48)
        setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
        setHintTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
    }

    private fun EditText.valueOrNull(): String? = text.toString().trim().ifBlank { null }

    private fun sheetActionButton(label: String, action: MaterialButton.() -> Unit) =
        MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = label
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setOnClickListener { action() }
        }

    private fun sheetRowParams(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    private fun launch(launcher: Launcher) {
        val repository = this.repository
        val launchScope = viewModel.currentScope
        val launchContext = repository.readContext(launchScope) ?: return
        val currentActor = launchingCommands[launcher.command]
        if (currentActor != null) {
            if (repository.isCurrent(currentActor.second)) return
            launchingCommands.remove(launcher.command)
        }
        val lease = WorktreeUiLease(this, repository, launchContext)
        val actor = UUID.randomUUID().toString()
        launchingCommands[launcher.command] = actor to launchContext
        render(viewModel.state.value)
        lifecycleScope.launch {
            try {
                if (!lease.current()) return@launch
                if (!confirmLauncher(this@DashboardActivity, launcher, launchScope.host ?: launchContext.connection.origin.value, lease)) return@launch
                if (!lease.current() || viewModel.currentScope != launchScope) return@launch
                val unresolved = repository.unresolvedLaunchIntents(launchScope, launchContext).firstOrNull()
                if (unresolved != null) {
                    showUnknownLaunchIntent(unresolved)
                    return@launch
                }
                val result = if (viewModel.state.value.receiptContextBound == true) {
                    val target = launcher.target ?: if (launcher.harness != null) StartTarget(harness = launcher.harness) else StartTarget(command = launcher.command)
                    val requestId = UUID.randomUUID().toString()
                    val intentResult = viewModel.launchIntent(target, requestId, launcher.cwd, launcher.noPrompts, launchScope, launchContext)
                    if (!lease.current() || viewModel.currentScope != launchScope) return@launch
                    handleLaunchIntentOutcome(intentResult, requestId, launchScope, launchContext)
                    return@launch
                } else {
                    // Old/mixed-version bridges retain their established launch path, without a
                    // new owner-bound retry affordance.
                    if (launcher.target?.shell == true || launcher.harness != null) {
                        ApiResult.Failure(com.lateapex.collie.network.ApiFailure.Http(404, getString(R.string.launch_target_unavailable), "capability.unsupported"))
                    } else viewModel.launch(launcher.command, launchScope, launchContext)
                }
                if (!lease.current() || viewModel.currentScope != launchScope) return@launch
                handleCreate(result, launchScope)
            } finally {
                lease.finish()
                if (launchingCommands[launcher.command]?.first == actor) {
                    launchingCommands.remove(launcher.command)
                    if (repository.isCurrent(launchContext) && viewModel.currentScope == launchScope) render(viewModel.state.value)
                }
            }
        }
    }

    private fun activeLaunchingCommands(): Set<String> {
        val repository = this.repository
        launchingCommands.entries.removeAll { !repository.isCurrent(it.value.second) }
        return launchingCommands.keys.toSet()
    }

    private fun showUnknownLaunchIntent(record: com.lateapex.collie.data.StoredLaunchIntent) {
        val repository = this.repository
        val scope = viewModel.currentScope
        val context = repository.readContext(scope) ?: return
        if (!viewModel.state.value.unknownLaunchIntents.any { it.intent.requestId == record.intent.requestId }) return
        val lease = WorktreeUiLease(this, repository, context)
        val dialog = CollieBottomSheetDialog(this, getString(R.string.launch_outcome_unknown_title))
        val body = sheetBody()
        body.addView(TextView(this).apply {
            setText(R.string.launch_outcome_unknown_body)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            setPadding(0, dp(8), 0, dp(8))
        }, sheetRowParams())
        body.addView(TextView(this).apply {
            text = getString(R.string.launch_request_id, record.intent.requestId)
            textSize = 11f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_muted))
        }, sheetRowParams())
        val retry = sheetActionButton(getString(R.string.launch_retry_same_request)) {
            if (!lease.current() || viewModel.currentScope != scope) return@sheetActionButton
            if (retryingLaunchIntent && retryingLaunchContext?.let(repository::isCurrent) == true) return@sheetActionButton
            val actor = UUID.randomUUID().toString()
            retryingLaunchActor = actor
            retryingLaunchContext = context
            retryingLaunchIntent = true
            lease.handoff(dialog); dialog.dismiss()
            lifecycleScope.launch {
                try {
                    if (!lease.current()) return@launch
                    if (record.intent.operation == "launch") {
                        val result = viewModel.retryLaunchIntent(record.intent.requestId, scope, context)
                        if (lease.current() && viewModel.currentScope == scope) {
                            finishRetryingLaunchIntent(actor)
                            handleLaunchIntentOutcome(result, record.intent.requestId, scope, context)
                        }
                    } else if (record.intent.operation == "worktree.createAt" || record.intent.operation == "worktree.create") {
                        val result = viewModel.retryWorktreeIntent(record.intent.requestId, scope, context)
                        if (lease.current() && viewModel.currentScope == scope) {
                            finishRetryingLaunchIntent(actor)
                            handleWorktreeIntentOutcome(result, record.intent.requestId, scope, context)
                        }
                    } else if (record.intent.operation == "worktree.remove") {
                        val result = viewModel.retryWorktreeRemovalIntent(record.intent.requestId, scope, context)
                        if (lease.current() && viewModel.currentScope == scope) {
                            finishRetryingLaunchIntent(actor)
                            val unresolved = viewModel.state.value.unknownLaunchIntents.firstOrNull { it.intent.requestId == record.intent.requestId }
                            if (unresolved != null) showUnknownLaunchIntent(unresolved) else when (result) {
                                is ApiResult.Success -> if (record.intent.targetIdentity?.let { result.value.validFor(it, record.intent.confirmedNoPrompts, record.intent.requestId) } == true) {
                                    dialog.dismiss()
                                    viewModel.report(getString(R.string.worktree_removed))
                                    viewModel.refresh(context)
                                } else viewModel.report(getString(R.string.worktree_remove_unknown))
                                is ApiResult.Failure -> viewModel.report(getString(R.string.worktree_remove_unknown))
                                is ApiResult.NotModified -> viewModel.report(getString(R.string.worktree_remove_unknown))
                            }
                        }
                    } else if (record.intent.operation == "launcher.add") {
                        val result = viewModel.retryAddedLauncherIntent(record.intent.requestId, scope, context)
                        if (lease.current() && viewModel.currentScope == scope) {
                            finishRetryingLaunchIntent(actor)
                            val unresolved = viewModel.state.value.unknownLaunchIntents.firstOrNull { it.intent.requestId == record.intent.requestId }
                            if (unresolved != null) showUnknownLaunchIntent(unresolved) else when (result) {
                                is ApiResult.Success -> if (result.value.ok) {
                                    dialog.dismiss()
                                    viewModel.report(getString(R.string.launcher_add_confirmed))
                                } else viewModel.report(result.value.error ?: getString(R.string.launch_outcome_unknown_notice))
                                is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, result.error))
                                is ApiResult.NotModified -> viewModel.report(getString(R.string.launch_outcome_unknown_notice))
                            }
                        }
                    }
                } finally {
                    lease.finish()
                    if (retryingLaunchActor == actor) {
                        retryingLaunchActor = null
                        retryingLaunchContext = null
                        retryingLaunchIntent = false
                        if (lease.current() && viewModel.currentScope == scope) render(viewModel.state.value)
                    }
                }
            }
        }
        val canReplaySameId = record.intent.receiptMode == com.lateapex.collie.data.LaunchIntentReceiptMode.ownerBound
        retry.visibility = if (canReplaySameId) View.VISIBLE else View.GONE
        retry.isEnabled = !retryingLaunchIntent
        if (canReplaySameId) body.addView(retry, sheetRowParams(top = 12)) else body.addView(TextView(this).apply {
            setText(R.string.launch_legacy_unknown_inspect)
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@DashboardActivity, R.color.collie_foreground))
            setPadding(0, dp(8), 0, 0)
        }, sheetRowParams(top = 12))
        body.addView(sheetActionButton(getString(R.string.launch_abandon_request)) {
            if (!lease.current() || viewModel.currentScope != scope) return@sheetActionButton
            val abandon = androidx.appcompat.app.AlertDialog.Builder(this@DashboardActivity)
                .setTitle(R.string.launch_abandon_title)
                .setMessage(R.string.launch_abandon_duplicate_warning)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.launch_abandon_confirm) { _, _ ->
                    if (!lease.current() || viewModel.currentScope != scope) return@setPositiveButton
                    val result = viewModel.abandonLaunchIntent(record.intent.requestId, scope, context)
                    if (!lease.current() || viewModel.currentScope != scope) return@setPositiveButton
                    when (result) {
                        is ApiResult.Success -> {
                            dialog.dismiss()
                            viewModel.report(getString(R.string.launch_abandoned_notice))
                        }
                        is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, result.error))
                        is ApiResult.NotModified -> viewModel.report(getString(R.string.launch_outcome_unknown_notice))
                    }
                }
                .create()
            if (lease.bind(abandon)) abandon.show()
        }, sheetRowParams(top = 8))
        dialog.setSheetContent(body)
        if (lease.bind(dialog, body)) dialog.show()
    }

    private fun finishRetryingLaunchIntent(actor: String) {
        if (retryingLaunchActor != actor) return
        retryingLaunchActor = null
        retryingLaunchContext = null
        retryingLaunchIntent = false
    }

    private fun handleLaunchIntentOutcome(
        result: ApiResult<com.lateapex.collie.network.CreateResponse>,
        requestId: String,
        scope: Scope,
        context: ScopedReadContext,
    ) {
        val repository = this.repository
        if (!repository.isCurrent(context) || viewModel.currentScope != scope) return
        val unresolved = viewModel.state.value.unknownLaunchIntents.firstOrNull { it.intent.requestId == requestId }
        if (unresolved != null) showUnknownLaunchIntent(unresolved) else handleCreate(result, scope)
    }

    private fun handleWorktreeIntentOutcome(
        result: ApiResult<com.lateapex.collie.network.WorktreeOpenResponse>,
        requestId: String,
        scope: Scope,
        context: ScopedReadContext,
    ) {
        val repository = this.repository
        if (!repository.isCurrent(context) || viewModel.currentScope != scope) return
        val unresolved = viewModel.state.value.unknownLaunchIntents.firstOrNull { it.intent.requestId == requestId }
        if (unresolved != null) showUnknownLaunchIntent(unresolved) else handleWorktree(result, scope)
    }

    private fun handleCreate(
        result: ApiResult<com.lateapex.collie.network.CreateResponse>,
        scope: Scope = viewModel.currentScope,
    ) {
        when (result) {
            is ApiResult.Success -> if (result.value.ok) {
                result.value.pane?.let { openCreatedPane(it, scope) }
                    ?: viewModel.report(getString(R.string.created_pane_missing))
            } else {
                viewModel.report(result.value.error ?: getString(R.string.space_create_failed))
            }
            is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, result.error))
            is ApiResult.NotModified -> Unit
        }
    }

    private fun handleWorktree(
        result: ApiResult<com.lateapex.collie.network.WorktreeOpenResponse>,
        scope: Scope = viewModel.currentScope,
    ) {
        when (result) {
            is ApiResult.Success -> if (result.value.ok) {
                result.value.pane?.let { openCreatedPane(it, scope) }
                    ?: viewModel.report(getString(R.string.worktree_pane_missing))
            } else {
                viewModel.report(result.value.error ?: getString(R.string.worktree_open_failed))
            }
            is ApiResult.Failure -> viewModel.report(MainViewModel.describe(resources, result.error))
            is ApiResult.NotModified -> Unit
        }
    }

    private fun openCreatedPane(pane: CreatedPane) = openCreatedPane(pane, viewModel.currentScope)

    private fun openCreatedPane(pane: CreatedPane, scope: Scope) {
        startActivity(destination.putOn(Intent(this, PaneActivity::class.java).apply {
            putExtra(PaneActivity.EXTRA_PANE_ID, pane.paneId)
            putExtra(PaneActivity.EXTRA_HOST, scope.host)
            putExtra(PaneActivity.EXTRA_SESSION, scope.session)
            putExtra(PaneActivity.EXTRA_TITLE, pane.workspaceLabel)
            putExtra(PaneActivity.EXTRA_META, getString(R.string.pane_shell_meta, pane.workspaceLabel))
            putExtra(PaneActivity.EXTRA_AGENT, "shell")
            putExtra(PaneActivity.EXTRA_CWD, pane.cwd)
            putExtra(PaneActivity.EXTRA_TAB_LABEL, pane.tabId)
            putExtra(PaneActivity.EXTRA_STATUS, "unknown")
            putExtra(PaneActivity.EXTRA_FRESH_PANE, true)
        }, NavigationTarget(NavigationTargetKind.PANE, scope, subjectId = pane.paneId)))
    }

    private suspend fun <T> structuralRequest(
        @androidx.annotation.StringRes progressRes: Int,
        expectedContext: ScopedReadContext? = null,
        block: suspend () -> T,
    ): T? {
        val context = expectedContext ?: repository.readContext(viewModel.currentScope) ?: return null
        if (!repository.isCurrent(context)) return null
        val actor = UUID.randomUUID().toString()
        structuralActor = actor
        structuralContext = context
        structuralBusy = true
        structuralProgressRes = progressRes
        render(viewModel.state.value)
        return try {
            block().takeIf { repository.isCurrent(context) }
        } finally {
            if (structuralActor == actor) {
                structuralActor = null
                structuralBusy = false
                render(viewModel.state.value)
            }
        }
    }

    private fun revalidatedStructuralScope(scope: Scope): Scope? {
        val snapshot = viewModel.state.value.snapshot
        val target = snapshot?.let { NewSpaceHostModel.revalidateScope(it, scope) }
        if (target == null) viewModel.report(getString(R.string.space_new_machine_changed))
        return target
    }

    private fun defaultDeviceLabel(): String {
        val model = android.os.Build.MODEL.trim().take(40)
        val suffix = NativePreferences(this).pairingLabelSuffix
        return listOf(model, suffix).filter(String::isNotBlank).joinToString("-")
    }

    private fun isEligibleWorktreeRoot(workspace: WorkspaceSummary): Boolean =
        workspace.repoRoot != null && workspace.isWorktree == false

    internal companion object {
        const val EXTRA_LOCAL_HOME = "main.removal.local.home"
        const val STATE_IMPORT_PAIRING_PARENT = "main.import.pairing.parent"
        private const val STATE_PAIRING_NAVIGATION_REVISION = "main.pairing.navigation.revision"
        private const val STATE_PAIRING_LAUNCH_EPOCH = "main.pairing.launch.epoch"
        private const val STATE_PAIRING_PENDING_EPOCH = "main.pairing.pending.epoch"
        private const val REQUEST_SERVER_PAIRING = 29029
        const val COLLAPSE_THRESHOLD = 8
        const val IDLE_MS = 30 * 60_000L
        const val CATCH_UP_CAP_MS = 8_000L
    }
}
