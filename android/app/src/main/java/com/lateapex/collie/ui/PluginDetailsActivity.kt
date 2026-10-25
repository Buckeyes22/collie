package com.lateapex.collie.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.whenStarted
import com.google.android.material.button.MaterialButton
import com.lateapex.collie.CollieApplication
import com.lateapex.collie.data.ScopedReadContext
import com.lateapex.collie.R
import com.lateapex.collie.domain.Scope
import com.lateapex.collie.network.ApiResult
import com.lateapex.collie.network.HostPlugin
import com.lateapex.collie.network.HostPluginAction
import com.lateapex.collie.network.HostPluginPaneRequest
import com.lateapex.collie.network.HostPluginUninstallRequest
import java.util.UUID
import kotlinx.coroutines.launch

/** Manifest-derived action and pane controls for one installed plugin. */
class PluginDetailsActivity : AppCompatActivity() {
    private val destination by lazy { ActivityServerDestination.retain(this, (application as CollieApplication).container) }
    private val repository get() = destination.repository
    private val pluginId get() = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
    private lateinit var scope: Scope
    private lateinit var content: LinearLayout
    private lateinit var presentation: PluginUiPresentation
    private lateinit var session: PluginActivitySession
    private var busy = false
    private var writeAuthorityAvailable = false
    private var plugin: HostPlugin? = null
    private val openedPanes = linkedMapOf<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!destination.available) { destination.showUnavailable(this); return }
        val addressed = destination.target
        val routeId = (addressed?.subjectId ?: pluginId).takeIf(String::isNotBlank)
        val resolvedScope = when {
            addressed == null -> Scope(host = intent.getStringExtra(EXTRA_HOST))
            addressed.kind == NavigationTargetKind.PLUGIN -> Scope(host = addressed.scope.host)
            else -> { destination.showUnavailable(this); return }
        }
        if (routeId == null || (addressed != null && (addressed.subjectId != pluginId || addressed.resourceId != pluginId)) ||
            (addressed != null && intent.getStringExtra(EXTRA_HOST)?.takeIf(String::isNotBlank)?.let { it != resolvedScope.host } == true)) {
            destination.showUnavailable(this); return
        }
        scope = resolvedScope
        val route = pluginReceiptRoute(destination, repository, scope)
        if (destination.serverId != null && route == null) { destination.showUnavailable(this); return }
        session = restorePluginActivitySession(lastCustomNonConfigurationInstance, savedInstanceState, repository, scope, PluginReceiptStore(applicationContext), route)
        window.prepareEdgeToEdgeContent()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(24)) }
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(MaterialButton(this).apply { setText(R.string.host_plugins_back); setOnClickListener { finish() } })
            bar.addView(TextView(this).apply { text = listOfNotNull(destination.ownerDisplayName, getString(R.string.host_plugin_details_title)).joinToString(" · "); textSize = 20f; setPadding(dp(12), 0, 0, 0) })
        root.addView(bar)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(-1, 0, 1f))
        presentation = PluginUiPresentation(this, repository, session.actor ?: session.receiptContext(repository)) {
            plugin = null; openedPanes.clear(); busy = false; writeAuthorityAvailable = false; wipePluginViews(content)
        }
        setContentView(root); root.applyAppTypeface(); window.applySafeContentInsets(root)
    }

    override fun onRetainCustomNonConfigurationInstance(): Any? = if (::session.isInitialized) session else null
    override fun onSaveInstanceState(outState: Bundle) { if (::session.isInitialized) session.save(outState); super.onSaveInstanceState(outState) }
    override fun onResume() { super.onResume(); if (::session.isInitialized) load() }
    private fun canWrite(actor: ScopedReadContext? = session.actor): Boolean = actor != null && writeAuthorityAvailable &&
        isCurrent() && repository.isCurrent(actor) && repository.writesAllowed(session.scope, null)

    private fun load() {
        if (busy) return
        if (!isCurrent()) { stale(); return }
        busy = true
        writeAuthorityAvailable = false
        wipePluginViews(content); message(getString(R.string.host_plugins_loading))
        launchPresentation { generation ->
            val actor = session.actor ?: return@launchPresentation stale()
            val authority = repository.snapshot(session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            writeAuthorityAvailable = authority is ApiResult.Success && repository.writesAllowed(session.scope, null)
            val inventory = repository.hostPlugins(session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            if (inventory !is ApiResult.Success) { busy = false; wipePluginViews(content); message(getString(R.string.host_plugins_unavailable)); return@launchPresentation }
            val selected = inventory.value.plugins.firstOrNull { it.id == pluginId }
            if (selected == null) { busy = false; wipePluginViews(content); message(getString(R.string.host_plugin_missing)); return@launchPresentation }
            plugin = selected
            val actions = repository.hostPluginActions(pluginId, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            val logs = repository.hostPluginLogs(pluginId, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            wipePluginViews(content)
            busy = false
            message("${selected.name} · ${selected.version}")
            if (!selected.enabled) message(getString(R.string.host_plugins_disabled))
            selected.description?.takeIf(String::isNotBlank)?.let(::message)
            selected.source.owner?.let { owner -> message(getString(R.string.host_plugin_source, owner, selected.source.repo.orEmpty(), selected.source.requestedRef.orEmpty())) }
            selected.warnings.forEach { message(getString(R.string.host_plugin_warning, it)) }
            button(if (selected.enabled) R.string.host_plugin_disable else R.string.host_plugin_enable) { confirmEnabled(!selected.enabled) }.isEnabled = canWrite(actor) && !busy
            button(R.string.host_plugin_configuration) { if (isCurrent()) startActivity(destination.putOn(PluginConfigActivity.intent(this@PluginDetailsActivity, session.scope, pluginId),
                NavigationTarget(NavigationTargetKind.PLUGIN_CONFIG, session.scope, subjectId = pluginId, resourceId = pluginId))) else stale() }
            button(R.string.plugin_unlink) { confirmUnlink() }.isEnabled = canWrite(actor) && !busy
            button(R.string.plugin_uninstall) { confirmUninstall() }.isEnabled = canWrite(actor) && !busy
            when (actions) {
                is ApiResult.Success -> {
                    message(getString(R.string.host_plugin_actions_heading))
                    if (actions.value.actions.isEmpty()) message(getString(R.string.host_plugin_no_actions))
                    actions.value.actions.forEach { action -> actionRow(action) }
                }
                is ApiResult.Failure -> message(getString(R.string.host_plugin_actions_unavailable))
                is ApiResult.NotModified -> message(getString(R.string.host_plugin_actions_unavailable))
            }
            message(getString(R.string.host_plugin_panes_heading))
            if (selected.panes.isEmpty()) message(getString(R.string.host_plugin_no_panes))
            selected.panes.forEach { pane ->
                message("${pane.title} · ${pane.placement}${pane.description?.let { " · $it" }.orEmpty()}")
                button(getString(R.string.plugin_open_pane, pane.title)) { openPane(pane.id, pane.placement) }.isEnabled = canWrite(actor) && !busy
            }
            openedPanes.toMap().forEach { (entrypoint, paneId) ->
                message(getString(R.string.plugin_pane_opened, paneId))
                button(getString(R.string.plugin_focus_pane, paneId)) { navigatePane(entrypoint, paneId, close = false) }.isEnabled = canWrite(actor) && !busy
                button(getString(R.string.plugin_close_pane, paneId)) { navigatePane(entrypoint, paneId, close = true) }.isEnabled = canWrite(actor) && !busy
            }
            message(getString(R.string.host_plugin_logs_heading))
            renderPendingReceipts()
            when (logs) {
                is ApiResult.Success -> if (logs.value.logs.isEmpty()) message(getString(R.string.host_plugin_no_logs)) else logs.value.logs.forEach { row ->
                    message("${row.status.uppercase()} · ${row.actionId ?: row.event ?: row.id}")
                    row.stdout?.takeIf(String::isNotBlank)?.let(::message)
                    row.stderr?.takeIf(String::isNotBlank)?.let(::message)
                    row.error?.takeIf(String::isNotBlank)?.let(::message)
                }
                is ApiResult.Failure -> message(getString(R.string.host_plugin_logs_unavailable))
                is ApiResult.NotModified -> message(getString(R.string.host_plugin_logs_unavailable))
            }
        }
    }

    private fun actionRow(action: HostPluginAction) {
        val reasons = buildList {
            if (!action.enabled) add(getString(R.string.host_plugins_disabled))
            if (!action.platformSupported) add(getString(R.string.host_plugin_platform_unsupported))
        }
        if (action.description != null) message("${action.title}: ${action.description}") else message(action.title)
        button(R.string.host_plugin_run_action) {
            val dialogEpoch = presentation.generation
            AlertDialog.Builder(this).setTitle(listOfNotNull(destination.ownerDisplayName, action.title).joinToString(" · "))
                .setMessage(action.description ?: getString(R.string.host_plugin_action_confirm))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.host_plugin_action_run) { _, _ ->
                    if (!presentation.current(dialogEpoch)) return@setPositiveButton
                    if (canWrite()) runAction(action) else stale()
                }
                .showOwned()
        }.also { it.isEnabled = reasons.isEmpty() && !busy && canWrite() }
        reasons.forEach(::message)
    }

    private fun runAction(action: HostPluginAction) {
        if (!canWrite() || busy) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = repository.invokeHostPluginAction(pluginId, action.actionId, UUID.randomUUID().toString(), session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            when (result) {
                is ApiResult.Success -> { message(getString(R.string.host_plugin_action_started, result.value.action.status)); load() }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.host_plugin_action_failed))
                is ApiResult.NotModified -> message(getString(R.string.host_plugins_stale))
            }
        }
    }

    private fun openPane(entrypoint: String, placement: String) {
        if (!canWrite() || busy) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = repository.openHostPluginPane(pluginId, HostPluginPaneRequest(entrypoint, placement), session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            when (result) {
                is ApiResult.Success -> {
                    val opened = result.value.pane
                    opened.paneId?.let { openedPanes[entrypoint] = it }
                    message(if (opened.paneId == null) "${opened.placement} plugin pane opened; the runtime did not return a pane identity." else "Opened plugin pane ${opened.paneId}.")
                    load()
                }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: "Could not open plugin pane.")
                is ApiResult.NotModified -> stale()
            }
        }
    }

    private fun navigatePane(entrypoint: String, paneId: String, close: Boolean) {
        if (!canWrite() || busy) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = if (close) repository.closeHostPluginPane(pluginId, paneId, session.scope, actor) else repository.focusHostPluginPane(pluginId, paneId, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            when (result) {
                is ApiResult.Success -> { if (close) openedPanes.remove(entrypoint); load() }
                is ApiResult.Failure -> message(result.error.pluginMessage ?: "Could not ${if (close) "close" else "focus"} plugin pane.")
                is ApiResult.NotModified -> stale()
            }
        }
    }

    private fun confirmEnabled(enabled: Boolean) {
        if (busy || !canWrite()) { stale(); return }
        val actor = session.actor ?: return stale()
        val dialogEpoch = presentation.generation
        AlertDialog.Builder(this).setTitle(listOfNotNull(destination.ownerDisplayName, getString(if (enabled) R.string.host_plugin_enable else R.string.host_plugin_disable)).joinToString(" · "))
            .setMessage(if (enabled) R.string.host_plugin_enable_effect else R.string.host_plugin_disable_effect)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.host_plugin_confirm) { _, _ ->
                if (!presentation.current(dialogEpoch)) return@setPositiveButton
                if (canWrite(actor)) setEnabled(enabled, actor) else stale()
            }.showOwned()
    }

    private fun confirmUninstall() {
        if (busy || !canWrite()) { stale(); return }
        val actor = session.actor ?: return stale()
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = repository.planHostPluginUninstall(pluginId, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent() || !canWrite(actor)) { stale(); return@launchPresentation }
            busy = false
            if (result !is ApiResult.Success) { message((result as? ApiResult.Failure)?.error?.pluginMessage ?: "Plugin removal plan unavailable"); return@launchPresentation }
            val plan = result.value.plan
            val reviewEpoch = presentation.generation
                    AlertDialog.Builder(this@PluginDetailsActivity).setTitle(R.string.plugin_review_removal)
            .setMessage(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_removal_effect, plan.effect)).joinToString("\n"))
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.plugin_remove) { _, _ ->
                    if (!presentation.current(reviewEpoch)) return@setPositiveButton
                    if (canWrite(actor)) uninstall(plan.token, actor) else stale()
                }.showOwned()
        }
    }

    private fun uninstall(planToken: String, actor: ScopedReadContext) {
        if (!canWrite(actor) || busy) { stale(); return }
        busy = true
        launchPresentation { generation ->
            val requestId = UUID.randomUUID().toString()
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            if (!session.track(requestId, PluginReceiptKind.OWNER_OPERATION)) { message(getString(R.string.plugin_receipt_retain_failed, getString(R.string.plugin_removal))); return@launchPresentation }
            if (!canWrite(actor)) { session.reconcile(requestId); stale(); return@launchPresentation }
            val result = repository.applyHostPluginUninstall(pluginId, HostPluginUninstallRequest(requestId, planToken), session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            if (result is ApiResult.Success) {
                if (result.value.operation.state == "succeeded") { session.reconcile(requestId); finish() }
                else if (result.value.operation.state == "refused") { session.reconcile(requestId); message(getString(R.string.plugin_removal_refused, result.value.operation.code.orEmpty())) }
        else retainForReceipt(requestId, getString(R.string.plugin_removal_state, result.value.operation.state))
            } else {
                retainForReceipt(requestId, "Removal result is not confirmed.")
            }
        }
    }

    private fun setEnabled(enabled: Boolean, actor: ScopedReadContext) {
        if (!canWrite(actor)) { stale(); return }
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = repository.setHostPluginEnabled(pluginId, enabled, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            when (result) {
                is ApiResult.Success -> load()
                is ApiResult.Failure -> message(result.error.pluginMessage ?: getString(R.string.host_plugins_unavailable))
                is ApiResult.NotModified -> stale()
            }
        }
    }

    private fun confirmUnlink() {
        if (busy || !canWrite()) { stale(); return }
        val actor = session.actor ?: return stale()
        val dialogEpoch = presentation.generation
        AlertDialog.Builder(this).setTitle(listOfNotNull(destination.ownerDisplayName, getString(R.string.plugin_unlink)).joinToString(" · "))
            .setMessage(R.string.plugin_unlink_effect)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.plugin_unlink) { _, _ ->
                if (!presentation.current(dialogEpoch)) return@setPositiveButton
                if (canWrite(actor)) unlink(actor) else stale()
            }.showOwned()
    }

    private fun unlink(actor: ScopedReadContext) {
        if (!canWrite(actor) || busy) { stale(); return }
        busy = true
        launchPresentation { generation ->
            if (!canWrite(actor)) { stale(); return@launchPresentation }
            val result = repository.unlinkHostPlugin(pluginId, session.scope, actor)
            if (!presentation.current(generation)) return@launchPresentation
            if (!isCurrent()) { stale(); return@launchPresentation }
            busy = false
            when (result) {
                is ApiResult.Success -> load()
                is ApiResult.Failure -> {
                    wipePluginViews(content)
                    message(getString(R.string.plugin_unlink_unconfirmed))
                    button(R.string.plugin_refresh_inventory) { load() }
                }
                is ApiResult.NotModified -> stale()
            }
        }
    }

    private fun retainForReceipt(requestId: String, label: String) {
        busy = false
        wipePluginViews(content); message("$label Check the receipt before taking any further action.")
        button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) }
    }

    private fun renderPendingReceipts() {
        if (session.receiptContext(repository) != null) {
            session.pendingReceipts.keys.forEach { requestId -> button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) } }
        } else if (session.pendingReceipts.isNotEmpty()) {
            message(getString(R.string.plugin_receipt_profile_unavailable, session.pendingReceipts.keys.joinToString()))
        }
    }

    private fun checkReceipt(requestId: String) {
        val receiptActor = session.receiptContext(repository) ?: run { stale(); return }
        launchPresentation { generation ->
            val receipt = repository.readPluginReceipt(requestId, session.scope, receiptActor, session.kind(requestId) ?: PluginReceiptKind.LEGACY_UNKNOWN)
            if (!presentation.current(generation)) return@launchPresentation
            if (session.receiptContext(repository) !== receiptActor) return@launchPresentation stale()
            when (receipt) {
                is PluginReceiptRead.Success -> {
                    val state = receipt
                    if (state.state == "succeeded" || state.state == "refused") session.reconcile(requestId)
                    wipePluginViews(content); message(if (state.code == null) getString(R.string.plugin_details_operation_receipt, state.state) else getString(R.string.plugin_details_operation_receipt_code, state.state, state.code))
                    if (state.state == "running" || state.state == "pending" || state.state == "unknown") button(getString(R.string.plugin_check_receipt, requestId)) { checkReceipt(requestId) }
                    button(R.string.plugin_refresh_plugin) { load() }
                    if (state.state == "succeeded" && state.removed) finish()
                }
                is PluginReceiptRead.Failure -> retainForReceipt(requestId, receipt.message ?: "Receipt remains unavailable.")
                PluginReceiptRead.NotModified -> retainForReceipt(requestId, "Receipt remains unavailable.")
            }
        }
    }

    private fun isCurrent() = presentation.current() && session.isWriteCurrent(repository)
    private fun stale() {
        if (!presentation.current()) { wipePluginViews(content); return }
        busy = false; wipePluginViews(content); message(getString(R.string.host_plugins_stale))
        renderPendingReceipts()
    }
    private fun message(value: String) { content.addView(TextView(this).apply { text = value; textSize = 15f; setPadding(0, dp(8), 0, dp(8)) }) }
    private fun button(label: Int, action: () -> Unit): MaterialButton = MaterialButton(this).apply { setText(label); isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }.also(content::addView)
    private fun button(label: String, action: () -> Unit): MaterialButton = MaterialButton(this).apply { text = label; isAllCaps = false; minHeight = dp(48); setOnClickListener { action() } }.also(content::addView)
    private fun launchPresentation(block: suspend (Long) -> Unit) {
        val generation = presentation.generation
        lifecycleScope.launch { lifecycle.whenStarted { if (presentation.current(generation)) block(generation) } }
    }
    private fun AlertDialog.Builder.showOwned(body: android.view.View? = null): AlertDialog = create().also { presentation.show(it, body) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PLUGIN_ID = "plugin_id"
        fun intent(context: Context, scope: Scope, pluginId: String) = Intent(context, PluginDetailsActivity::class.java).apply {
            putExtra(EXTRA_HOST, scope.host); putExtra(EXTRA_PLUGIN_ID, pluginId)
        }
    }
}
