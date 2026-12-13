package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Vibrator
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lateapex.collie.BuildConfig
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.databinding.ActivitySettingsBinding
import com.lateapex.collie.domain.Connection
import com.lateapex.collie.data.AuthorityRetirement
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.data.custodyOwner
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.OperatorFontRow
import java.util.Locale
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.lateapex.collie.diagnostics.DiagnosticsExport
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicLong

internal data class SettingsEntryRequest(val focusDevices: Boolean) {
    companion object {
        fun consume(intent: Intent): SettingsEntryRequest {
            val focus = intent.getBooleanExtra(SettingsActivity.EXTRA_FOCUS_DEVICES, false)
            intent.removeExtra(SettingsActivity.EXTRA_FOCUS_DEVICES)
            return SettingsEntryRequest(focus)
        }
    }
}

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var nativePreferences: NativePreferences
    private lateinit var localPreferences: SettingsLocalPreferences
    private lateinit var serverControls: SettingsServerControls
    private var disconnecting = false
    private var disconnectSheet: CollieBottomSheetDialog? = null
    private var disconnectActor: ScopedReadContext? = null
    private var operatorFontActor: ScopedReadContext? = null
    private var operatorFontsObserver: AutoCloseable? = null
    private val operatorTypefaceGeneration = AtomicLong(0)
    private var operatorTypefaceJob: Job? = null
    private var operatorPendingTypeface: OperatorFontRow? = null
    private var operatorAdmittedFonts: List<OperatorFontRow> = emptyList()
    private var operatorFontCatalogRetryJob: Job? = null
    private var operatorFontCatalogLoading = false
    private var operatorFontCatalogAdmitted = false

    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private var explicitServerDestination = false
    private val hasServerLane: Boolean get() = destination.hasLane
    private val repository
        get() = check(hasServerLane) { "Phone settings have no server repository" }.let { destination.repository }
    internal val serverSettingsScope get() = destination.target?.scope ?: Scope()
    internal fun putOnServerDestination(intent: Intent, kind: NavigationTargetKind, scope: Scope = serverSettingsScope): Intent =
        destination.putOn(intent, NavigationTarget(kind, scope))
    internal fun putOnServerDestination(intent: Intent, target: NavigationTarget): Intent =
        destination.putOn(intent, target)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        explicitServerDestination = intent.hasExtra(ServerNavigationEnvelope.EXTRA_SERVER_NAVIGATION)
        if (explicitServerDestination && (!destination.available || destination.target?.kind != NavigationTargetKind.SERVER_SETTINGS)) {
            destination.showUnavailable(this)
            return
        }
        window.prepareEdgeToEdgeContent()
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.settingsHeaderTitle.text = listOfNotNull(destination.ownerDisplayName, getString(R.string.settings_title)).joinToString(" · ")
        window.applySafeContentInsets(binding.root)
        val entry = SettingsEntryRequest.consume(intent)
        // Import confirmation enters the dedicated pairing host, never Settings code fields.
        intent.removeExtra(LinkImportHandoff.EXTRA_ID)

        nativePreferences = NativePreferences(this)
        binding.settingsBackButton.setOnClickListener { returnToDashboard() }
        bindAppearance()
        configureResponsiveAppearanceChoices()
        localPreferences = SettingsLocalPreferences(this, nativePreferences).also {
            it.bindDisplay(binding.settingsLocalPreferences)
            it.bindBehavior(binding.settingsBehaviorPreferences)
            it.setOnOperatorTypefaceSelected(::selectOperatorTypeface)
            it.setOnTypefaceSelectionInvalidated {
                OperatorTypefaceRestorer.supersede()
                invalidateOperatorTypefaceSelection()
            }
        }
        val laneRepository = if (hasServerLane) destination.repository else null
        if (laneRepository != null) {
            operatorFontsObserver = laneRepository.onReadContextRetired(::onOperatorFontActorRetired)
        }
        RetentionSettingsSection(this, nativePreferences, laneRepository).bind(binding.settingsBehaviorPreferences)
        if (laneRepository != null) {
            serverControls = SettingsServerControls(
                this,
                laneRepository,
                onConnection = { presentation ->
                    renderServerConnection(presentation)
                    retryOperatorFontCatalogAfterRefresh()
                },
                onSpeechCapability = localPreferences::setHandsFreeCapability,
                focusDevices = entry.focusDevices,
                onRevealDevices = ::revealDevices,
            ).also { it.bind(binding.settingsServerControls, binding.settingsPairingHost) }
        } else {
            binding.settingsServerControls.visibility = View.GONE
            binding.settingsConnectionCard.visibility = View.GONE
            binding.root.findViewById<View>(R.id.settings_agent_catalog_button)?.visibility = View.GONE
            binding.settingsLocalPreferences.addView(phoneUpdatesButton())
        }
        if (laneRepository != null) binding.settingsServerControls.addView(
            com.google.android.material.button.MaterialButton(this).apply {
                id = R.id.settings_import_link
                setText(R.string.link_import_title)
                isAllCaps = false
                minHeight = (48 * resources.displayMetrics.density).toInt()
                setOnClickListener { startActivity(LinkImportActivity.intent(this@SettingsActivity)) }
            },
        )
        if (laneRepository != null) binding.settingsServerControls.addView(
            com.google.android.material.button.MaterialButton(this).apply {
                setText(R.string.settings_manage_launchers)
                isAllCaps = false
                minHeight = (48 * resources.displayMetrics.density).toInt()
                setOnClickListener {
                    startActivity(destination.putOn(LaunchRecipeActivity.intent(this@SettingsActivity, serverSettingsScope, LaunchRecipeActivity.MODE_RECIPES),
                        NavigationTarget(NavigationTargetKind.NEW_LAUNCH, serverSettingsScope)))
                }
            },
            android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )


        if (laneRepository != null) binding.settingsServerControls.addView(
            com.google.android.material.button.MaterialButton(this).apply {
                setText(R.string.android_updates_title)
                isAllCaps = false
                setOnClickListener { startActivity(Intent(this@SettingsActivity, AndroidAppUpdatesActivity::class.java)) }
            },
        )
        if (laneRepository != null) binding.settingsServerControls.addView(
            com.google.android.material.button.MaterialButton(this).apply {
                setText(R.string.native_notifications_title)
                isAllCaps = false
                setOnClickListener { startActivity(destination.putOn(Intent(this@SettingsActivity, NativeNotificationsActivity::class.java),
                    NavigationTarget(NavigationTargetKind.NOTIFICATION_ENROLLMENT, serverSettingsScope))) }
            },
        )
        binding.root.applyAppTypeface()
        @Suppress("DEPRECATION")
        val vibrator = getSystemService(VIBRATOR_SERVICE) as? Vibrator
        binding.settingsHapticsCard.visibility = if (vibrator?.hasVibrator() == true) View.VISIBLE else View.GONE
        binding.hapticsSwitch.isChecked = nativePreferences.hapticsEnabled
        binding.hapticsSwitch.setOnCheckedChangeListener { _, checked ->
            nativePreferences.hapticsEnabled = checked
        }
        binding.serverVersionValue.setText(R.string.settings_parity_unknown)
        binding.settingsConnectionBridgeValue.setText(R.string.settings_parity_bridge_connecting)
        binding.settingsBuildStamp.text = getString(R.string.settings_parity_build_stamp, BuildConfig.VERSION_NAME)
        binding.disconnectButton.setOnClickListener { confirmDisconnect() }
        binding.settingsLicensesButton.setOnClickListener {
            startActivity(Intent(this, LicensesActivity::class.java))
        }
        binding.root.findViewById<View>(R.id.settings_agent_catalog_button)?.setOnClickListener {
            startActivity(destination.putOn(AgentCatalogActivity.intent(this, serverSettingsScope),
                NavigationTarget(NavigationTargetKind.CATALOG, serverSettingsScope)))
        }
        binding.root.findViewById<View>(R.id.settings_diagnostics_send_button)?.setOnClickListener {
            confirmSendDiagnostics()
        }

        if (laneRepository != null) lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    laneRepository.connection.collect(::renderConnection)
                }
                launch {
                    combine(laneRepository.connection, laneRepository.selectedScope, laneRepository.readSource) { _, scope, _ -> if (explicitServerDestination) serverSettingsScope else scope }
                        .map { scope -> laneRepository.readContext(scope) }
                        .distinctUntilChanged { previous, current ->
                            previous?.key == current?.key && previous?.navigationGeneration == current?.navigationGeneration
                        }
                        .collectLatest { actor -> loadOperatorFontChoices(actor) }
                }
            }
        }
    }

    private suspend fun loadOperatorFontChoices(actor: ScopedReadContext?) {
        val previousActor = operatorFontActor
        if (previousActor != null && (actor == null || previousActor.key != actor.key ||
                previousActor.navigationGeneration != actor.navigationGeneration)) {
            invalidateOperatorTypefaceSelection()
            operatorAdmittedFonts = emptyList()
            PreferredTypeface.clearLoadedOperatorFor(repository)
            binding.root.applyAppTypeface()
        }
        operatorFontActor = actor
        operatorFontCatalogAdmitted = false
        if (actor == null) {
            operatorFontCatalogLoading = false
            localPreferences.updateOperatorFonts(emptyList(), null, loading = false)
            PreferredTypeface.clearLoadedOperatorFor(repository)
            binding.root.applyAppTypeface()
            return
        }
        val owner = actor.custodyOwner.storageIdentity
        localPreferences.updateOperatorFonts(emptyList(), owner, loading = true)
        operatorFontCatalogLoading = true
        try {
            val result = repository.config(actor.key.scope, actor)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            when (result) {
                is ApiResult.Success -> {
                    if (!repository.isCurrent(actor) || operatorFontActor !== actor) return
                    val rows = result.value.operatorFonts.filter(OperatorFontRow::valid)
                    operatorAdmittedFonts = rows
                    operatorFontCatalogAdmitted = true
                    operatorPendingTypeface?.let { pending ->
                        if (pending !in rows) invalidateOperatorTypefaceSelection()
                    }
                    localPreferences.updateOperatorFonts(rows, owner, loading = false)
                    val selected = nativePreferences.operatorTypefaceSelection
                    if (selected?.matches(actor) == true) {
                        val row = rows.firstOrNull { it.family == selected.family && it.basename == selected.basename }
                        if (row != null) launchOperatorTypefaceLoad(row, actor, showLoading = false)
                        else {
                            nativePreferences.clearOperatorTypeface()
                            PreferredTypeface.clearLoadedOperatorFor(repository)
                            binding.root.applyAppTypeface()
                            localPreferences.operatorFontUnavailable()
                        }
                    } else {
                        PreferredTypeface.clearLoadedOperatorFor(repository)
                        binding.root.applyAppTypeface()
                    }
                }
                is ApiResult.Failure, is ApiResult.NotModified -> {
                    if (repository.isCurrent(actor) && operatorFontActor === actor) {
                        invalidateOperatorTypefaceSelection()
                        operatorAdmittedFonts = emptyList()
                        localPreferences.updateOperatorFonts(emptyList(), owner, loading = false)
                        PreferredTypeface.clearLoadedOperatorFor(repository)
                        binding.root.applyAppTypeface()
                        localPreferences.operatorFontUnavailable()
                    }
                }
            }
        } finally {
            if (operatorFontActor === actor) operatorFontCatalogLoading = false
        }
    }

    /** Optional parallel reads can briefly fence the first config without retiring its actor.
     * Retry an unadmitted catalog after the existing refresh has settled, under a fresh read actor. */
    private fun retryOperatorFontCatalogAfterRefresh() {
        if (operatorFontCatalogAdmitted || operatorFontCatalogLoading || operatorFontCatalogRetryJob?.isActive == true ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        operatorFontCatalogRetryJob = lifecycleScope.launch {
            if (operatorFontCatalogAdmitted || operatorFontCatalogLoading ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            loadOperatorFontChoices(repository.readContext(repository.selectedScope.value))
        }
    }

    private fun selectOperatorTypeface(row: OperatorFontRow) {
        val actor = operatorFontActor ?: return
        if (row !in operatorAdmittedFonts) return
        OperatorTypefaceRestorer.supersede()
        launchOperatorTypefaceLoad(row, actor, showLoading = true)
    }

    private fun invalidateOperatorTypefaceSelection() {
        operatorTypefaceGeneration.incrementAndGet()
        operatorTypefaceJob?.cancel()
        operatorTypefaceJob = null
        operatorPendingTypeface = null
    }

    private fun launchOperatorTypefaceLoad(row: OperatorFontRow, actor: ScopedReadContext, showLoading: Boolean) {
        invalidateOperatorTypefaceSelection()
        val generation = operatorTypefaceGeneration.get()
        operatorPendingTypeface = row
        val isCurrentSelection = {
            generation == operatorTypefaceGeneration.get() && operatorFontActor === actor && row in operatorAdmittedFonts
        }
        if (showLoading) localPreferences.operatorFontLoading(row.family)
        operatorTypefaceJob = lifecycleScope.launch {
          when (val result = OperatorTypefaceLoader(this@SettingsActivity, repository).select(row, actor, isCurrentSelection)) {
            is OperatorTypefaceLoader.Result.Loaded -> {
                if (!isCurrentSelection() || operatorFontActor !== actor) return@launch
                operatorPendingTypeface = null
                binding.root.applyAppTypeface()
                localPreferences.operatorFontLoaded()
            }
            is OperatorTypefaceLoader.Result.Failed -> {
                if (isCurrentSelection() && operatorFontActor === actor) localPreferences.operatorFontFailed(result.detail)
            }
            OperatorTypefaceLoader.Result.Stale -> {
                if (isCurrentSelection() && operatorFontActor === actor) {
                    PreferredTypeface.clearLoadedOperatorFor(repository)
                    binding.root.applyAppTypeface()
                    localPreferences.updateOperatorFonts(emptyList(), null, loading = false)
                }
            }
          }
        }
    }

    private fun onOperatorFontActorRetired(event: AuthorityRetirement) {
        val actor = operatorFontActor ?: return
        if (!event.affects(actor)) return
        runOnUiThread {
            if (operatorFontActor === actor) {
                invalidateOperatorTypefaceSelection()
                operatorAdmittedFonts = emptyList()
                operatorFontActor = null
                operatorFontCatalogLoading = false
                operatorFontCatalogAdmitted = false
                localPreferences.updateOperatorFonts(emptyList(), null, loading = false)
                binding.root.applyAppTypeface()
            }
        }
    }

    internal fun openSavedPairingReview() {
        if (!hasServerLane || isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val actor = repository.readContext() ?: return
        if (!repository.isCurrent(actor)) return
        val app = (application as CollieApplication).container
        if (!app.savedServerManagementEnabled) return
        val id = actor.committedServerId ?: return
        val record = app.serverRegistry.capture().find(id) ?: return
        if (record.activeConnection !== actor.connection || record.credentialIncarnationId != actor.connectionIncarnation) return
        val originalNavigation = app.dashboardNavigation.capture().revision
        startActivity(ServerPairingActivity.repairIntent(this, id, originalNavigation,
            record.credentialRevision, record.credentialIncarnationId))
    }

    override fun onStop() {
        operatorFontCatalogRetryJob?.cancel()
        operatorFontCatalogRetryJob = null
        if (!disconnecting) {
            disconnectSheet?.dismiss()
            disconnectActor = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        operatorFontsObserver?.close()
        operatorFontsObserver = null
        super.onDestroy()
    }

    private fun revealDevices(card: View, focusTarget: View?) {
        binding.settingsScroll.post {
            val rect = Rect()
            card.getDrawingRect(rect)
            binding.settingsScroll.offsetDescendantRectToMyCoords(card, rect)
            binding.settingsScroll.smoothScrollTo(0, rect.top)
            focusTarget?.requestFocus()
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun renderDevicesForTest(result: com.lateapex.collie.network.ApiResult<com.lateapex.collie.network.DevicesResponse>) {
        serverControls.renderDevices(result, repository.writesAllowed())
    }

    private fun returnToDashboard() {
        if (!hasServerLane) {
            finish()
            return
        }
        startActivity(destination.putOn(Intent(this, DashboardActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }, NavigationTarget(NavigationTargetKind.SERVER_HOME, serverSettingsScope)))
        finish()
    }

    private fun phoneUpdatesButton(): View = com.google.android.material.button.MaterialButton(this).apply {
        setText(R.string.android_updates_title)
        isAllCaps = false
        minHeight = (48 * resources.displayMetrics.density).toInt()
        setOnClickListener { startActivity(Intent(this@SettingsActivity, AndroidAppUpdatesActivity::class.java)) }
    }

    private fun bindAppearance() = with(binding) {
        themeToggle.check(
            when (nativePreferences.themeMode) {
                NativePreferences.ThemeMode.SYSTEM -> R.id.theme_system_button
                NativePreferences.ThemeMode.LIGHT -> R.id.theme_light_button
                NativePreferences.ThemeMode.DARK -> R.id.theme_dark_button
            },
        )
        themeToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val next = when (checkedId) {
                R.id.theme_light_button -> NativePreferences.ThemeMode.LIGHT
                R.id.theme_dark_button -> NativePreferences.ThemeMode.DARK
                else -> NativePreferences.ThemeMode.SYSTEM
            }
            if (nativePreferences.themeMode == next) return@addOnButtonCheckedListener
            nativePreferences.themeMode = next
            nativePreferences.applyTheme()
        }
    }

    internal fun configureResponsiveAppearanceChoices(
        widthDp: Int = resources.configuration.screenWidthDp,
        fontScale: Float = resources.configuration.fontScale,
    ) {
        if (widthDp !in 1..360 || fontScale < 1.5f) return
        binding.themeToggle.orientation = android.widget.LinearLayout.VERTICAL
        val touchHeight = resources.getDimensionPixelSize(R.dimen.collie_touch_target)
        listOf(binding.themeSystemButton, binding.themeLightButton, binding.themeDarkButton).forEach { button ->
            button.layoutParams = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            button.minimumHeight = touchHeight
            button.isSingleLine = false
        }
    }

    private fun renderConnection(connection: Connection?) = with(binding) {
        connectionOriginValue.text = connection?.origin?.value ?: getString(R.string.settings_not_connected)
        connectionLabelValue.text = when {
            connection == null -> getString(R.string.settings_parity_unknown)
            connection.origin.value.startsWith("https://") -> getString(R.string.settings_parity_secure_yes)
            else -> getString(R.string.settings_parity_secure_no)
        }
        connectionAccessValue.text = when {
            connection == null -> getString(R.string.settings_not_connected)
            connection.isPaired -> getString(R.string.settings_access_paired)
            else -> getString(R.string.settings_access_read_only)
        }
        if (connection == null) settingsConnectionBridgeValue.setText(R.string.settings_parity_bridge_offline)
        disconnectButton.isEnabled = connection != null && !disconnecting
    }

    private fun confirmDisconnect() {
        val laneRepository = if (hasServerLane) destination.repository else return
        val actor = laneRepository.readContext(serverSettingsScope) ?: return
        if (!laneRepository.isCurrent(actor) || laneRepository.connection.value !== actor.connection || disconnecting) return
        disconnectActor = actor
        val sheet = CollieBottomSheetDialog(this, getString(R.string.settings_disconnect_confirm_title))
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(android.widget.TextView(this@SettingsActivity).apply {
                setText(R.string.settings_disconnect_confirm_message)
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.collie_muted))
            })
            val ownerLabel = destination.ownerDisplayName ?: "${actor.connection.label} · ${actor.connection.origin.value}"
            addView(android.widget.TextView(this@SettingsActivity).apply {
                text = ownerLabel
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.collie_foreground))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity).apply {
                setText(R.string.settings_disconnect)
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@SettingsActivity, R.color.collie_destructive),
                )
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.collie_on_destructive))
                isAllCaps = false
                setOnClickListener {
                    val captured = disconnectActor
                    sheet.dismiss()
                    if (captured != null) disconnectLocally(captured)
                }
            }, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.collie_touch_target),
            ).apply { topMargin = resources.getDimensionPixelSize(R.dimen.collie_card_gap) })
        }
        sheet.setSheetContent(content)
        sheet.setOnDismissListener {
            if (disconnectSheet === sheet) {
                disconnectSheet = null
                if (!disconnecting) disconnectActor = null
            }
        }
        disconnectSheet = sheet
        sheet.show()
    }

    // Deletes by path, not through a field: a rotation while the chooser is open recreates this
    // activity, and the result arrives on the new instance. CollieApplication clears the same
    // directory at startup for a process that died with the chooser open.
    private val diagnosticsChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        DiagnosticsExport.exportDir(cacheDir).deleteRecursively()
    }

    private fun confirmSendDiagnostics() {
        val sheet = CollieBottomSheetDialog(this, getString(R.string.settings_diagnostics_send_confirm_title))
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(android.widget.TextView(this@SettingsActivity).apply {
                setText(R.string.settings_diagnostics_send_confirm_message)
                textSize = 14f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.collie_muted))
            })
            addView(com.google.android.material.button.MaterialButton(this@SettingsActivity).apply {
                setText(R.string.settings_diagnostics_send_title)
                isAllCaps = false
                setOnClickListener {
                    sheet.dismiss()
                    sendDiagnostics()
                }
            }, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.collie_touch_target),
            ).apply { topMargin = resources.getDimensionPixelSize(R.dimen.collie_card_gap) })
        }
        sheet.setSheetContent(content)
        sheet.show()
    }

    private fun sendDiagnostics() {
        val writer = (application as CollieApplication).container.diagnosticsWriter
        lifecycleScope.launch {
            // Decrypting and zipping up to ~20 MB must not run on the main thread: the watchdog
            // would log the export itself as a freeze.
            val zip = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                DiagnosticsExport(writer, DiagnosticsExport.exportDir(cacheDir)).buildZip()
            }
            val uri = FileProvider.getUriForFile(
                this@SettingsActivity,
                "$packageName.diagnostics.fileprovider",
                zip,
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            diagnosticsChooser.launch(Intent.createChooser(intent, getString(R.string.settings_diagnostics_send_title)))
        }
    }

    private fun renderServerConnection(value: SettingsConnectionPresentation) = with(binding) {
        settingsConnectionBridgeValue.text = value.bridge
        settingsConnectionBridgeValue.setTextColor(ContextCompat.getColor(
            this@SettingsActivity,
            if (value.connected) R.color.collie_done else R.color.collie_working,
        ))
        value.deviceAccess?.let { connectionAccessValue.text = it }
        serverVersionValue.text = value.serverBuild ?: getString(R.string.settings_parity_unknown)
    }

    private fun disconnectLocally(actor: ScopedReadContext) {
        if (disconnecting) return
        val laneRepository = if (hasServerLane) destination.repository else return
        if (!laneRepository.isCurrent(actor)) return
        disconnecting = true
        binding.disconnectButton.isEnabled = false
        binding.settingsError.visibility = View.GONE
        lifecycleScope.launch {
            try {
                if (!laneRepository.disconnect(actor)) throw IllegalStateException("The original server destination is no longer current")
                startActivity(
                    Intent(this@SettingsActivity, DashboardActivity::class.java).putExtra(DashboardActivity.EXTRA_LOCAL_HOME, true),
                )
                finish()
            } catch (_: IllegalStateException) {
                disconnecting = false
                disconnectActor = null
                binding.settingsError.setText(R.string.settings_disconnect_failed)
                binding.settingsError.visibility = View.VISIBLE
                renderConnection(laneRepository.connection.value)
            }
        }
    }

    companion object {
        const val EXTRA_FOCUS_DEVICES = "com.lateapex.collie.extra.SETTINGS_FOCUS_DEVICES"
        fun intent(context: Context, focusDevices: Boolean = false): Intent =
            Intent(context, SettingsActivity::class.java).apply {
                if (focusDevices) putExtra(EXTRA_FOCUS_DEVICES, true)
            }
    }
}
