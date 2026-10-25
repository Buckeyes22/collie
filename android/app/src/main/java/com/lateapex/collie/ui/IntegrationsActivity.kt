package com.lateapex.collie.ui

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.whenStarted
import androidx.lifecycle.Lifecycle
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.R
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.AgentManifestStatusResponse
import com.lateapex.collie.network.ApiFailure
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.HostIntegration
import com.lateapex.collie.network.HostOperationIntent
import com.lateapex.collie.network.HostOperationKind
import com.lateapex.collie.network.HostOperationRequest
import com.lateapex.collie.network.HostManifestPresentation
import com.lateapex.collie.network.IntegrationAction
import java.util.UUID
import kotlinx.coroutines.launch

/** Native host administration. Every write is planned, visibly confirmed, and dispatched once. */
class IntegrationsActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private lateinit var content: LinearLayout
    private lateinit var host: Scope
    private var actor: com.lateapex.collie.data.ScopedReadContext? = null
    private var busy = false
    private var busyEpoch = 0L
    private var writeInFlight = false
    private var integrationDetailsAvailable = false
    private var writeAuthorityAvailable = false
    private var presentationEpoch = 0L
    private var retired = false
    private var activeDialog: AlertDialog? = null
    private var authorityRegistration: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        val addressed = destination.target
        if (addressed != null && addressed.kind != NavigationTargetKind.INTEGRATIONS) {
            destination.showUnavailable(this); return
        }
        val extraHost = intent.getStringExtra(EXTRA_HOST)?.takeIf(String::isNotBlank)
        host = if (addressed != null) Scope(host = addressed.scope.host)
            else Scope(host = extraHost ?: repository.selectedScope.value.host)
        if (addressed != null && extraHost != null && extraHost != addressed.scope.host) {
            destination.showUnavailable(this); return
        }
        actor = repository.readContext(host)
        if (actor == null) { destination.showUnavailable(this); return }
        window.prepareEdgeToEdgeContent()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }
        val toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
        toolbar.addView(MaterialButton(this).apply {
            setText(R.string.host_integrations_back); contentDescription = getString(R.string.host_integrations_back); setOnClickListener { finish() }
        })
        toolbar.addView(TextView(this).apply { text = listOfNotNull(destination.ownerDisplayName, getString(R.string.host_integrations_title)).joinToString(" · "); textSize = 20f; setPadding(dp(12), 0, 0, 0) })
        root.addView(toolbar)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.applyAppTypeface()
        window.applySafeContentInsets(root)
        authorityRegistration = repository.onReadContextRetired { event ->
            if (event.retiresReadActor) withRetirementOnMain(event, { actor }) {
                retired = true
                busy = false
                clearPresentation(R.string.host_integrations_stale)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onStop() {
        withMainCustodyAck {
            busy = writeInFlight
            clearPresentation(R.string.host_integrations_stale)
        }
        super.onStop()
    }

    override fun onDestroy() {
        authorityRegistration?.close()
        authorityRegistration = null
        activeDialog?.setMessage("")
        activeDialog?.dismiss()
        activeDialog = null
        super.onDestroy()
    }

    private fun load() {
        if (busy || retired || !::content.isInitialized) return
        val captured = actor ?: return
        if (!repository.isCurrent(captured)) { retired = true; clearPresentation(R.string.host_integrations_stale); return }
        busy = true
        writeAuthorityAvailable = false
        integrationDetailsAvailable = false
        val scope = host
        val epoch = ++presentationEpoch
        busyEpoch = epoch
        wipePluginViews(content)
        text(R.string.host_integrations_loading)
        lifecycleScope.launch {
            lifecycle.whenStarted {
                if (!isCurrent(scope, captured, epoch)) return@whenStarted
                // Snapshot each owner lane before publishing any mutation control. Failed or
                // read-only snapshots leave the screen readable but inert.
                val authority = repository.snapshot(scope, captured)
                if (!isCurrent(scope, captured, epoch)) return@whenStarted
                writeAuthorityAvailable = authority is ApiResult.Success && repository.writesAllowed(scope, null)
                val integrations = repository.hostIntegrations(scope, captured)
                if (!isCurrent(scope, captured, epoch)) return@whenStarted
                val details = if (integrations is ApiResult.Success) repository.hostIntegrationStatus(scope, captured) else null
                if (!isCurrent(scope, captured, epoch)) return@whenStarted
                integrationDetailsAvailable = details is ApiResult.Success && details.value.versionStatus == "available"
                wipePluginViews(content)
                when (integrations) {
                is ApiResult.Success -> {
                    val rows = if (details is ApiResult.Success) {
                        val byTarget = details.value.integrations.associateBy(HostIntegration::target)
                        integrations.value.integrations.map { byTarget[it.target] ?: it }
                    } else integrations.value.integrations
                    busy = false
                    if (rows.isEmpty()) text(R.string.host_integrations_empty)
                    if (details !is ApiResult.Success || details.value.versionStatus != "available") text(R.string.host_integration_status_restricted)
                    rows.forEach { integrationRow(it, scope, captured) }
                    text(R.string.host_manifest_codex_guidance)
                    text(R.string.host_letta_experimental_note)
                    button(R.string.host_letta_install) { confirm(HostOperationIntent(HostOperationKind.LETTA, IntegrationAction.INSTALL), scope, captured) }
                    button(R.string.host_letta_uninstall) { confirm(HostOperationIntent(HostOperationKind.LETTA, IntegrationAction.UNINSTALL), scope, captured) }
                    button(R.string.host_manifest_reload) { confirm(HostOperationIntent(HostOperationKind.MANIFEST_RELOAD), scope, captured) }
                    button(R.string.host_manifest_refresh) { confirm(HostOperationIntent(HostOperationKind.MANIFEST_REFRESH), scope, captured) }
                    loadManifests(scope, captured, epoch)
                }
                is ApiResult.Failure -> showFailure(integrations.error)
                is ApiResult.NotModified -> text(R.string.host_integrations_stale)
                }
                busy = false
            }
        }
    }

    private fun loadManifests(scope: Scope, captured: ScopedReadContext, epoch: Long) {
        lifecycleScope.launch {
            when (val result = repository.agentManifestStatus(scope, captured)) {
                is ApiResult.Success -> if (isCurrent(scope, captured, epoch)) renderManifests(result.value)
                is ApiResult.Failure -> if (isCurrent(scope, captured, epoch)) text(R.string.host_manifest_unavailable)
                is ApiResult.NotModified -> if (isCurrent(scope, captured, epoch)) text(R.string.host_manifest_unavailable)
            }
        }
    }

    private fun integrationRow(item: HostIntegration, scope: Scope, captured: com.lateapex.collie.data.ScopedReadContext) {
        val presentation = HostControlPresentation.integrationState(item.state)
        text("${item.label} · ${getString(presentation.statusLabel)}")
        if (!item.available) text(R.string.host_integration_executable_missing)
        text(getString(R.string.host_integration_versions, item.command, item.installedVersion ?: getString(R.string.host_version_unknown), item.requiredVersion ?: getString(R.string.host_version_unknown)))
        button(presentation.actionLabel) {
            confirm(HostOperationIntent(HostOperationKind.INTEGRATION, presentation.action, item.target), scope, captured)
        }.also { it.isEnabled = item.available && integrationDetailsAvailable && writeAuthorityAvailable && !busy }
    }

    private fun confirm(intent: HostOperationIntent, scope: Scope, captured: com.lateapex.collie.data.ScopedReadContext) {
        if (busy || !isCurrent(scope, captured) || !canWrite(scope, captured)) return
        busy = true
        val epoch = presentationEpoch
        busyEpoch = epoch
        lifecycleScope.launch {
            val planned = repository.planHostOperation(intent, scope, captured)
            if (!isCurrent(scope, captured, epoch) || !canWrite(scope, captured)) {
                if (busyEpoch == epoch) busy = writeInFlight
                return@launch
            }
            if (planned !is ApiResult.Success || planned.value.plan == null) {
                busy = false
                showFailure((planned as? ApiResult.Failure)?.error)
                return@launch
            }
            val plan = planned.value.plan
            activeDialog = AlertDialog.Builder(this@IntegrationsActivity)
                .setTitle(R.string.host_operation_confirm_title)
                .setMessage(listOfNotNull(destination.ownerDisplayName, plan.effect).joinToString("\n"))
                .setNegativeButton(android.R.string.cancel) { _, _ -> busy = false; activeDialog = null }
                .setPositiveButton(R.string.host_operation_confirm) { _, _ -> activeDialog = null; dispatch(intent, scope, plan.token, captured, epoch) }
                .setOnCancelListener { busy = false; activeDialog = null }
                .show()
        }
    }

    private fun dispatch(intent: HostOperationIntent, scope: Scope, token: String, captured: com.lateapex.collie.data.ScopedReadContext, epoch: Long) {
        if (!isCurrent(scope, captured, epoch) || !canWrite(scope, captured)) { busy = false; return }
        val requestId = UUID.randomUUID().toString()
        writeInFlight = true
        lifecycleScope.launch {
            val result = repository.applyHostOperation(intent, HostOperationRequest(requestId, token), scope, captured)
            writeInFlight = false
            if (!isCurrent(scope, captured, epoch)) {
                if (busyEpoch == epoch) busy = false
                if (!retired && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && repository.isCurrent(captured)) load()
                return@launch
            }
            when (result) {
                is ApiResult.Success -> {
                    val receipt = result.value.operation
                    if (receipt.state == "succeeded") showMessage(R.string.host_operation_succeeded)
                    else showMessage(R.string.host_operation_unknown)
                    busy = false
                    load()
                }
                is ApiResult.Failure -> {
                    busy = false
                    if (result.error is ApiFailure.Network || result.error is ApiFailure.Timeout) showMessage(R.string.host_operation_unknown)
                    else showFailure(result.error)
                }
                is ApiResult.NotModified -> { busy = false; showMessage(R.string.host_operation_unknown) }
            }
        }
    }

    private fun renderManifests(result: AgentManifestStatusResponse) {
        val display = HostManifestPresentation.display(result.status)
        text(getString(R.string.host_manifest_count, display.manifests.size))
        text(getString(R.string.host_manifest_last_check, display.lastCheckUnix ?: getString(R.string.host_version_unknown)))
        text(getString(R.string.host_manifest_last_result, display.lastResult ?: getString(R.string.host_version_unknown)))
        if (display.manifests.isEmpty()) text(R.string.host_manifest_empty)
        display.manifests.forEach { row ->
            text(row.agent)
            text(getString(R.string.host_manifest_active, row.activeVersion ?: getString(R.string.host_version_unknown)))
            text(getString(R.string.host_manifest_cached, row.cachedRemoteVersion ?: getString(R.string.host_version_unknown)))
            text(getString(R.string.host_manifest_source, row.source.ifBlank { getString(R.string.host_version_unknown) }, row.sourceKind.ifBlank { getString(R.string.host_version_unknown) }))
            text(if (row.localOverrideShadowingRemote) R.string.host_manifest_override else R.string.host_manifest_no_override)
            text(getString(R.string.host_manifest_remote_last_check, row.remoteLastCheckedUnix ?: getString(R.string.host_version_unknown)))
            text(getString(R.string.host_manifest_update_result, row.remoteUpdateResult ?: getString(R.string.host_version_unknown)))
            row.remoteUpdateError?.let { text(getString(R.string.host_manifest_update_error, it)) }
            row.warning?.let { text(getString(R.string.host_manifest_warning, it)) }
        }
    }

    private fun showFailure(error: ApiFailure?) {
        val message = when (error) {
            is ApiFailure.Http -> error.message ?: getString(R.string.host_integrations_unavailable)
            is ApiFailure.Protocol -> error.message
            is ApiFailure.Network -> getString(R.string.host_integrations_offline)
            is ApiFailure.Timeout -> getString(R.string.host_integrations_offline)
            is ApiFailure.Redirect -> getString(R.string.host_integrations_unavailable)
            null -> getString(R.string.host_integrations_unavailable)
        }
        text(message)
    }

    private fun showMessage(id: Int) { wipePluginViews(content); text(id) }
    private fun clearPresentation(message: Int) {
        presentationEpoch++
        integrationDetailsAvailable = false
        writeAuthorityAvailable = false
        activeDialog?.setTitle("")
        activeDialog?.setMessage(null)
        activeDialog?.let { dialog ->
            listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).forEach { which ->
                dialog.setButton(which, "", null as android.content.DialogInterface.OnClickListener?)
            }
            dialog.setOnCancelListener(null)
            dialog.setOnDismissListener(null)
            dialog.setOnShowListener(null)
            dialog.dismiss()
        }
        activeDialog = null
        if (::content.isInitialized) {
            wipePluginViews(content)
            text(message)
        }
    }
    private fun text(id: Int) = text(getString(id))
    private fun text(value: String) {
        content.addView(TextView(this).apply { text = value; textSize = 15f; setPadding(0, dp(8), 0, dp(8)); applyAppTypeface() })
    }
    private fun button(label: Int, action: () -> Unit): MaterialButton = MaterialButton(this).also { view ->
            view.setText(label); view.isAllCaps = false; view.minHeight = dp(48); view.isEnabled = !busy && writeAuthorityAvailable
        view.setOnClickListener { action() }
        content.addView(view, LinearLayout.LayoutParams(-1, -2))
    }
    private fun isCurrent(scope: Scope, captured: com.lateapex.collie.data.ScopedReadContext, epoch: Long = presentationEpoch): Boolean =
        !retired && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && epoch == presentationEpoch &&
            actor === captured && captured.key.host == scope.host && captured.key.session == null && repository.isCurrent(captured)
    private fun canWrite(scope: Scope, captured: com.lateapex.collie.data.ScopedReadContext): Boolean =
        writeAuthorityAvailable && isCurrent(scope, captured) && repository.writesAllowed(scope, null)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object { private const val EXTRA_HOST = "host" }
}
